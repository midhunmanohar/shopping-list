package com.midhun.shoppinglist.data;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 2026-12-21 (v1.7): "What's new" on the first launch after an update.
 *
 * The self-update dialog (UpdateChecker) only appears while a NEWER version
 * is published — once you've installed it, it never shows the notes again.
 * That left the release notes unread on the very phone that just updated.
 *
 * This shows the notes for the version you are RUNNING, once — the first time
 * that versionCode opens. Tracked in prefs (`whats_new_seen`); a fresh install
 * (no prefs) also counts as "first open", which is fine — a new user seeing
 * what the app can do is a feature, not a bug.
 */
public class WhatsNew {

    private static final String PREFS = "shopping_prefs";
    private static final String KEY_SEEN = "whats_new_seen";

    /** True when this versionCode has not been acknowledged yet. */
    public static boolean shouldShow(Context c, int versionCode) {
        SharedPreferences p = c.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return p.getInt(KEY_SEEN, 0) < versionCode;
    }

    /** Mark this versionCode as seen (call when the dialog is dismissed/shown). */
    public static void markShown(Context c, int versionCode) {
        c.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putInt(KEY_SEEN, versionCode).apply();
    }
}
