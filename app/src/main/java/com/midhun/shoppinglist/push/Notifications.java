package com.midhun.shoppinglist.push;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;

import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;

import com.midhun.shoppinglist.MainActivity;
import com.midhun.shoppinglist.R;

/**
 * Local notification plumbing for the FCM messages the Phase 3 Cloud Functions
 * send. The manifest declares `shopping_list` as default_notification_channel_id;
 * that channel must exist on device or Android 8+ silently drops the push.
 */
public class Notifications {

    public static final String CHANNEL_ID = "shopping_list";
    public static final String CHANNEL_NAME = "Shopping List";

    /** Create the notification channel. Call once per process start (idempotent). */
    public static void ensureChannel(Context c) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return;

        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription("List changes and reminder alerts");
        ch.enableVibration(true);
        nm.createNotificationChannel(ch);
    }

    /**
     * Android 13+ requires a runtime POST_NOTIFICATIONS grant. Returns true if
     * we already have it; the caller can then request it via ActivityCompat.
     */
    public static boolean hasPermission(Context c) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true;
        return ContextCompat.checkSelfPermission(c,
                android.Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** Request POST_NOTIFICATIONS on Android 13+ (no-op elsewhere). */
    public static void requestPermission(android.app.Activity a, int requestCode) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasPermission(a)) {
            ActivityCompat.requestPermissions(a,
                    new String[]{android.Manifest.permission.POST_NOTIFICATIONS},
                    requestCode);
        }
    }

    /**
     * Show a notification locally. Used by PushService.onMessageReceived for
     * foreground messages (FCM does not render those itself when the app is
     * in the foreground).
     */
    public static void show(Context c, String title, String body, String itemId) {
        ensureChannel(c);
        if (!hasPermission(c)) return;

        Intent i = new Intent(c, MainActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(c, 0, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        NotificationCompat.Builder b = new NotificationCompat.Builder(c, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notif)
                .setContentTitle(title == null ? "Shopping List" : title)
                .setContentText(body == null ? "" : body)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi);

        int id = (int) (System.currentTimeMillis() & 0x7fffffff);
        NotificationManagerCompat.from(c).notify(id, b.build());
    }
}
