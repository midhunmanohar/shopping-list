package com.midhun.shoppinglist.data;

import com.google.android.gms.tasks.Tasks;
import com.google.firebase.Timestamp;
import com.google.firebase.firestore.DocumentReference;
import com.google.firebase.firestore.DocumentSnapshot;
import com.google.firebase.firestore.FieldValue;
import com.google.firebase.firestore.QuerySnapshot;

import java.util.HashMap;
import java.util.Map;

/** Writes to households/{hid}/items + the events audit rows. */
public class ItemsStore {

    /**
     * 2026-12-19: sentinel returned by the add path when the item already
     * exists. Distinct from null (a real failure) so the caller can tell
     * "duplicate" from "couldn't save" without an extra query.
     */
    public static final String DUPLICATE = "__DUPLICATE__";


    /** Add a manual item; addedByName is denormalised so rows read without joins. */
    public static String add(String hid, String kind, String name, String note) {
        return addWithDue(hid, kind, name, note, null);
    }

    /** Add with an optional due timestamp (reminders; reminderTick reads this). */
    public static String addWithDue(String hid, String kind, String name, String note,
                                    Timestamp dueAt) {
        return addInternal(hid, kind, name, note, dueAt, "manual", null);
    }

    /** NFC scan-to-add: source="nfc" + the tag's uidHex (Phase 4). */
    public static String addFromTag(String hid, String name, String uidHex) {
        return addInternal(hid, "shopping", name, "", null, "nfc", uidHex);
    }

    /**
     * Does a PENDING item with this name already exist for this kind?
     * 2026-12-19 (Midhun): "no duplicate avoiding setup, I was able to add
     * multiple duplicate which was not there in the debug version".
     *
     * Compare case-insensitively on the trimmed name, and only against
     * status=pending — an ordered/done row must not block re-adding the same
     * thing next week. Runs client-side because there is no server.
     */
    public static boolean isNamePending(String hid, String kind, String name) {
        if (name == null) return false;
        String needle = name.trim();
        if (needle.isEmpty()) return false;
        try {
            QuerySnapshot qs = Tasks.await(Repo.items(hid)
                    .whereEqualTo("kind", kind)
                    .whereEqualTo("status", "pending")
                    .get());
            for (DocumentSnapshot d : qs.getDocuments()) {
                if (d.getBoolean("deleted") != null && d.getBoolean("deleted")) continue;
                String n = d.getString("name");
                if (n != null && n.trim().equalsIgnoreCase(needle)) return true;
            }
            return false;
        } catch (Exception e) {
            // If the check itself fails we let the add through rather than
            // silently lose an item the user asked for.
            android.util.Log.e("ItemsStore", "isNamePending failed: hid=" + hid
                    + " kind=" + kind + " name=" + name, e);
            return false;
        }
    }

