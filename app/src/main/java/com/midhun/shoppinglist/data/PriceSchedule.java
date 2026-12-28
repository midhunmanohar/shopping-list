package com.midhun.shoppinglist.data;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Calendar;

/**
 * "Twice a day" pricing windows (2026-12-28, Midhun).
 *
 * HIS RULE: "modify the price api calls to happen only twice a day. One after
 * 8am and once after 4pm only. So two refreshes per day no matter who opens
 * the app."
 *
 * There is NO server anywhere in this app's price path — the pricing API is
 * called straight from the phone (QuickCommerceAPI key lives in the APK), so
 * "no matter who opens" can only be enforced by a SHARED daily count that both
 * phones read: households/{hid}/priceSchedule (see ItemsStore.claimSlot).
 *
 * THE TWO WINDOWS (local time, IST):
 *   morning : 08:00 -> 16:00
 *   evening : 16:00 -> 24:00
 *   (00:00 -> 08:00 is deliberately NOT a window — "only after 8am, only
 *    after 4pm".)
 *
 * CHOICE HE MADE (2026-12-28): "2 windows but a missed one is rescued on the
 * next open (up to 2 fetches/day)". So a window is not a door that slams shut
 * at 16:00 — a day gets TWO refills and they can be taken at any time:
 *   - after 8am you may take the first one;
 *   - the second becomes available the moment the first has been taken (in
 *     practice that means it is taken in the evening window, but if you opened
 *     the app at 9am and again at 11am both refills are legitimately spent);
 *   - both spent, or it is 3am with none spent -> nothing to take, so the list
 *     just shows the prices already cached on the item docs.
 * A day that was missed entirely simply leaves yesterday's prices on the rows
 * until the next open after 8am — see PriceSchedule.nextWindow().
 *
 * WHAT A "refill" IS: one sweep that prices every pending item that needs it
 * (no snapshot at all, or older than the morning/evening cutoff). The sweep is
 * driven from MainActivity.sweepPrices(); this class only answers "may we
 * spend a refill right now?" and holds the shared claim.
 */
public class PriceSchedule {

    /** Morning window opens at 08:00 local. */
    public static final int MORNING_HOUR = 8;
    /** Evening window opens at 16:00 local. */
    public static final int EVENING_HOUR = 16;

    /** Two refills per calendar day — the whole point of the change. */
    public static final int REFILLS_PER_DAY = 2;

    // Local (per-device) mirror of the shared counter. ONLY used when Firestore
    // can't be reached: offline the two phones can't coordinate, so the local
    // count errs on the side of NOT re-billing. See ItemsStore.claimRefill().
    private static final String PREFS = "price_schedule";

    /** Which window we are in. day = YYYY-MM-DD (local), window = 0/1/-1. */
    public static class Slot {
        public String day;
        public int window;        // 0 = morning(8am..4pm) 1 = evening(4pm..mid) -1 = before 8am
        public long opensAtMs;    // when this window opened (epoch ms)
        public long closesAtMs;   // when this window ends (exclusive)
        public long nextOpenMs;   // when the NEXT window opens
    }

    /** The window containing `now`, or window = -1 for the overnight dead zone. */
    public static Slot slotAt(long now) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(now);
        Calendar start = (Calendar) c.clone();
        start.set(Calendar.HOUR_OF_DAY, 0);
        start.set(Calendar.MINUTE, 0);
        start.set(Calendar.SECOND, 0);
        start.set(Calendar.MILLISECOND, 0);

        Calendar morning = (Calendar) start.clone();
        morning.set(Calendar.HOUR_OF_DAY, MORNING_HOUR);
        Calendar evening = (Calendar) start.clone();
        evening.set(Calendar.HOUR_OF_DAY, EVENING_HOUR);
        Calendar tomorrow = (Calendar) start.clone();
        tomorrow.add(Calendar.DAY_OF_YEAR, 1);

