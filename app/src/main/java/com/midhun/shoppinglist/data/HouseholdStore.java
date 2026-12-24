package com.midhun.shoppinglist.data;

import android.content.Context;
import android.content.SharedPreferences;

import com.google.android.gms.tasks.Tasks;
import com.google.firebase.Timestamp;
import com.google.firebase.firestore.DocumentSnapshot;
import com.google.firebase.firestore.FieldValue;
import com.google.firebase.firestore.QuerySnapshot;
import com.google.firebase.firestore.SetOptions;

import java.security.SecureRandom;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/** Household: create (admin) / join-by-invite (member), plus local hid cache. */
public class HouseholdStore {

    private static final String PREFS = "shopping_prefs";
    private static final String KEY_HID = "household_id";
    private static final String KEY_ROLE = "role";

    private final SharedPreferences prefs;

    public HouseholdStore(Context c) {
        prefs = c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public String hid() { return prefs.getString(KEY_HID, null); }
    public String role() { return prefs.getString(KEY_ROLE, "member"); }
    public boolean isAdmin() { return "admin".equals(role()); }

    public void save(String hid, String role) {
        prefs.edit().putString(KEY_HID, hid).putString(KEY_ROLE, role).apply();
    }

    public void clear() { prefs.edit().clear().apply(); }

    // ---- create (Midhun / admin) ----

    /** Creates a household with a 24h invite code; caller becomes admin. */
    public void createHousehold(String name, Callback cb) {
        new Thread(() -> {
            try {
                String uid = Repo.uid();
                String code = inviteCode();
                Timestamp now = Timestamp.now();
                Timestamp expires = new Timestamp(new java.util.Date(now.toDate().getTime() + 24L * 3600 * 1000));

                Map<String, Object> h = new HashMap<>();
                h.put("name", name);
                h.put("inviteCode", code);
                h.put("inviteExpiresAt", expires);
                h.put("createdAt", now);
                h.put("memberIds", java.util.Arrays.asList(uid));

                // Create the doc (id = code-derived random) then add the member doc.
                String hid = Repo.households().document().getId();

                Map<String, Object> member = new HashMap<>();
                member.put("email", Repo.email());
                member.put("displayName", Repo.displayName());
                member.put("role", "admin");
                member.put("joinedAt", now);
                member.put("inviteCodeUsed", code);   // rules: creator path has memberIds

                h.put("id", hid);
                Tasks.await(Repo.household(hid).set(h));
                Tasks.await(Repo.members(hid).document(uid).set(member));
                save(hid, "admin");
                cb.ok(hid, code);
            } catch (Exception e) {
                cb.fail(e.getMessage() == null ? e.toString() : e.getMessage());
            }
        }).start();
    }

    // ---- join (wife / member) ----

    /** Finds a household by invite code, then writes the member doc. */
    public void joinByCode(String code, Callback cb) {
        new Thread(() -> {
            try {
                String uid = Repo.uid();
                QuerySnapshot qs = Tasks.await(Repo.findHouseholdByInvite(code.trim()));
                if (qs.isEmpty()) { cb.fail("No household with that code"); return; }
                DocumentSnapshot h = qs.getDocuments().get(0);
                String hid = h.getId();

                // 2026-12-24: staging must not join a household that already
                // has another member — that is exactly how a test item ends
                // up on the wife's phone. A staging household is allowed to
                // exist only with the tester as its sole member.
                if (com.midhun.shoppinglist.BuildConfig.IS_STAGING) {
                    java.util.List<String> ids = (java.util.List<String>) h.get("memberIds");
                    if (ids != null && ids.size() > 0
                            && !(ids.size() == 1 && uid != null && uid.equals(ids.get(0)))) {
                        cb.fail("Staging build: that household is shared. "
                                + "Create a new one for price testing.");
                        return;
                    }
                }

                Map<String, Object> member = new HashMap<>();
                member.put("email", Repo.email());
                member.put("displayName", Repo.displayName());
                member.put("role", "member");
                member.put("joinedAt", Timestamp.now());
                member.put("inviteCodeUsed", code.trim());   // rules assert this

                Tasks.await(Repo.members(hid).document(uid).set(member));
                save(hid, "member");
                cb.ok(hid, code.trim());
            } catch (Exception e) {
                cb.fail(e.getMessage() == null ? e.toString() : e.getMessage());
            }
        }).start();
    }

    /** Does a membership doc already exist for this uid in hid? */
    public boolean hasMembership(String hid) {
        try {
            String uid = Repo.uid();
            return Tasks.await(Repo.members(hid).document(uid).get()).exists();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 2026-12-18 (Midhun): re-login must NOT re-ask for an invite code.
     * Membership lives in Firestore (households/{hid}/members/{uid}) and
     * survives logout — only the local prefs cache is wiped by clear().
     *
     * Walk households (read is allowed for any signed-in user) and find the
     * one whose members/{uid} doc exists. Returns {hid, role} or null.
     * Runs blocking Tasks.await — call from a worker thread.
     */
    public String[] findMyHousehold() {
        // 2026-12-24 (Midhun): the STAGING build must never auto-join a
        // household. Both apps sign in with the SAME Google account, so an
        // unguarded walk would find the real household and the staging app
        // would start showing (and writing to) the shared list — test items
        // on the wife's phone. Staging always stops at the create/join step.
        if (com.midhun.shoppinglist.BuildConfig.IS_STAGING) return null;
        try {
            String uid = Repo.uid();
            if (uid == null) return null;
            QuerySnapshot households = Tasks.await(Repo.households().get());
            for (DocumentSnapshot h : households.getDocuments()) {
                String hid = h.getId();
                // The members read rule is isMember(hid) → this resolves only
                // for a household the caller actually belongs to.
                try {
                    DocumentSnapshot m = Tasks.await(Repo.members(hid).document(uid).get());
                    if (m.exists()) {
                        String role = m.getString("role");
                        if (role == null) role = "member";
                        save(hid, role);
                        return new String[]{hid, role};
                    }
                } catch (Exception ignored) {
                    // Not a member of this household — try the next one.
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    /** Re-read role from the member doc (in case admin changed). */
    public void refreshRole(String hid) {
        new Thread(() -> {
            try {
                DocumentSnapshot d = Tasks.await(Repo.members(hid).document(Repo.uid()).get());
                if (d.exists() && d.getString("role") != null) {
                    save(hid, d.getString("role"));
                }
            } catch (Exception ignored) { }
        }).start();
    }

    /** Rotate the invite code (admin only). */
    public String rotateInvite(String hid) {
        String code = inviteCode();
        try {
            Map<String, Object> m = new HashMap<>();
            m.put("inviteCode", code);
            m.put("inviteExpiresAt", new Timestamp(new java.util.Date(System.currentTimeMillis() + 24L * 3600 * 1000)));
            Tasks.await(Repo.household(hid).update(m));
        } catch (Exception ignored) { }
        return code;
    }

    public String currentInviteCode(String hid) {
        try {
            DocumentSnapshot d = Tasks.await(Repo.household(hid).get());
            return d.getString("inviteCode");
        } catch (Exception e) {
            return null;
        }
    }

    /** Household display name (e.g. "HH1"), or null if unavailable. */
    public String householdName(String hid) {
        try {
            DocumentSnapshot d = Tasks.await(Repo.household(hid).get());
            return d.getString("name");
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Phase 5: members of the household — {displayName, role, uid} for each
     * member doc. Both members may read (rules: isMember). Admin uses this to
     * see who has joined and to remove a member.
     */
    public static class Member {
        public String uid;
        public String displayName;
        public String role;
    }

    public java.util.List<Member> members(String hid) {
        java.util.List<Member> out = new java.util.ArrayList<>();
        try {
            QuerySnapshot qs = Tasks.await(Repo.members(hid).get());
            for (DocumentSnapshot d : qs.getDocuments()) {
                Member m = new Member();
                m.uid = d.getId();
                m.displayName = d.getString("displayName");
                m.role = d.getString("role");
                out.add(m);
            }
        } catch (Exception ignored) { }
        return out;
    }

    /** Admin only: remove a member (delete their member doc). */
    public boolean removeMember(String hid, String uid) {
        try {
            Tasks.await(Repo.members(hid).document(uid).delete());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String inviteCode() {
        String alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        SecureRandom r = new SecureRandom();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 6; i++) sb.append(alphabet.charAt(r.nextInt(alphabet.length())));
        return sb.toString();
    }

    public interface Callback {
        void ok(String hid, String code);
        void fail(String msg);
    }
}
