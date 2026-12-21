package com.midhun.shoppinglist.data;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Quick-add pills (2026-12-20, v1.4).
 *
 * A local, capped ring of the last N distinct item names the household added.
 * Shown as tappable chips under the add-sheet input, so the common repeat
 * items (milk, eggs, bread) are one tap instead of a full type.
 *
 * Why local prefs and not Firestore: the chips are a typing shortcut, not
 * data. No schema change, no read on sheet open, works offline. Both phones
 * build their own ring from their own adds — they converge naturally because
 * both members add the same household items.
 */
public class RecentNames {

    private static final String PREFS = "shopping_prefs";
    private static final String KEY = "recent_names";
    private static final int MAX = 10;

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Stored as a single newline-joined string (names never contain '\n'). */
    public static List<String> load(Context c) {
        String raw = prefs(c).getString(KEY, "");
        List<String> out = new ArrayList<>();
        if (raw == null || raw.isEmpty()) return out;
        for (String s : raw.split("\n")) {
            if (!s.trim().isEmpty()) out.add(s);
        }
        return out;
    }

    /**
     * Record a name that was just added. Moves an existing entry to the front
     * (most-recent-first), drops case-insensitive duplicates, caps at MAX.
     */
    public static void remember(Context c, String name) {
        if (name == null) return;
        String clean = name.trim();
        if (clean.isEmpty()) return;

        List<String> cur = load(c);
        List<String> next = new ArrayList<>();
        next.add(clean);
        for (String s : cur) {
            if (s.trim().equalsIgnoreCase(clean)) continue;
            next.add(s);
            if (next.size() >= MAX) break;
        }
        prefs(c).edit().putString(KEY, join(next)).apply();
    }

    /**
     * 2026-12-21 (v1.8): drop one name from the ring (long-press a pill,
     * or after a misfire). Case-insensitive, keeps the rest of the order.
     */
    public static void remove(Context c, String name) {
        if (name == null) return;
        String clean = name.trim();
        if (clean.isEmpty()) return;
        List<String> cur = load(c);
        List<String> next = new ArrayList<>();
        for (String s : cur) {
            if (s.trim().equalsIgnoreCase(clean)) continue;
            next.add(s);
        }
        if (next.size() == cur.size()) return;   // nothing matched
        prefs(c).edit().putString(KEY, join(next)).apply();
    }

    /** Wipe the ring (debug / after testing). */
    public static void clear(Context c) {
        prefs(c).edit().remove(KEY).apply();
    }

    private static String join(List<String> xs) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < xs.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(xs.get(i));
        }
        return sb.toString();
    }
}
