package com.midhun.shoppinglist;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.widget.RemoteViews;
import android.widget.Toast;

import com.midhun.shoppinglist.data.HouseholdStore;
import com.midhun.shoppinglist.data.ItemsStore;
import com.midhun.shoppinglist.data.TagsStore;

/**
 * 1x1 home-screen widget (Phase 4): one tap adds the configured tag's item —
 * no app screen, no NFC tap. The widget stores the tag's uidHex in prefs
 * (per widget id); the item name is resolved from Firestore at tap time, so
 * re-labelling a tag in Admin updates the widget's label too.
 */
public class TagWidget extends AppWidgetProvider {

    static final String ACTION_ADD = "com.midhun.shoppinglist.WIDGET_ADD";

    @Override
    public void onUpdate(Context c, AppWidgetManager mgr, int[] ids) {
        for (int id : ids) render(c, mgr, id);
    }

    @Override
    public void onReceive(Context c, Intent intent) {
        super.onReceive(c, intent);
        if (ACTION_ADD.equals(intent.getAction())) {
            int id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,
                    AppWidgetManager.INVALID_APPWIDGET_ID);
            addItem(c, id);
        }
    }

    /**
     * Tap handler: read the stored uidHex, resolve the tag, add the item.
     * Runs off the main thread — this is a BroadcastReceiver (10s limit).
     */
    private static void addItem(Context c, int widgetId) {
        SharedPreferences sp = c.getSharedPreferences("widget", Context.MODE_PRIVATE);
        String uidHex = sp.getString("uid_" + widgetId, null);
        String hid = new HouseholdStore(c).hid();
        if (uidHex == null || hid == null) {
            Toast.makeText(c, "Widget not configured", Toast.LENGTH_SHORT).show();
            return;
        }
        final Context ctx = c;
        new Thread(() -> {
            TagsStore.TagCfg tag = TagsStore.resolve(hid, uidHex);
            if (tag == null) {
                android.os.Handler h = new android.os.Handler(ctx.getMainLooper());
                h.post(() -> Toast.makeText(ctx, "Tag not configured",
                        Toast.LENGTH_SHORT).show());
                return;
            }
            if (TagsStore.isPending(hid, uidHex)) {
                android.os.Handler h = new android.os.Handler(ctx.getMainLooper());
                h.post(() -> Toast.makeText(ctx, "Already on list",
                        Toast.LENGTH_SHORT).show());
                return;
            }
            String id = ItemsStore.addFromTag(hid, tag.itemName, uidHex);
            android.os.Handler h = new android.os.Handler(ctx.getMainLooper());
            if (ItemsStore.DUPLICATE.equals(id)) {
                h.post(() -> Toast.makeText(ctx, "Already on list",
                        Toast.LENGTH_SHORT).show());
            } else if (id != null) {
                h.post(() -> Toast.makeText(ctx, "Added " + tag.itemName,
                        Toast.LENGTH_SHORT).show());
            } else {
                h.post(() -> Toast.makeText(ctx, "Could not add",
                        Toast.LENGTH_SHORT).show());
            }
        }).start();
    }

    /** Render one widget: label from the stored uid (resolved lazily). */
    static void render(Context c, AppWidgetManager mgr, int widgetId) {
        SharedPreferences sp = c.getSharedPreferences("widget", Context.MODE_PRIVATE);
        String uidHex = sp.getString("uid_" + widgetId, null);
        String label = sp.getString("label_" + widgetId, null);

        RemoteViews views = new RemoteViews(c.getPackageName(), R.layout.widget_tag);
        views.setTextViewText(R.id.widget_label, label == null ? "Add tag" : label);

        Intent i = new Intent(c, TagWidget.class);
        i.setAction(ACTION_ADD);
        i.putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId);
        // Distinct requestCode per widget so PendingIntents don't collide.
        PendingIntent pi = PendingIntent.getBroadcast(c, widgetId, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        views.setOnClickPendingIntent(R.id.widget_root, pi);

        mgr.updateAppWidget(widgetId, views);

        // Refresh the label from the tag if the stored one is stale.
        if (uidHex != null) {
            final Context ctx = c;
            final String hid = new HouseholdStore(c).hid();
            if (hid != null) {
                new Thread(() -> {
                    TagsStore.TagCfg tag = TagsStore.resolve(hid, uidHex);
                    if (tag != null && !tag.itemName.equals(label)) {
                        sp.edit().putString("label_" + widgetId, tag.itemName).apply();
                        android.os.Handler h = new android.os.Handler(ctx.getMainLooper());
                        h.post(() -> {
                            RemoteViews v2 = new RemoteViews(ctx.getPackageName(),
                                    R.layout.widget_tag);
                            v2.setTextViewText(R.id.widget_label, tag.itemName);
                            v2.setOnClickPendingIntent(R.id.widget_root, pi);
                            mgr.updateAppWidget(widgetId, v2);
                        });
                    }
                }).start();
            }
        }
    }
}