    /** Same check, but against the NFC tag id (decision #3 path, belt+braces). */
    public static boolean isTagPending(String hid, String uidHex) {
        if (uidHex == null) return false;
        try {
            QuerySnapshot qs = Tasks.await(Repo.items(hid)
                    .whereEqualTo("nfcTagId", uidHex)
                    .whereEqualTo("status", "pending")
                    .limit(1).get());
            return !qs.isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    private static String addInternal(String hid, String kind, String name, String note,
                                      Timestamp dueAt, String source, String nfcTagId) {
        try {
            // 2026-12-19: one gate for every add path (manual sheet + NFC +
            // widget). Manual adds are de-duped by name, NFC adds by tag id —
            // an NFC tag whose item name was typed manually must still be
            // refused (that was the debug-version behaviour).
            String cleanName = name == null ? "" : name.trim();
            if (cleanName.isEmpty()) return null;
            if (nfcTagId != null) {
                if (isTagPending(hid, nfcTagId)) return DUPLICATE;
            }
            if (isNamePending(hid, kind, cleanName)) return DUPLICATE;
            name = cleanName;

            Map<String, Object> m = new HashMap<>();
            m.put("kind", kind);
            m.put("name", name);
            m.put("note", note == null ? "" : note);
            m.put("status", "pending");
            m.put("addedBy", Repo.uid());
            m.put("addedByName", Repo.displayName());
            m.put("addedAt", Timestamp.now());
            m.put("source", source);
            m.put("sortOrder", Timestamp.now().toDate().getTime());
            if (nfcTagId != null) m.put("nfcTagId", nfcTagId);
            if (dueAt != null) {
                m.put("dueAt", dueAt);
                m.put("notifiedAt", null);
            }

            DocumentReference ref = Repo.items(hid).document();
            Tasks.await(ref.set(m));
            // 2026-12-19: the audit event is fire-and-forget now. It's a second
            // round-trip that the UI doesn't need to wait for — the Cloud
            // Function triggers on the doc create whether or not we await it.
            logEventAsync(hid, "item_added", ref.getId(), name);
            return ref.getId();
        } catch (Exception e) {
            // 2026-12-19: surface the swallowed failure — an add that silently
            // returns null is indistinguishable from a duplicate rejection.
            android.util.Log.e("ItemsStore", "addInternal failed: hid=" + hid
                    + " kind=" + kind + " name=" + name + " source=" + source, e);
            return null;
        }
    }

    /** shopping -> ordered, reminder -> done. */
    public static boolean complete(String hid, String itemId, String kind) {
        try {
            Map<String, Object> m = new HashMap<>();
            m.put("status", "reminder".equals(kind) ? "done" : "ordered");
            m.put("orderedBy", Repo.uid());
            m.put("orderedAt", Timestamp.now());
            Tasks.await(Repo.items(hid).document(itemId).update(m));
            logEvent(hid, "reminder".equals(kind) ? "reminder_done" : "item_ordered",
                    itemId, null);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Soft-delete via a flag the UI filters out; admin may hard-delete. */
    public static boolean softDelete(String hid, String itemId) {
        try {
            Tasks.await(Repo.items(hid).document(itemId)
                    .update("deleted", true, "deletedAt", Timestamp.now()));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean hardDelete(String hid, String itemId) {
        try {
            Tasks.await(Repo.items(hid).document(itemId).delete());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 2026-12-18 (Midhun): ordered/done items are cleared the next calendar day.
     * Deletes every item whose orderedAt is on a day before today (device
     * local timezone). Returns the names that were deleted.
     *
     * Every delete logs an item_deleted event so the Phase 3 Cloud Function can
     * notify all household members.
     */
    public static java.util.List<String> deleteOrderedBeforeToday(String hid) {
        java.util.List<String> removed = new java.util.ArrayList<>();
        try {
            QuerySnapshot qs = Tasks.await(
                    Repo.items(hid).whereEqualTo("status", "ordered").get());
            java.util.Calendar today = java.util.Calendar.getInstance();
            int todayY = today.get(java.util.Calendar.YEAR);
            int todayD = today.get(java.util.Calendar.DAY_OF_YEAR);

            for (DocumentSnapshot d : qs.getDocuments()) {
                Timestamp oa = d.getTimestamp("orderedAt");
                if (oa == null) {
                    // No orderedAt (shouldn't happen for status=ordered): use addedAt.
                    oa = d.getTimestamp("addedAt");
                }
                if (oa != null) {
                    java.util.Calendar c = java.util.Calendar.getInstance();
                    c.setTime(oa.toDate());
                    int y = c.get(java.util.Calendar.YEAR);
                    int day = c.get(java.util.Calendar.DAY_OF_YEAR);
                    // Different calendar day (older than today).
                    if (y < todayY || (y == todayY && day < todayD)) {
                        String name = d.getString("name");
                        Tasks.await(Repo.items(hid).document(d.getId()).delete());
                        logEvent(hid, "item_deleted", d.getId(), name);
                        removed.add(name == null ? "" : name);
                    }
                }
            }
        } catch (Exception e) {
            // Best effort — never crash the list over cleanup.
        }
        return removed;
    }

    /** Same cleanup for reminders that were marked done on a previous day. */
    public static java.util.List<String> deleteDoneBeforeToday(String hid) {
        java.util.List<String> removed = new java.util.ArrayList<>();
        try {
            QuerySnapshot qs = Tasks.await(
                    Repo.items(hid).whereEqualTo("status", "done").get());
            java.util.Calendar today = java.util.Calendar.getInstance();
            int todayY = today.get(java.util.Calendar.YEAR);
            int todayD = today.get(java.util.Calendar.DAY_OF_YEAR);

            for (DocumentSnapshot d : qs.getDocuments()) {
                Timestamp oa = d.getTimestamp("orderedAt");
                if (oa == null) oa = d.getTimestamp("addedAt");
                if (oa != null) {
                    java.util.Calendar c = java.util.Calendar.getInstance();
                    c.setTime(oa.toDate());
                    int y = c.get(java.util.Calendar.YEAR);
                    int day = c.get(java.util.Calendar.DAY_OF_YEAR);
                    if (y < todayY || (y == todayY && day < todayD)) {
                        String name = d.getString("name");
                        Tasks.await(Repo.items(hid).document(d.getId()).delete());
                        logEvent(hid, "item_deleted", d.getId(), name);
                        removed.add(name == null ? "" : name);
                    }
                }
            }
        } catch (Exception e) {
            // Best effort.
        }
        return removed;
    }

    /** One call for both kinds (shopping ordered + reminders done). */
    public static void cleanupPreviousDay(String hid) {
        deleteOrderedBeforeToday(hid);
        deleteDoneBeforeToday(hid);
    }

    /** events/{id} — the Cloud Function in Phase 3 withholds notify on these. */
    public static void logEvent(String hid, String type, String itemId, String name) {
        try {
            Map<String, Object> e = new HashMap<>();
            e.put("type", type);
            e.put("actorUid", Repo.uid());
            e.put("itemId", itemId);
            if (name != null) e.put("name", name);
            e.put("createdAt", Timestamp.now());
            Tasks.await(Repo.events(hid).document().set(e));
        } catch (Exception ignored) { }
    }

    /**
     * 2026-12-19: same as logEvent but without blocking the caller. Used by the
     * add path so the UI never waits for the audit row — the Cloud Function
     * triggers on the doc create regardless of when the client's await returns.
     * The caller must already be on a background thread (addInternal is).
     */
    public static void logEventAsync(String hid, String type, String itemId, String name) {
        try {
            Map<String, Object> e = new HashMap<>();
            e.put("type", type);
            e.put("actorUid", Repo.uid());
            e.put("itemId", itemId);
            if (name != null) e.put("name", name);
            e.put("createdAt", Timestamp.now());
            Repo.events(hid).document().set(e);   // no Tasks.await — fire and forget
        } catch (Exception ignored) { }
    }

    /** Read one item (used by the NFC resolve path in Phase 4). */
    public static Item read(String hid, String itemId) {
        try {
            DocumentSnapshot d = Tasks.await(Repo.items(hid).document(itemId).get());
            return d.exists() ? map(d) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** Convert a Firestore doc to Item. */
    public static Item map(DocumentSnapshot d) {
        Item it = new Item();
        it.id = d.getId();
        it.kind = d.getString("kind");
        it.name = d.getString("name");
        it.note = d.getString("note");
        it.status = d.getString("status");
        it.addedBy = d.getString("addedBy");
        it.addedByName = d.getString("addedByName");
        it.addedAt = d.getTimestamp("addedAt");
        it.orderedBy = d.getString("orderedBy");
        it.orderedAt = d.getTimestamp("orderedAt");
        it.source = d.getString("source");
        it.nfcTagId = d.getString("nfcTagId");
        it.dueAt = d.getTimestamp("dueAt");
        it.notifiedAt = d.getTimestamp("notifiedAt");
        Long so = d.getLong("sortOrder");
        it.sortOrder = so == null ? 0 : so;
        return it;
    }
}
