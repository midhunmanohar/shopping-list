package com.midhun.shoppinglist.push;

import android.util.Log;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

/**
 * Receives FCM messages. Background messages are rendered by the system from
 * the `notification` block; foreground messages arrive here and must be shown
 * manually (Phase 3).
 */
public class PushService extends FirebaseMessagingService {

    private static final String TAG = "PushService";

    @Override
    public void onNewToken(String token) {
        Log.i(TAG, "new FCM token");
        PushRegistrar.register();
    }

    @Override
    public void onMessageReceived(RemoteMessage message) {
        Log.i(TAG, "message: " + message.getData());
        String title = null, body = null;
        if (message.getNotification() != null) {
            title = message.getNotification().getTitle();
            body = message.getNotification().getBody();
        }
        // Some payloads carry the copy only in data (data-only messages).
        if (title == null) title = message.getData().get("title");
        if (body == null) body = message.getData().get("body");
        if (title == null && body == null) return;

        String itemId = message.getData().get("itemId");
        Notifications.show(getApplicationContext(), title, body, itemId);
    }
}
