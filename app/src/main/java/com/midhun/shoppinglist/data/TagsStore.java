package com.midhun.shoppinglist.data;

import com.google.android.gms.tasks.Tasks;
import com.google.firebase.Timestamp;
import com.google.firebase.firestore.DocumentReference;
import com.google.firebase.firestore.DocumentSnapshot;
import com.google.firebase.firestore.QuerySnapshot;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * households/{hid}/tags — NFC tag configuration (Phase 4).
 *
 * Schema: { uidHex, label, itemName, active, createdBy, createdAt, lastUsedAt }
 * Writes are admin-only (enforced in firestore.rules); both members read.
 * Keyed by uidHex so a tag resolves to the current label on both phones.
 */
public class TagsStore {

    public static class TagCfg {
        public String id;
        public String uidHex;
        public String label;
        public String itemName;
        public boolean active;
        public String createdBy;
        public Timestamp createdAt;
        public Timestamp lastUsedAt;
    }

    /** Find an active tag by its hardware UID. Null if not configured. */
    public static TagCfg resolve(String hid, String uidHex) {
        try {
            QuerySnapshot qs = Tasks.await(
                    Repo.tags(hid).whereEqualTo("uidHex", uidHex).limit(1).get());
            if (qs.isEmpty()) return null;
            TagCfg t = map(qs.getDocuments().get(0));
            return (t != null && t.active) ? t : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** Any tag (active or not) matching the UID — admin list/deactivate use. */
    public static TagCfg findByUid(String hid, String uidHex) {
        try {
            QuerySnapshot qs = Tasks.await(
                    Repo.tags(hid).whereEqualTo("uidHex", uidHex).limit(1).get());
            if (qs.isEmpty()) return null;
            return map(qs.getDocuments().get(0));
        } catch (Exception e) {
            return null;
        }
    }

    /** All tags in the household (admin list). */
    public static java.util.List<TagCfg> list(String hid) {
        java.util.List<TagCfg> out = new java.util.ArrayList<>();
        try {
            QuerySnapshot qs = Tasks.await(Repo.tags(hid).get());
            for (DocumentSnapshot d : qs.getDocuments()) {
                TagCfg t = map(d);
                if (t != null) out.add(t);
            }
        } catch (Exception ignored) { }
        return out;
    }

    /**
     * Save (create or update) a tag config. Admin only — rules enforce.
     * Returns the doc id, or null on failure.
     */
    public static String save(String hid, String uidHex, String label, String itemName) {
        try {
            String uid = Repo.uid();
            if (uid == null) return null;
            uidHex = uidHex == null ? "" : uidHex.toUpperCase(Locale.US);

            // Upsert by uidHex so re-configuring a tag updates in place.
            QuerySnapshot existing = Tasks.await(
                    Repo.tags(hid).whereEqualTo("uidHex", uidHex).limit(1).get());

            Map<String, Object> m = new HashMap<>();
            m.put("uidHex", uidHex);
            m.put("label", label == null ? "" : label);
            m.put("itemName", itemName == null ? label : itemName);
            m.put("active", true);

            if (!existing.isEmpty()) {
                String id = existing.getDocuments().get(0).getId();
                m.remove("uidHex"); // immutable key
                Tasks.await(Repo.tags(hid).document(id).update(m));
                return id;
            }

            m.put("createdBy", uid);
            m.put("createdAt", Timestamp.now());
            DocumentReference ref = Repo.tags(hid).document();
            Tasks.await(ref.set(m));
            return ref.getId();
        } catch (Exception e) {
            return null;
        }
    }

    /** Admin: flip active on/off. */
    public static boolean setActive(String hid, String tagDocId, boolean active) {
        try {
            Map<String, Object> m = new HashMap<>();
            m.put("active", active);
            Tasks.await(Repo.tags(hid).document(tagDocId).update(m));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Stamp lastUsedAt after a successful scan-to-add. Best effort. */
    public static void touch(String hid, String tagDocId) {
        try {
            Map<String, Object> m = new HashMap<>();
            m.put("lastUsedAt", Timestamp.now());
            Tasks.await(Repo.tags(hid).document(tagDocId).update(m));
        } catch (Exception ignored) { }
    }

    /**
     * Decision #3: does this tag already have a pending item on the list?
     * items.nfcTagId == uidHex and status == pending.
     */
    public static boolean isPending(String hid, String uidHex) {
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

    private static TagCfg map(DocumentSnapshot d) {
        if (d == null || !d.exists()) return null;
        TagCfg t = new TagCfg();
        t.id = d.getId();
        t.uidHex = d.getString("uidHex");
        t.label = d.getString("label");
        t.itemName = d.getString("itemName");
        Boolean a = d.getBoolean("active");
        t.active = a == null || a;
        t.createdBy = d.getString("createdBy");
        t.createdAt = d.getTimestamp("createdAt");
        t.lastUsedAt = d.getTimestamp("lastUsedAt");
        return t;
    }
}
