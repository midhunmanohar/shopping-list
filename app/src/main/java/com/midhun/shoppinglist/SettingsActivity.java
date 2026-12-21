package com.midhun.shoppinglist;

import android.content.Intent;
import android.os.Bundle;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import com.midhun.shoppinglist.auth.GoogleAuth;
import com.midhun.shoppinglist.data.HouseholdStore;
import com.midhun.shoppinglist.data.Repo;
import com.midhun.shoppinglist.push.Notifications;

/**
 * Settings (Phase 5): account, notifications, sign out.
 *
 * Decision #5: no self-notify toggle in v1 — notifications are all-members.
 * The notification switch therefore opens the system channel/notification
 * settings (Android won't let an app silently re-enable a channel the user
 * turned off).
 */
public class SettingsActivity extends AppCompatActivity {

    private LinearLayout list;
    private HouseholdStore store;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        setContentView(R.layout.activity_settings);

        store = new HouseholdStore(this);
        list = findViewById(R.id.settings_list);

        View root = findViewById(R.id.settings_root);
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(v.getPaddingLeft(), bars.top + dp(30),
                    v.getPaddingRight(), bars.bottom + dp(10));
            return insets;
        });

        render();
    }

    private void render() {
        list.removeAllViews();

        // Account
        addRow("Account", Repo.displayName() + " · " + Repo.email(), null);
        // Notifications
        addRow("Notifications",
                Notifications.hasPermission(this) ? "On — tap to manage" : "Off — tap to turn on",
                v -> openNotificationSettings());
        // Update check (manual — the launch check is automatic)
        addRow("Check for updates", "Version " + BuildConfig.VERSION_NAME,
                v -> checkForUpdate());
        // 2026-12-21 (v1.8): quick-add pills are device-local prefs. Allow
        // clearing the whole ring from here (the per-pill lever is a
        // long-press on the chip in the add sheet).
        addRow("Quick-add pills",
                com.midhun.shoppinglist.data.RecentNames.load(this).isEmpty()
                        ? "Empty"
                        : "Clear the recent-names shortcuts",
                v -> confirmClearPills());
        // Sign out
        addRow("Sign out", "Sign out of this phone", v -> confirmSignOut());
    }

    private void confirmClearPills() {
        new AlertDialog.Builder(this)
                .setTitle("Clear quick-add pills?")
                .setMessage("Removes the recent-name shortcuts from the add sheet "
                        + "on this phone. Your list and items are not affected.")
                .setPositiveButton("Clear", (d, w) -> {
                    com.midhun.shoppinglist.data.RecentNames.clear(this);
                    Toast.makeText(this, "Quick-add pills cleared", Toast.LENGTH_SHORT).show();
                    render();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Manual update check from Settings (same path as the launch check). */
    private void checkForUpdate() {
        final int current = BuildConfig.VERSION_CODE;
        Toast.makeText(this, "Checking…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            final com.midhun.shoppinglist.data.UpdateChecker.Info info =
                    com.midhun.shoppinglist.data.UpdateChecker.check(current);
            runOnUiThread(() -> {
                if (info == null) {
                    Toast.makeText(this, "You're on the latest version",
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                new AlertDialog.Builder(this)
                        .setTitle("Update available")
                        .setMessage("Shopping List "
                                + (info.versionName == null ? "" : info.versionName)
                                + " is available. Download and install it?")
                        .setPositiveButton("Update", (d, w) -> {
                            try {
                                startActivity(new Intent(Intent.ACTION_VIEW,
                                        android.net.Uri.parse(info.apkUrl)));
                            } catch (Exception e) {
                                Toast.makeText(this, "Could not open the download link",
                                        Toast.LENGTH_SHORT).show();
                            }
                        })
                        .setNegativeButton("Later", null)
                        .show();
            });
        }).start();
    }

    private void openNotificationSettings() {
        // Best: app notification settings (channel + permission in one place).
        Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
        i.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        try {
            startActivity(i);
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:" + getPackageName())));
        }
    }

    private void confirmSignOut() {
        new AlertDialog.Builder(this)
                .setTitle("Sign out")
                .setMessage("Sign out of " + Repo.displayName() + "?")
                .setPositiveButton("Sign out", (d, w) -> {
                    GoogleAuth.signOut();
                    store.clear();
                    startActivity(new Intent(this, GateActivity.class));
                    finish();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void addRow(String title, String sub, View.OnClickListener click) {
        View row = LayoutInflater.from(this).inflate(R.layout.row_item, list, false);
        TextView name = row.findViewById(R.id.item_name);
        TextView meta = row.findViewById(R.id.item_meta);
        View check = row.findViewById(R.id.item_check);
        name.setText(title);
        meta.setText(sub);
        check.setVisibility(View.GONE);
        if (click != null) row.setOnClickListener(click);
        list.addView(row);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