        Slot s = new Slot();
        s.day = dayKey(now);
        if (now < morning.getTimeInMillis()) {
            s.window = -1;                       // 00:00..07:59 — no window
            s.opensAtMs = morning.getTimeInMillis();
            s.closesAtMs = morning.getTimeInMillis();
            s.nextOpenMs = morning.getTimeInMillis();
        } else if (now < evening.getTimeInMillis()) {
            s.window = 0;                        // 08:00..15:59
            s.opensAtMs = morning.getTimeInMillis();
            s.closesAtMs = evening.getTimeInMillis();
            s.nextOpenMs = evening.getTimeInMillis();
        } else {
            s.window = 1;                        // 16:00..23:59
            s.opensAtMs = evening.getTimeInMillis();
            s.closesAtMs = tomorrow.getTimeInMillis();
            s.nextOpenMs = tomorrow.getTimeInMillis() + MORNING_HOUR * 60L * 60L * 1000L;
        }
        return s;
    }

    /** YYYY-MM-DD in local time — the day key. */
    public static String dayKey(long now) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(now);
        return String.format(java.util.Locale.US, "%04d-%02d-%02d",
                c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH));
    }

    /**
     * The window's claim-document ID: "2026-12-28T0" / "2026-12-28T1".
     *
     * This one string IS the whole concurrency story (2026-12-28): the
     * household claims a window by CREATING this document, and Firestore will
     * not let the same ID be created twice. So the first phone into the window
     * sweeps, the second gets ALREADY_EXISTS and just reads the prices the
     * first published. No counter, no transaction, nothing to go wrong when
     * two phones race.
     */
    public static String windowId(String day, int window) {
        return day + "T" + window;
    }

    /**
     * Have we ALREADY swept in this window? (local, per device)
     *
     * WHY THIS EXISTS: the day budget is 2 claims, but a window must spend at
     * most ONE of them. Without this, opening the app at 09:00 (sweep #1) and
     * again at 11:00 (sweep #2, because a new item looks stale) would burn BOTH
     * and the evening window would be refused — the app would look dead from
     * 4pm onward, which is exactly what he asked to avoid.
     *
     * The flag is per-device, which is fine: it only stops a device from
     * re-sweeping its OWN window; the shared Firestore counter still caps the
     * household at 2/day.
     */
    public static boolean sweptThisWindow(Context c, String day, int window) {
        try {
            return (day + "#" + window).equals(prefs(c).getString("swept", ""));
        } catch (Exception e) {
            return false;
        }
    }

    public static void markSwept(Context c, String day, int window) {
        try {
            prefs(c).edit().putString("swept", day + "#" + window).apply();
        } catch (Exception ignored) { }
    }

    /**
     * The cutoff a snapshot must be NEWER than to count as "priced this
     * window". A row whose pricesAt is older than the window's opening has
     * not been priced *in this window* — the sweep will refresh it.
     *
     * Gotcha: the evening window opens at 16:00, so a price fetched at 12:00
     * is stale by 16:00 and will be re-bought in the evening sweep even though
     * it is only 4h old. That is exactly what "twice a day" means — one
     * morning set, one evening set.
     */
    public static long cutoffMs(long now) {
        return slotAt(now).opensAtMs;
    }

    // ---- local (offline-fallback) counter -------------------------------

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static int localUsed(Context c, String day) {
        try {
            return prefs(c).getInt("used_" + day, 0);
        } catch (Exception e) {
            return 0;
        }
    }

    public static void setLocalUsed(Context c, String day, int n) {
        try {
            prefs(c).edit().putInt("used_" + day, n).apply();
        } catch (Exception ignored) { }
    }

    /** Remember that we already nudged the user about running out (once/day). */
    public static boolean nudgedToday(Context c, String day) {
        try {
            return day.equals(prefs(c).getString("nudged", ""));
        } catch (Exception e) {
            return false;
        }
    }

    public static void markNudged(Context c, String day) {
        try {
            prefs(c).edit().putString("nudged", day).apply();
        } catch (Exception ignored) { }
    }
}
