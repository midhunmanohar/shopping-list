package com.midhun.shoppinglist.push;

import android.util.Log;

import com.google.android.gms.tasks.Tasks;
import com.google.firebase.Timestamp;
import com.google.firebase.messaging.FirebaseMessaging;
import com.midhun.shoppinglist.data.Repo;

import java.util.HashMap;
import java.util.Map;

/**
 * Registers this device's FCM token under devices/{uid}/tokens/{token-id}.
 * The Cloud Functions (Phase 3) read these to fan out to both phones.
 */
public class PushRegistrar {

    private static final String TAG = "PushRegistrar";

    /** Call after sign-in. Safe to call repeatedly; same token = same doc id. */
    public static void register() {
        String uid = Repo.uid();
        if (uid == null) return;
        final String pkg = com.midhun.shoppinglist.BuildConfig.APPLICATION_ID;
        FirebaseMessaging.getInstance().getToken().addOnSuccessListener(token -> {
            if (token == null || token.isEmpty()) return;
            new Thread(() -> {
                try {
                    Map<String, Object> m = new HashMap<>();
                    m.put("fcmToken", token);
                    m.put("platform", "android");
                    // 2026-12-28 (Midhun): WHICH APP this token belongs to.
                    // Both builds sign in with the same Google account, so
                    // devices/{uid}/tokens is shared by the prod app and the
                    // staging app — without this tag the Cloud Function fans
                    // out to BOTH, and a test notification added from staging
                    // shows up on the production phone (he saw exactly that).
                    // allTokensForHousehold() now drops tokens whose package
                    // does not match the household the event came from.
                    m.put("pkg", pkg);
                    m.put("lastSeen", Timestamp.now());
                    // token is the doc id so re-register overwrites in place
                    Tasks.await(Repo.tokens(uid).document(token).set(m));
                } catch (Exception e) {
                    Log.w(TAG, "token write failed: " + e.getMessage());
                }
            }).start();
        });
    }
}
