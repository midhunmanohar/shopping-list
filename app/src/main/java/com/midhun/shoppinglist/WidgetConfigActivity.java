package com.midhun.shoppinglist;

import android.app.Activity;
import android.appwidget.AppWidgetManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.midhun.shoppinglist.data.HouseholdStore;
import com.midhun.shoppinglist.data.TagsStore;

import java.util.List;

/**
 * Widget configuration (Phase 4): pick which NFC tag the 1x1 widget should add.
 * Launched by the launcher when the user drops the widget on the home screen.
 */
public class WidgetConfigActivity extends AppCompatActivity {

    private int widgetId = AppWidgetManager.INVALID_APPWIDGET_ID;
    private String hid;
    private LinearLayout list;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_widget_config);

        list = findViewById(R.id.widget_config_list);
        hid = new HouseholdStore(this).hid();

        Intent in = getIntent();
        if (in != null) {
            widgetId = in.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,
                    AppWidgetManager.INVALID_APPWIDGET_ID);
        }
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            setResult(RESULT_CANCELED);
            finish();
            return;
        }
        // 2026-12-19: if the widget was pinned from the Admin tab's "Home
        // widgets" sheet, the tag to bind is already chosen — apply it and
        // finish so the launcher completes the pin without a second picker.
        if (applyPreselection()) return;
        loadTags();
    }

    /**
     * Honour a preselected tag (set by MainActivity.pinWidget). Returns true
     * when it bound the tag and finished; false to fall through to the picker.
     */
    private boolean applyPreselection() {
        String uid = getSharedPreferences("widget", MODE_PRIVATE)
                .getString("pending_widget_uid", null);
        if (uid == null) return false;
        // Consume it so a later manual drop still shows the picker.
        getSharedPreferences("widget", MODE_PRIVATE).edit()
                .remove("pending_widget_uid").remove("pending_widget_label").apply();
        if (hid == null) return false;
        new Thread(() -> {
            TagsStore.TagCfg tag = TagsStore.resolve(hid, uid);
            runOnUiThread(() -> {
                if (tag != null) pick(tag); else loadTags();
            });
        }).start();
        return true;
    }

    private void loadTags() {
        if (hid == null) { finish(); return; }
        new Thread(() -> {
            List<TagsStore.TagCfg> tags = TagsStore.list(hid);
            runOnUiThread(() -> render(tags));
        }).start();
    }

    private void render(List<TagsStore.TagCfg> tags) {
        list.removeAllViews();
        if (tags.isEmpty()) {
            TextView t = new TextView(this);
            t.setText("No tags configured yet. Add one from Admin → Tags first.");
            t.setTextSize(13);
            t.setTextColor(getColor(R.color.text_meta));
            list.addView(t);
            return;
        }
        for (TagsStore.TagCfg tag : tags) {
            if (!tag.active) continue;
            View row = LayoutInflater.from(this).inflate(R.layout.row_item, list, false);
            TextView name = row.findViewById(R.id.item_name);
            TextView meta = row.findViewById(R.id.item_meta);
            View check = row.findViewById(R.id.item_check);
            name.setText(tag.itemName);
            meta.setText(tag.label == null ? tag.uidHex : tag.label);
            check.setVisibility(View.GONE);
            row.setOnClickListener(v -> pick(tag));
            list.addView(row);
        }
    }

    private void pick(TagsStore.TagCfg tag) {
        SharedPreferences sp = getSharedPreferences("widget", MODE_PRIVATE);
        sp.edit()
                .putString("uid_" + widgetId, tag.uidHex)
                .putString("label_" + widgetId, tag.itemName)
                .apply();

        // Tell the launcher the widget is configured, then render it.
        AppWidgetManager mgr = AppWidgetManager.getInstance(this);
        TagWidget.render(this, mgr, widgetId);

        Intent result = new Intent();
        result.putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId);
        setResult(RESULT_OK, result);
        finish();
    }
}
