package com.midhun.shoppinglist.data;

import com.google.android.gms.tasks.Tasks;
import com.google.firebase.firestore.DocumentSnapshot;

/**
 * Self-update check (2026-12-19).
 *
 * Reads config/app from Firestore — a single world-readable doc that the
 * release process writes:
 *
 *   { versionCode: 4, versionName: "1.2", apkUrl: "https://…/ShoppingList.apk",
 *     notes: "what changed" }
 *
 * If versionCode > BuildConfig.VERSION_CODE the app shows an "Update" dialog
 * whose button opens apkUrl in the browser — Android's package installer then
 * updates over the current install (same signing key → no uninstall, data
 * kept).
 *
 * NO server, NO Play Store: the URL is the GitHub Releases "latest" asset so
 * it never changes between releases.
 */
public class UpdateChecker {

    /** Result of a check. versionCode == 0 means "up to date / unknown". */
    public static class Info {
        public int versionCode;
        public String versionName;
        public String apkUrl;
        public String notes;
    }

    /**
     * Blocking read — call off the UI thread (this is Tasks.await).
     * Returns null when there is nothing to offer (up to date, or no config).
     */
    public static Info check(int currentVersionCode) {
        try {
            DocumentSnapshot d = Tasks.await(
                    Repo.appConfig().get());
            if (d == null || !d.exists()) return null;

            Long vc = d.getLong("versionCode");
            String url = d.getString("apkUrl");
            if (vc == null || url == null || url.trim().isEmpty()) return null;
            if (vc.intValue() <= currentVersionCode) return null;

            Info i = new Info();
            i.versionCode = vc.intValue();
            i.versionName = d.getString("versionName");
            i.apkUrl = url.trim();
            i.notes = d.getString("notes");
            return i;
        } catch (Exception e) {
            // Never let an update check break the app — the list still works.
            android.util.Log.w("UpdateChecker", "check failed", e);
            return null;
        }
    }

    /**
     * Remote kill switch for the live price chips (2026-12-24).
     *
     * Same config/app doc, new field:  pricingEnabled: true | false
     * Absent = ON (so the feature ships on without a console edit). Set it to
     * false from the Firestore console and EVERY phone hides the price chips
     * and goes back to the plain list — no rebuild, no release, no asking
     * anyone to update. That is the escape hatch Midhun asked for.
     *
     * Fails OPEN (returns true) on a network error: a flaky lookup must not
     * silently delete a feature the user expects. It fails CLOSED only on an
     * explicit false.
     */
    public static boolean pricingEnabled() {
        try {
            DocumentSnapshot d = Tasks.await(Repo.appConfig().get());
            if (d == null || !d.exists()) return true;
            Boolean v = d.getBoolean("pricingEnabled");
            if (v == null) return true;
            return v;
        } catch (Exception e) {
            return true;
        }
    }
}
