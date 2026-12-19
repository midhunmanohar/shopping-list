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
        FirebaseMessaging.getInstance().getToken().addOnSuccessListener(token -> {
            if (token == null || token.isEmpty()) return;
            new Thread(() -> {
                try {
                    Map<String, Object> m = new HashMap<>();
                    m.put("fcmToken", token);
                    m.put("platform", "android");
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
