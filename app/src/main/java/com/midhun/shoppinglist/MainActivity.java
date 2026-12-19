package com.midhun.shoppinglist;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.firebase.firestore.DocumentSnapshot;
import com.google.firebase.firestore.ListenerRegistration;
import com.google.firebase.firestore.Query;
import com.google.firebase.firestore.QueryDocumentSnapshot;
import com.midhun.shoppinglist.data.HouseholdStore;
import com.midhun.shoppinglist.data.Item;
import com.midhun.shoppinglist.data.ItemsStore;
import com.midhun.shoppinglist.data.TagsStore;
import com.midhun.shoppinglist.data.Repo;

import java.util.ArrayList;
import java.util.List;

/**
 * Main screen: Shopping / Reminders / Scan / Admin tabs.
 * Shopping + Reminders are live Firestore queries; add via the sheet.
 * Scan (Phase 4 NFC) and Admin (tags/invite) are placeholders for now.
 */
public class MainActivity extends AppCompatActivity {

    private static final String[] TABS = {"Shop", "Remind", "Scan", "Admin"};
    private static final int[] TAB_ICONS = {
            R.drawable.ic_tab_shop, R.drawable.ic_tab_remind,
            R.drawable.ic_tab_scan, R.drawable.ic_tab_admin};

    private String hid;
    private HouseholdStore store;
    private int activeTab = 0;

    private LinearLayout listContainer;
    private LinearLayout tabbar;
    private TextView screenTitle, navAction, fab, search;

    private ListenerRegistration listener;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        setContentView(R.layout.activity_main);

        applyInsets();

        store = new HouseholdStore(this);
        hid = getIntent().getStringExtra("hid");
        if (hid == null) hid = store.hid();
        if (hid == null) { finish(); return; }

        // Phase 3: create the FCM notification channel + ask for the Android 13
        // POST_NOTIFICATIONS grant (declared in the manifest).
        com.midhun.shoppinglist.push.Notifications.ensureChannel(this);
        com.midhun.shoppinglist.push.Notifications.requestPermission(this, 1001);
        com.midhun.shoppinglist.push.PushRegistrar.register();

        listContainer = findViewById(R.id.list_container);
        tabbar = findViewById(R.id.tabbar);
        screenTitle = findViewById(R.id.screen_title);
        navAction = findViewById(R.id.nav_action);
        fab = findViewById(R.id.fab);
        search = findViewById(R.id.search);

        buildTabbar();
        fab.setOnClickListener(v -> openAddSheet());
        navAction.setOnClickListener(v ->
                startActivity(new android.content.Intent(this, SettingsActivity.class)));

        showTab(0);

