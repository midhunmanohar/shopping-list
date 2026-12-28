package com.midhun.shoppinglist.data;

import com.google.android.gms.tasks.Task;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.firestore.CollectionReference;
import com.google.firebase.firestore.DocumentReference;
import com.google.firebase.firestore.DocumentSnapshot;
import com.google.firebase.firestore.FirebaseFirestore;
import com.google.firebase.firestore.Query;
import com.google.firebase.firestore.QuerySnapshot;
import com.google.firebase.firestore.SetOptions;

import java.util.HashMap;
import java.util.Map;

/** All Firestore access for the app. No server — the SDK is the API. */
public class Repo {

    private static final FirebaseFirestore db = FirebaseFirestore.getInstance();

    public static String uid() {
        FirebaseUser u = FirebaseAuth.getInstance().getCurrentUser();
        return u == null ? null : u.getUid();
    }

    public static String displayName() {
        FirebaseUser u = FirebaseAuth.getInstance().getCurrentUser();
        if (u == null) return "";
        return u.getDisplayName() != null && !u.getDisplayName().isEmpty()
                ? u.getDisplayName()
                : (u.getEmail() != null ? u.getEmail() : "Someone");
    }

    public static String email() {
        FirebaseUser u = FirebaseAuth.getInstance().getCurrentUser();
        return u == null || u.getEmail() == null ? "" : u.getEmail();
    }

    // ---- household ----

    public static CollectionReference households() {
        return db.collection("households");
    }

    public static DocumentReference household(String hid) {
        return households().document(hid);
    }

    public static CollectionReference members(String hid) {
        return household(hid).collection("members");
    }

    public static CollectionReference items(String hid) {
        return household(hid).collection("items");
    }

    public static CollectionReference tags(String hid) {
        return household(hid).collection("tags");
    }

    public static CollectionReference events(String hid) {
        return household(hid).collection("events");
    }

    /**
     * 2026-12-28: the shared "twice a day" price-refresh window claims —
     * households/{hid}/priceSchedule/{day}T{window} → { claimedAt, claimedBy }.
     * One doc per WINDOW; claiming = creating it (create-once).
     * See PriceSchedule.windowId() / ItemsStore.claimWindow().
     */
    public static CollectionReference priceSchedule(String hid) {
        return household(hid).collection("priceSchedule");
    }

    /** 2026-12-20 (v1.5): one doc per recipeId — cooking steps. */
    public static CollectionReference recipes(String hid) {
        return household(hid).collection("recipes");
    }

    public static CollectionReference tokens(String uid) {
        return db.collection("devices").document(uid).collection("tokens");
    }

    /** Self-update config doc: config/app (read by every client on launch). */
    public static DocumentReference appConfig() {
        return db.collection("config").document("app");
    }

    /** The household this user belongs to, read from households/{hid}/members/{uid}… */
    public static Task<QuerySnapshot> findHouseholdByInvite(String code) {
        return households().whereEqualTo("inviteCode", code).limit(1).get();
    }

    /** Is this uid a member of hid? */
    public static Task<QuerySnapshot> findMyMembership(String hid) {
        return members(hid).whereEqualTo("__name__",
                com.google.firebase.firestore.FieldPath.documentId())
                .get();
    }

    /**
     * 2026-12-28 (v1.10): CLAIM THIS WINDOW to sweep — as a single document
     * whose ID IS the window.
     *
     * WHY THE DESIGN CHANGED. The first version kept one counter doc with
     * `used: 0..2` and bumped it inside a transaction. Two problems:
     *
     *   1. A counter is a rich mutable value that two transactions can both
     *      read as 0 — measured on the emulator: two phones claiming at the
     *      same moment both returned success (2 refills for 1 window).
     *   2. A counter has to be CORRECT after the fact; if two sweeps both
     *      ran, the damage is already done (two sets of API credits spent).
     *
     * The fix: one document per WINDOW, named by the window:
     *
     *     households/{hid}/priceSchedule/window/{day}T{window}
     *     (e.g. "2026-12-28T0" morning, "2026-12-28T1" evening)
     *
     * "Claiming" is simply creating that doc. Firestore has a strict
     * uniqueness guarantee on document creation — a create on an existing doc
     * fails with ALREADY_EXISTS (or PERMISSION_DENIED once the rules make it
     * immutable), so there is no read-modify-write and no race to lose:
     *
     *   - the first phone to open in a window creates the doc → it sweeps;
     *   - the second phone's create fails → it does nothing and renders the
     *     prices the first phone published on the item docs. That is literally
     *     "if one phone fetches the data then the same data can be displayed on
     *     the second phone".
     *
     * Returns a Task<Boolean>: true = you own this window's sweep, false = it
     * was already claimed.
     */
    public static Task<Boolean> claimWindowTx(String hid, String windowId) {
        final DocumentReference ref = priceSchedule(hid).document(windowId);
        Map<String, Object> m = new HashMap<>();
        m.put("claimedAt", com.google.firebase.Timestamp.now());
        m.put("claimedBy", Repo.uid());
        return ref.set(m).continueWith(t -> {
            if (t.isSuccessful()) return true;
            Exception e = t.getException();
            if (e instanceof com.google.firebase.firestore.FirebaseFirestoreException) {
                com.google.firebase.firestore.FirebaseFirestoreException.Code code =
                        ((com.google.firebase.firestore.FirebaseFirestoreException) e).getCode();
                if (code == com.google.firebase.firestore.FirebaseFirestoreException.Code.ALREADY_EXISTS
                        || code == com.google.firebase.firestore.FirebaseFirestoreException.Code.PERMISSION_DENIED) {
                    return false;              // already claimed (or immutable) → not ours
                }
            }
            return null;                       // real failure: unknown outcome
        });
    }

    /** Live stream of items of a kind. */
    public static Query itemQuery(String hid, String kind) {
        return items(hid).whereEqualTo("kind", kind).orderBy("addedAt",
                Query.Direction.DESCENDING);
    }
}
