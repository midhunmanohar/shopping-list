package com.midhun.shoppinglist.data;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Disk-backed price cache (2026-12-24) — the on-device copy of the last
 * fetched quotes.
 *
 * 2026-12-28 (Midhun): the TTL RULES CHANGED. It used to be "fetch once per
 * 2 hours, per item, per device". It is now a twice-a-day schedule: one
 * sweep after 8am and one after 4pm, shared across the household
 * (see PriceSchedule + ItemsStore.claimRefill). This file is now only the
 * fallback paint layer for the window where the SERVER snapshot is missing
 * (e.g. the Firestore write failed). get() serves a cached entry REGARDLESS of
 * age — "don't blank the chips after the TTL, just retain it until next
 * refresh" — so TTL_MS/PARTIAL_TTL_MS no longer expire anything; staleness is
 * decided by the sweep (ItemsStore.staleForPricing with PriceSchedule windows).
 *
 * WHY IT EXISTS AT ALL: the in-memory cache died with the process, so every
 * restart re-billed. Each lookup costs 3 API credits (1 per platform).
 *
 * Stored shape (one SharedPreferences file, keyed by lowercased item name):
 *   "<name>" -> {"at": <epochMillis>, "q": [ {platform, price, mrp, product,
 *                quantity, deeplink, available}, ... ]}
 *
 * NOT stored: failures. An empty result is not written, so a platform that
 * was down (Zepto drops out intermittently) is retried instead of being
 * remembered as "no price".
 */
public class PriceCache {

    // 2026-12-24: v2 — bumped from "price_cache" after the deeplink fix
    // (BigBasket links now carry a product slug). A v1 entry would hand back
    // the old bare /pd/<id> link, which makes BigBasket's app bounce instead
    // of opening the product. Changing the store name discards all v1 entries
    // with no migration code: the next render just re-fetches (costs 3 credits
    // per item, once).
    private static final String PREFS = "price_cache_v2";
    /** 2 hours, per Midhun's rule. */
    public static final long TTL_MS = 2L * 60L * 60L * 1000L;

    /**
     * Shorter TTL for an INCOMPLETE quote set (a platform was missing when it
     * was fetched — normally Zepto). 10 minutes: long enough that reopening
     * the app doesn't hammer the API, short enough that the missing platform
     * gets retried soon. See PriceCache.get().
     */
    public static final long PARTIAL_TTL_MS = 10L * 60L * 1000L;

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Key for one item name. */
    private static String key(String itemName) {
        return itemName == null ? "" : itemName.trim().toLowerCase(java.util.Locale.US);
    }

    /**
     * Cached quotes for this item, or null when there is none.
     *
     * 2026-12-28 (Midhun): NO age check — "don't blank the chips after the
     * TTL, just retain it until next refresh". An entry is served until the
     * twice-a-day sweep replaces it (ItemsStore.staleForPricing decides what
     * needs re-pricing; this getter never decides anything).
     *
     * Fresh + empty is impossible: empty results are never stored (see class
     * comment).
     */
    public static Map<String, PriceClient.Quote> get(Context c, String itemName) {
        String k = key(itemName);
        if (k.isEmpty()) return null;
        String raw = prefs(c).getString(k, null);
        if (raw == null) return null;
        try {
            JSONObject o = new JSONObject(raw);
            long at = o.optLong("at", 0L);
            if (at <= 0L) return null;
            JSONArray arr = o.optJSONArray("q");
            if (arr == null || arr.length() == 0) return null;
            // 2026-12-28 (Midhun): "Don't blank the chips after the TTL, just
            // retain it until next refresh." The age check is GONE. A cached
            // quote is now served until the twice-a-day sweep replaces it —
            // the same rule pricesFrom() follows for the shared snapshot.
            // A price from this morning is the right thing to show at 2am;
            // showing nothing is worse than showing a few-hours-old number.
            // Staleness is decided by the sweep (ItemsStore.staleForPricing
            // with PriceSchedule window bounds), never by this getter.
            Map<String, PriceClient.Quote> out = new LinkedHashMap<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject q = arr.optJSONObject(i);
                if (q == null) continue;
                PriceClient.Quote quote = new PriceClient.Quote();
                quote.platform = q.optString("platform", "");
                quote.price = q.optString("price", "");
                quote.mrp = q.optString("mrp", "");
                quote.product = q.optString("product", "");
                quote.quantity = q.optString("quantity", "");
                quote.deeplink = q.optString("deeplink", "");
                quote.available = q.optBoolean("available", true);
                if (!quote.platform.isEmpty() && !quote.price.isEmpty()) {
                    out.put(quote.platform, quote);
                }
            }
            return out.isEmpty() ? null : out;
        } catch (Exception e) {
            return null;           // corrupt entry: treat as a cache miss
        }
    }

    /** How old the cached entry is, in ms (0 if none). For debugging/UI. */
    public static long ageMs(Context c, String itemName) {
        String k = key(itemName);
        if (k.isEmpty()) return 0L;
        String raw = prefs(c).getString(k, null);
        if (raw == null) return 0L;
        try {
            long at = new JSONObject(raw).optLong("at", 0L);
            return at <= 0L ? 0L : System.currentTimeMillis() - at;
        } catch (Exception e) {
            return 0L;
        }
    }

    /** Store the quotes for one item, stamped now. Empty results are skipped. */
    public static void put(Context c, String itemName, Map<String, PriceClient.Quote> quotes) {
        String k = key(itemName);
        if (k.isEmpty() || quotes == null || quotes.isEmpty()) return;
        try {
            JSONArray arr = new JSONArray();
            for (PriceClient.Quote q : quotes.values()) {
                JSONObject o = new JSONObject();
                o.put("platform", q.platform == null ? "" : q.platform);
                o.put("price", q.price == null ? "" : q.price);
                o.put("mrp", q.mrp == null ? "" : q.mrp);
                o.put("product", q.product == null ? "" : q.product);
                o.put("quantity", q.quantity == null ? "" : q.quantity);
                o.put("deeplink", q.deeplink == null ? "" : q.deeplink);
                o.put("available", q.available);
                arr.put(o);
            }
            JSONObject root = new JSONObject();
            root.put("at", System.currentTimeMillis());
            root.put("q", arr);
            prefs(c).edit().putString(k, root.toString()).apply();
        } catch (Exception ignored) {
            // A cache write must never break the list.
        }
    }

    /** Wipe everything (Settings → handy for a forced refresh). */
    public static void clear(Context c) {
        prefs(c).edit().clear().apply();
    }
}