        // 2026-12-19: self-update check on launch (off the UI thread — it does
        // a blocking Firestore read). If a newer version is published we show
        // an "Update" dialog; tapping it opens the APK URL in the browser and
        // Android's installer updates over this install.
        maybeOfferUpdate();
    }

    /** Fire-and-forget update check; never blocks or breaks the list. */
    private void maybeOfferUpdate() {
        final int current = BuildConfig.VERSION_CODE;
        new Thread(() -> {
            final com.midhun.shoppinglist.data.UpdateChecker.Info info =
                    com.midhun.shoppinglist.data.UpdateChecker.check(current);
            if (info == null) return;
            runOnUiThread(() -> showUpdateDialog(info));
        }).start();
    }

    private void showUpdateDialog(com.midhun.shoppinglist.data.UpdateChecker.Info info) {
        if (isFinishing()) return;
        String title = "Update available";
        StringBuilder msg = new StringBuilder();
        msg.append("Shopping List ").append(info.versionName == null ? "" : info.versionName)
           .append(" is available.\n\n");
        if (info.notes != null && !info.notes.trim().isEmpty()) {
            msg.append(info.notes.trim()).append("\n\n");
        }
        msg.append("Tap Update to download and install.");
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(msg.toString())
                .setPositiveButton("Update", (d, w) -> openApkUrl(info.apkUrl))
                .setNegativeButton("Later", null)
                .show();
    }

    /** Open the APK download URL — the system browser hands it to the installer. */
    private void openApkUrl(String url) {
        try {
            startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse(url)));
        } catch (Exception e) {
            Toast.makeText(this, "Could not open the download link", Toast.LENGTH_SHORT).show();
        }
    }

    private String lastCleanupDay = null;

    /**
     * 2026-12-18: ordered/done items clear the next calendar day. Runs on
     * resume, guarded so it only fires once per day per app process.
     */
    @Override
    protected void onResume() {
        super.onResume();
        String today = new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                .format(new java.util.Date());
        if (hid == null || today.equals(lastCleanupDay)) return;
        lastCleanupDay = today;
        new Thread(() -> {
            java.util.List<String> removed = ItemsStore.deleteOrderedBeforeToday(hid);
            ItemsStore.deleteDoneBeforeToday(hid);
            if (!removed.isEmpty()) {
                runOnUiThread(() -> Toast.makeText(this,
                        "Cleared " + removed.size() + " ordered item(s) from yesterday",
                        Toast.LENGTH_SHORT).show());
            }
        }).start();
    }

    private void applyInsets() {
        View root = findViewById(R.id.root);
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(0, bars.top, 0, bars.bottom);
            return insets;
        });
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ---------------- tab bar ----------------

    private void buildTabbar() {
        tabbar.removeAllViews();
        for (int i = 0; i < TABS.length; i++) {
            LinearLayout slot = new LinearLayout(this);
            slot.setOrientation(LinearLayout.VERTICAL);
            slot.setLayoutParams(new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            slot.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
            slot.setPadding(0, dp(8), 0, dp(8));

            ImageView ic = new ImageView(this);
            ic.setImageResource(TAB_ICONS[i]);
            ic.setLayoutParams(new LinearLayout.LayoutParams(dp(26), dp(26)));
            ic.setScaleType(ImageView.ScaleType.FIT_CENTER);
            ic.setColorFilter(getColor(i == activeTab ? R.color.accent : R.color.text_section));

            TextView label = new TextView(this);
            label.setText(TABS[i]);
            label.setTextSize(11);
            label.setTypeface(null, android.graphics.Typeface.BOLD);
            label.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
            label.setTextColor(getColor(i == activeTab ? R.color.accent : R.color.text_section));

            slot.addView(ic);
            slot.addView(label);

            final int idx = i;
            slot.setOnClickListener(v -> showTab(idx));
            tabbar.addView(slot);
        }
    }

    // ---------------- tab switching ----------------

    private void showTab(int idx) {
        activeTab = idx;
        // NFC foreground dispatch only while the Scan tab is showing.
        if (idx != 2) enableNfcDispatch(false);
        buildTabbar();
        if (listener != null) { listener.remove(); listener = null; }
        listContainer.removeAllViews();

        if (idx == 0) {
            screenTitle.setText("Shopping");
            search.setVisibility(View.VISIBLE);
            fab.setVisibility(View.VISIBLE);
            listenItems("shopping");
        } else if (idx == 1) {
            screenTitle.setText("Reminders");
            search.setVisibility(View.GONE);
            fab.setVisibility(View.VISIBLE);
            listenItems("reminder");
        } else if (idx == 2) {
            screenTitle.setText("Scan");
            search.setVisibility(View.GONE);
            fab.setVisibility(View.GONE);
            showScanTab();
        } else {
            screenTitle.setText("Admin");
            search.setVisibility(View.GONE);
            fab.setVisibility(View.GONE);
            showAdmin();
        }
    }

    /**
     * Scan tab (Phase 4): "hold a tag to your phone" instructions. Foreground
     * dispatch is enabled while this tab is visible so a scan that doesn't
     * match the NDEF filter still reaches us.
     */
    private void showScanTab() {
        View v = LayoutInflater.from(this).inflate(R.layout.fragment_scan, listContainer, false);
        listContainer.addView(v);
        enableNfcDispatch(true);
    }

    private android.nfc.NfcAdapter nfcAdapter;

    private void enableNfcDispatch(boolean on) {
        if (nfcAdapter == null) {
            nfcAdapter = android.nfc.NfcAdapter.getDefaultAdapter(this);
        }
        if (nfcAdapter == null) return;
        if (on) {
            android.app.PendingIntent pi = android.app.PendingIntent.getActivity(this, 0,
                    new android.content.Intent(this, getClass())
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    android.app.PendingIntent.FLAG_MUTABLE
                            | android.app.PendingIntent.FLAG_UPDATE_CURRENT);
            nfcAdapter.enableForegroundDispatch(this, pi, null, null);
        } else {
            try { nfcAdapter.disableForegroundDispatch(this); } catch (Exception ignored) { }
        }
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // A tag held while the Scan tab is visible: hand off to ScanActivity.
        android.nfc.Tag tag = intent.getParcelableExtra(android.nfc.NfcAdapter.EXTRA_TAG);
        if (tag != null && activeTab == 2) {
            String uidHex = com.midhun.shoppinglist.nfc.NfcTag.uidHex(tag);
            enableNfcDispatch(false);
            android.content.Intent i = new android.content.Intent(this, ScanActivity.class);
            i.setAction(android.nfc.NfcAdapter.ACTION_NDEF_DISCOVERED);
            i.putExtra("uidHex", uidHex);
            startActivity(i);
        }
    }

    private void showPlaceholder(String title, String body) {
        TextView t = new TextView(this);
        t.setText(body);
        t.setTextSize(13);
        t.setTextColor(getColor(R.color.text_meta));
        t.setGravity(android.view.Gravity.CENTER);
        t.setPadding(0, dp(90), 0, 0);
        t.setLineSpacing(1.4f * dp(1), 1.4f);
        listContainer.addView(t);
    }

    private void showAdmin() {
        // Role can change server-side (admin promotes/removes a member). The
        // cached value in prefs is only written at login, so re-read it when
        // the Admin tab opens and re-render if it actually changed.
        final boolean wasAdmin = store.isAdmin();
        new Thread(() -> {
            store.refreshRole(hid);
            boolean nowAdmin = store.isAdmin();
            if (nowAdmin != wasAdmin && activeTab == 3) {
                runOnUiThread(() -> {
                    listContainer.removeAllViews();
                    showAdmin();
                });
            }
        }).start();

        TextView head = new TextView(this);
        head.setText("Signed in as " + Repo.displayName()
                + (wasAdmin ? " (admin)" : " (member)"));
        head.setTextSize(13);
        head.setTextColor(getColor(R.color.text_meta));
        head.setPadding(0, dp(8), 0, dp(14));
        listContainer.addView(head);

        if (wasAdmin) {
            // currentInviteCode() blocks on Tasks.await — fetch off the UI thread.
            addAdminCard("Invite code", "…");
            new Thread(() -> {
                String code = store.currentInviteCode(hid);
                runOnUiThread(() -> {
                    if (activeTab != 3) return;
                    listContainer.removeAllViews();
                    showAdminWithCode(code);
                });
            }).start();
            addAdminCard("Rotate invite", "Tap to generate a new 24h code");
            addAdminCard("NFC tags", "Scan a tag to configure it");
        } else {
            // Partner (member): no invite code, no tag admin (rules: only the
            // admin writes tags). Show the household name + what they can
            // actually do. Widgets ARE allowed — see tagWidgetsForMember().
            addAdminCard("Household", "…");
            addAdminCard("Home widgets", "Add a tag shortcut to your home screen");
            new Thread(() -> {
                String name = store.householdName(hid);
                runOnUiThread(() -> {
                    if (activeTab != 3) return;
                    listContainer.removeAllViews();
                    showMemberView(name);
                });
            }).start();
            addAdminCard("Role", "Member — add and order items on both phones");
        }
    }

    /** Admin tab for a partner (member): household name + role, no invite code. */
    private void showMemberView(String householdName) {
        TextView head = new TextView(this);
        head.setText("Signed in as " + Repo.displayName() + " (member)");
        head.setTextSize(13);
        head.setTextColor(getColor(R.color.text_meta));
        head.setPadding(0, dp(8), 0, dp(14));
        listContainer.addView(head);

        addAdminCard("Household", householdName == null ? "Your household" : householdName);
        addAdminCard("Role", "Member — add and order items on both phones");
        addAdminCard("Home widgets", "Add a tag shortcut to your home screen");
        addAdminCard("NFC tags", "Configured by Midhun (admin)");
    }

    private void addAdminCard(String title, String sub) {
        View row = LayoutInflater.from(this).inflate(R.layout.row_item, listContainer, false);
        TextView name = row.findViewById(R.id.item_name);
        TextView meta = row.findViewById(R.id.item_meta);
        View check = row.findViewById(R.id.item_check);
        name.setText(title);
        meta.setText(sub);
        check.setVisibility(View.GONE);
        if ("Rotate invite".equals(title)) {
            row.setOnClickListener(v -> {
                new Thread(() -> {
                    String c = store.rotateInvite(hid);
                    runOnUiThread(() -> {
                        screenTitle.setText("Admin");
                        listContainer.removeAllViews();
                        showAdmin();
                        Toast.makeText(this, "New code: " + c, Toast.LENGTH_LONG).show();
                    });
                }).start();
            });
        } else if ("NFC tags".equals(title)) {
            row.setOnClickListener(v ->
                    startActivity(new android.content.Intent(this, TagAdminActivity.class)));
        } else if ("Home widgets".equals(title)) {
            row.setOnClickListener(v -> tagWidgetsForMember());
        } else if ("Share invite".equals(title)) {
            row.setOnClickListener(v -> shareInvite(lastInviteCode));
        }
        listContainer.addView(row);
    }

    /**
     * 2026-12-19 (Midhun): "can the partner login also add widget items from
     * NFC tags?" — yes. A member may READ tags (firestore.rules allows
     * isMember(hid) on the tags subcollection) so the widget works on her
     * phone; they just can't WRITE tag configs, so this is a pick-and-pin
     * sheet rather than TagAdminActivity.
     */
    private void tagWidgetsForMember() {
        new Thread(() -> {
            java.util.List<TagsStore.TagCfg> all = TagsStore.list(hid);
            java.util.List<TagsStore.TagCfg> active = new java.util.ArrayList<>();
            for (TagsStore.TagCfg t : all) if (t.active) active.add(t);
            runOnUiThread(() -> {
                if (active.isEmpty()) {
                    new androidx.appcompat.app.AlertDialog.Builder(this)
                            .setTitle("Home widgets")
                            .setMessage("No NFC tags are configured yet. Midhun (admin) "
                                    + "needs to add one first — then it shows up here.")
                            .setPositiveButton("OK", null)
                            .show();
                    return;
                }
                final String[] labels = new String[active.size()];
                for (int i = 0; i < active.size(); i++) {
                    TagsStore.TagCfg t = active.get(i);
                    String lbl = t.label == null || t.label.trim().isEmpty()
                            ? t.itemName : t.label;
                    labels[i] = lbl + "  —  adds " + t.itemName;
                }
                new androidx.appcompat.app.AlertDialog.Builder(this)
                        .setTitle("Add a tag to your home screen")
                        .setItems(labels, (d, which) -> pinWidget(active.get(which)))
                        .setNegativeButton("Cancel", null)
                        .show();
            });
        }).start();
    }

    /** Ask the launcher to pin the 1x1 widget, pre-bound to this tag. */
    private void pinWidget(TagsStore.TagCfg tag) {
        if (android.os.Build.VERSION.SDK_INT < 26) {
            Toast.makeText(this, "Add the widget from your home screen", Toast.LENGTH_LONG).show();
            return;
        }
        android.app.PendingIntent pi = android.app.PendingIntent.getActivity(this, 0,
                new android.content.Intent(this, WidgetConfigActivity.class),
                android.app.PendingIntent.FLAG_UPDATE_CURRENT
                        | android.app.PendingIntent.FLAG_IMMUTABLE);
        // Remember the preselection; WidgetConfigActivity consumes it and falls
        // back to its normal picker if it's missing or stale.
        prefs().edit().putString("pending_widget_uid", tag.uidHex)
                .putString("pending_widget_label", tag.itemName).apply();
        android.appwidget.AppWidgetManager mgr =
                android.appwidget.AppWidgetManager.getInstance(this);
        if (mgr.isRequestPinAppWidgetSupported()) {
            // requestPinAppWidget(provider, extras, successCallback): extras are
            // delivered to the provider, the callback fires WidgetConfigActivity
            // so the tag chosen in the sheet gets bound without a second picker.
            mgr.requestPinAppWidget(new android.content.ComponentName(this, TagWidget.class),
                    null, pi);
        } else {
            // Launcher has no pin API — read the pin flow at the system level.
            Toast.makeText(this, "Open your home screen → widgets → Shopping List",
                    Toast.LENGTH_LONG).show();
        }
    }

    /** Last invite code fetched for the Admin tab (share sheet needs it). */
    private String lastInviteCode;

    /** Admin tab with a known invite code (avoids a second blocking read). */
    private void showAdminWithCode(String code) {
        lastInviteCode = code;
        TextView head = new TextView(this);
        head.setText("Signed in as " + Repo.displayName() + " (admin)");
        head.setTextSize(13);
        head.setTextColor(getColor(R.color.text_meta));
        head.setPadding(0, dp(8), 0, dp(14));
        listContainer.addView(head);
        addAdminCard("Invite code", code == null ? "…" : code);
        addAdminCard("Share invite", "Send the code to your partner");
        addAdminCard("Rotate invite", "Tap to generate a new 24h code");
        addAdminCard("NFC tags", "Scan a tag to configure it");
        addAdminCard("Members", "…");
        new Thread(() -> {
            java.util.List<HouseholdStore.Member> ms = store.members(hid);
            runOnUiThread(() -> {
                if (activeTab != 3) return;
                renderMembersCard(ms);
            });
        }).start();
    }

    /** Update the Members card's subtitle once the list is loaded. */
    private void renderMembersCard(java.util.List<HouseholdStore.Member> ms) {
        for (int i = 0; i < listContainer.getChildCount(); i++) {
            View row = listContainer.getChildAt(i);
            TextView name = row.findViewById(R.id.item_name);
            TextView meta = row.findViewById(R.id.item_meta);
            if (name != null && "Members".equals(name.getText().toString())) {
                StringBuilder sb = new StringBuilder();
                for (int j = 0; j < ms.size(); j++) {
                    HouseholdStore.Member m = ms.get(j);
                    if (j > 0) sb.append(", ");
                    sb.append(m.displayName == null ? "?" : m.displayName);
                }
                meta.setText(ms.isEmpty() ? "No members" : sb.toString());
                row.setOnClickListener(v -> openMembersDialog());
                return;
            }
        }
    }

    /** Members list dialog: who joined + admin can remove a member. */
    private void openMembersDialog() {
        new Thread(() -> {
            java.util.List<HouseholdStore.Member> ms = store.members(hid);
            runOnUiThread(() -> {
                final String[] labels = new String[ms.size()];
                for (int i = 0; i < ms.size(); i++) {
                    HouseholdStore.Member m = ms.get(i);
                    labels[i] = (m.displayName == null ? "(no name)" : m.displayName)
                            + "  —  " + (m.role == null ? "member" : m.role);
                }
                new androidx.appcompat.app.AlertDialog.Builder(this)
                        .setTitle("Members")
                        .setItems(labels, (d, which) -> {
                            HouseholdStore.Member m = ms.get(which);
                            if ("admin".equals(m.role)) return; // can't remove the admin
                            confirmRemoveMember(m);
                        })
                        .setPositiveButton("Close", null)
                        .show();
            });
        }).start();
    }

    private void confirmRemoveMember(HouseholdStore.Member m) {
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Remove " + (m.displayName == null ? "member" : m.displayName) + "?")
                .setMessage("They will lose access to the list until invited again.")
                .setPositiveButton("Remove", (d, w) -> new Thread(() -> {
                    boolean ok = store.removeMember(hid, m.uid);
                    runOnUiThread(() -> {
                        Toast.makeText(this, ok ? "Removed" : "Could not remove",
                                Toast.LENGTH_SHORT).show();
                        listContainer.removeAllViews();
                        showAdmin();
                    });
                }).start())
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Share sheet for the invite code. */
    private void shareInvite(String code) {
        String msg = "Join our Shopping List. Open the app, sign in with Google, "
                + "then tap \"Join with code\" and enter: " + (code == null ? "" : code);
        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_SEND);
        i.setType("text/plain");
        i.putExtra(android.content.Intent.EXTRA_TEXT, msg);
        startActivity(android.content.Intent.createChooser(i, "Share invite code"));
    }

    // ---------------- live item list ----------------

    private void listenItems(String kind) {
        Query q = Repo.itemQuery(hid, kind);
        listener = q.addSnapshotListener((snaps, e) -> {
            if (e != null) {
                listContainer.removeAllViews();
                TextView t = new TextView(this);
                t.setText("Could not load: " + e.getMessage());
                t.setTextSize(12);
                t.setTextColor(getColor(R.color.text_meta));
                listContainer.addView(t);
                return;
            }
            if (snaps == null) return;
            List<Item> pending = new ArrayList<>();
            List<Item> done = new ArrayList<>();
            for (DocumentSnapshot d : snaps.getDocuments()) {
                if (d.getBoolean("deleted") != null && d.getBoolean("deleted")) continue;
                Item it = ItemsStore.map(d);
                if (it.isPending()) pending.add(it); else done.add(it);
            }
            renderList(kind, pending, done);
        });
    }

    /**
     * Phase 5: the Ordered/Done section is collapsible — tap the header to
     * expand/collapse. State remembered per kind in prefs (default collapsed
     * so the glance test stays "what do I still need to buy").
     */
    private void renderList(String kind, List<Item> pending, List<Item> done) {
        listContainer.removeAllViews();
        boolean reminder = "reminder".equals(kind);

        addSection("Pending · " + pending.size());
        if (pending.isEmpty()) addEmpty(reminder ? "No reminders yet." : "Nothing to buy.");
        for (Item it : pending) addRow(it, false);

        if (!done.isEmpty()) {
            boolean expanded = isHistoryExpanded(kind);
            addHistoryHeader((reminder ? "Done · " : "Ordered · ") + done.size(),
                    expanded, kind, pending, done);
            if (expanded) {
                for (Item it : done) addRow(it, true);
            }
        }
    }

    private android.content.SharedPreferences prefs() {
        return getApplicationContext().getSharedPreferences("shopping_prefs",
                MODE_PRIVATE);
    }

    private boolean isHistoryExpanded(String kind) {
        return prefs().getBoolean("history_open_" + kind, false);
    }

    /** Section header that toggles the Ordered/Done list. */
    private void addHistoryHeader(String text, boolean expanded, String kind,
                                  List<Item> pending, List<Item> done) {
        TextView tv = new TextView(this);
        tv.setText((expanded ? "▾ " : "▸ ") + text + (expanded ? "" : "  tap to show"));
        tv.setTextSize(11);
        tv.setTypeface(null, android.graphics.Typeface.BOLD);
        tv.setTextColor(getColor(R.color.text_section));
        tv.setAllCaps(true);
        tv.setLetterSpacing(0.1f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(14);
        lp.bottomMargin = dp(10);
        lp.leftMargin = dp(4);
        tv.setLayoutParams(lp);
        tv.setOnClickListener(v -> {
            prefs().edit().putBoolean("history_open_" + kind, !expanded).apply();
            renderList(kind, pending, done);
        });
        listContainer.addView(tv);
    }

    private void addEmpty(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(13);
        t.setTextColor(getColor(R.color.text_meta));
        t.setPadding(dp(4), dp(4), 0, dp(10));
        listContainer.addView(t);
    }

    private void addSection(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(11);
        tv.setTypeface(null, android.graphics.Typeface.BOLD);
        tv.setTextColor(getColor(R.color.text_section));
        tv.setAllCaps(true);
        tv.setLetterSpacing(0.1f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(14);
        lp.bottomMargin = dp(10);
        lp.leftMargin = dp(4);
        tv.setLayoutParams(lp);
        listContainer.addView(tv);
    }

    private void addRow(Item it, boolean done) {
        View row = LayoutInflater.from(this).inflate(R.layout.row_item, listContainer, false);
        TextView name = row.findViewById(R.id.item_name);
        TextView meta = row.findViewById(R.id.item_meta);
        View check = row.findViewById(R.id.item_check);
        TextView pill = row.findViewById(R.id.item_pill);

        name.setText(it.name);
        meta.setText(metaLine(it));
        check.setSelected(done);
        if (done) row.setAlpha(0.55f);

        if (it.isReminder() && it.dueAt != null && !done) {
            pill.setVisibility(View.VISIBLE);
            pill.setText("DUE");
        }

        // tap checkbox (or row) -> complete
        View.OnClickListener complete = v -> {
            if (done) return;
            new Thread(() -> {
                boolean ok = ItemsStore.complete(hid, it.id, it.kind);
                runOnUiThread(() -> {
                    if (!ok) Toast.makeText(this, "Could not update", Toast.LENGTH_SHORT).show();
                });
            }).start();
        };
        check.setOnClickListener(complete);

        // long-press -> delete
        row.setOnLongClickListener(v -> {
            new androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("Remove " + it.name + "?")
                    .setPositiveButton("Remove", (d, w) -> new Thread(() -> {
                        // 2026-12-18: any member may hard-delete; every delete
                        // logs item_deleted so the Phase 3 function notifies all.
                        ItemsStore.hardDelete(hid, it.id);
                        ItemsStore.logEvent(hid, "item_deleted", it.id, it.name);
                    }).start())
                    .setNegativeButton("Cancel", null)
                    .show();
            return true;
        });

        listContainer.addView(row);
    }

    private String metaLine(Item it) {
        String who = it.addedByName == null ? "someone" : it.addedByName;
        String when = it.addedAt == null ? "" : " · " + ago(it.addedAt.toDate().getTime());
        String nfc = "nfc".equals(it.source) ? " (NFC)" : "";
        if (it.isPending()) return "added by " + who + nfc + when;
        String by = it.orderedBy == null ? "" : " by " + it.orderedBy;
        return (it.isReminder() ? "done" : "ordered") + when + nfc;
    }

    private String ago(long ms) {
        long s = Math.max(0, (System.currentTimeMillis() - ms) / 1000);
        if (s < 3600) return Math.max(1, s / 60) + "m ago";
        if (s < 86400) return (s / 3600) + "h ago";
        return (s / 86400) + "d ago";
    }

    // ---------------- add sheet ----------------

    private void openAddSheet() {
        boolean reminderTab = activeTab == 1;
        View sheet = LayoutInflater.from(this).inflate(R.layout.sheet_add_item, null,
                false);
        EditText inputName = sheet.findViewById(R.id.input_name);
        TextView segShop = sheet.findViewById(R.id.seg_shopping);
        TextView segRem = sheet.findViewById(R.id.seg_reminder);
        TextView btnAdd = sheet.findViewById(R.id.btn_add);

        final String[] kind = {reminderTab ? "reminder" : "shopping"};
        segShop.setBackgroundResource(reminderTab ? R.drawable.bg_segment : R.drawable.bg_segment_on);
        segRem.setBackgroundResource(reminderTab ? R.drawable.bg_segment_on : R.drawable.bg_segment);
        segShop.setTextColor(getColor(reminderTab ? R.color.text_section : R.color.accent));
        segRem.setTextColor(getColor(reminderTab ? R.color.accent : R.color.text_section));

        segShop.setOnClickListener(v -> { kind[0] = "shopping"; syncSeg(segShop, segRem, true); });
        segRem.setOnClickListener(v -> { kind[0] = "reminder"; syncSeg(segShop, segRem, false); });

        androidx.appcompat.app.AlertDialog dlg =
                new androidx.appcompat.app.AlertDialog.Builder(this)
                        .setView(sheet).create();

        // 2026-12-18: reminders get a due date/time; reminderTick fires it.
        final long[] dueMs = {0L};
        btnAdd.setOnClickListener(v -> {
            String name = inputName.getText().toString().trim();
            if (name.isEmpty()) { inputName.setError("Name required"); return; }
            final String k = kind[0];
            if ("reminder".equals(k) && dueMs[0] == 0L) {
                pickDue(ms -> {
                    dueMs[0] = ms;
                    dlg.setMessage("Due " + prettyDue(ms));
                });
                return;
            }
            btnAdd.setEnabled(false);
            new Thread(() -> {
                // 2026-12-19: check BEFORE writing so we can say why. The same
                // gate also exists in ItemsStore (NFC/widget paths).
                boolean dup = ItemsStore.isNamePending(hid, k, name);
                if (dup) {
                    runOnUiThread(() -> {
                        btnAdd.setEnabled(true);
                        inputName.setError("Already on list");
                        Toast.makeText(this, "Already on list", Toast.LENGTH_SHORT).show();
                    });
                    return;
                }
                String id = ItemsStore.addWithDue(hid, k, name, "",
                        dueMs[0] == 0L ? null : new com.google.firebase.Timestamp(new java.util.Date(dueMs[0])));
                runOnUiThread(() -> {
                    // 2026-12-19: always collapse the sheet. Previously only
                    // the success toast fired and the dialog stayed on screen
                    // with the typed text — "new item add box not disappearing".
                    btnAdd.setEnabled(true);
                    dlg.dismiss();
                    // addWithDue returns null for BOTH a duplicate and a failed
                    // write (no network). Saying "Already on list" for a network
                    // failure is a lie — re-check which one it was.
                    if (id == null) {
                        new Thread(() -> {
                            boolean wasDup = ItemsStore.isNamePending(hid, k, name);
                            runOnUiThread(() -> Toast.makeText(this,
                                    wasDup ? "Already on list"
                                        : "Couldn't save — check your connection",
                                    Toast.LENGTH_SHORT).show());
                        }).start();
                    }
                });
            }).start();
        });

        dlg.show();
    }

    // ---------------- reminder due picker ----------------

    private interface DueCb { void onPicked(long millis); }

    private void pickDue(DueCb cb) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        new android.app.DatePickerDialog(this, (view, y, m, d) -> {
            java.util.Calendar picked = java.util.Calendar.getInstance();
            picked.set(y, m, d);
            new android.app.TimePickerDialog(this, (tv, hh, mm) -> {
                picked.set(java.util.Calendar.HOUR_OF_DAY, hh);
                picked.set(java.util.Calendar.MINUTE, mm);
                picked.set(java.util.Calendar.SECOND, 0);
                cb.onPicked(picked.getTimeInMillis());
            }, c.get(java.util.Calendar.HOUR_OF_DAY), c.get(java.util.Calendar.MINUTE), false).show();
        }, c.get(java.util.Calendar.YEAR), c.get(java.util.Calendar.MONTH),
                c.get(java.util.Calendar.DAY_OF_MONTH)).show();
    }

    /** 19:30  →  "Today 19:30" / "Tomorrow 19:30" / "18 Dec 19:30" */
    private String prettyDue(long ms) {
        java.util.Calendar when = java.util.Calendar.getInstance();
        when.setTimeInMillis(ms);
        java.util.Calendar today = java.util.Calendar.getInstance();
        boolean sameDay = when.get(java.util.Calendar.YEAR) == today.get(java.util.Calendar.YEAR)
                && when.get(java.util.Calendar.DAY_OF_YEAR) == today.get(java.util.Calendar.DAY_OF_YEAR);
        today.add(java.util.Calendar.DAY_OF_YEAR, 1);
        boolean tomorrow = when.get(java.util.Calendar.YEAR) == today.get(java.util.Calendar.YEAR)
                && when.get(java.util.Calendar.DAY_OF_YEAR) == today.get(java.util.Calendar.DAY_OF_YEAR);
        String hm = new java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(when.getTime());
        if (sameDay) return "Today " + hm;
        if (tomorrow) return "Tomorrow " + hm;
        return new java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.US).format(when.getTime());
    }

    private void syncSeg(TextView shop, TextView rem, boolean shopping) {
        shop.setBackgroundResource(shopping ? R.drawable.bg_segment_on : R.drawable.bg_segment);
        rem.setBackgroundResource(shopping ? R.drawable.bg_segment : R.drawable.bg_segment_on);
        shop.setTextColor(getColor(shopping ? R.color.accent : R.color.text_section));
        rem.setTextColor(getColor(shopping ? R.color.text_section : R.color.accent));
    }
}
