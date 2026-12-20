package com.midhun.shoppinglist.data;

import com.google.android.gms.tasks.Task;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.firestore.CollectionReference;
import com.google.firebase.firestore.DocumentReference;
import com.google.firebase.firestore.FirebaseFirestore;
import com.google.firebase.firestore.Query;
import com.google.firebase.firestore.QuerySnapshot;
import com.google.firebase.firestore.SetOptions;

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

    /** Live stream of items of a kind. */
    public static Query itemQuery(String hid, String kind) {
        return items(hid).whereEqualTo("kind", kind).orderBy("addedAt",
                Query.Direction.DESCENDING);
    }
}
