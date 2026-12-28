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
import com.midhun.shoppinglist.data.PriceCache;
import com.midhun.shoppinglist.data.PriceClient;
import com.midhun.shoppinglist.data.PriceSchedule;
import com.midhun.shoppinglist.data.RecentNames;
import com.midhun.shoppinglist.data.TagsStore;
import com.midhun.shoppinglist.data.Repo;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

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
    private TextView screenTitle, navAction, fab;
    // 2026-12-20 (v1.6): real EditText now — was a dead TextView.
    private EditText search;
    /** Current search query (blank = no filter). */
    private String searchQuery = "";

    private ListenerRegistration listener;

    // 2026-12-24: live price cache for the current screen render.
    //   name (lowercased) -> platform -> Quote   (in-memory, per process)
    // Lookups are best-effort and ASYNC: a row renders immediately, and the
    // chips appear in place if/when the API answers.
    // 2026-12-28 (Midhun): "Don't blank the chips after the TTL, just retain
    // it until next refresh." PRICE_TTL_MS is no longer consulted by the paint
    // path (see priceFresh) — quotes stay until the twice-a-day sweep
    // replaces them. Kept only so the constant still exists for PriceCache.
    private static final long PRICE_TTL_MS =
            com.midhun.shoppinglist.data.PriceCache.TTL_MS;

    /**
     * Is this cached quote set still usable for painting?
     *
     * 2026-12-28 (Midhun): "Don't blank the chips after the TTL, just retain
     * it until next refresh." This used to return false once the 2h (or 10-min
     * partial) TTL elapsed, which is what made the chips disappear between
     * refreshes. It now only checks that we HAVE quotes — age is decided by
     * the twice-a-day sweep (maybeSweepPrices / ItemsStore.staleForPricing),
     * not here. Nothing in the paint path expires any more.
     */
    private boolean priceFresh(java.util.Map<String, PriceClient.Quote> quotes, Long at) {
        return quotes != null && !quotes.isEmpty();
    }
    private final java.util.Map<String, java.util.Map<String, PriceClient.Quote>> priceCache =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Long> priceFetchedAt =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<String> priceInFlight =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
    /** Public only so the staging build can hide chips on the release app. */
    /**
     * 2026-12-28: debounce for the twice-a-day price sweep — the last
     * "day#window" we made a claim DECISION for. Opening the app 20 times in
     * one window must not mean 20 claim attempts.
     */
    private String lastSweepDecision = null;

    /**
     * 2026-12-28 (Midhun): "when we add a new item the price can be fetched
     * immediately." Items added in this process get a one-shot immediate
     * lookup, outside the twice-daily sweep (see addItemThenPrice).
     * Guarded by the per-name in-flight set so two quick adds can't double-bill.
     */
    private final boolean pricingEnabled =
            BuildConfig.QCA_API_KEY != null && !BuildConfig.QCA_API_KEY.trim().isEmpty();

    /**
     * Remote kill switch (2026-12-24, Midhun's ask): config/app.pricingEnabled
     * in Firestore. Read ONCE per app session, lazily, on the first price
     * render; flipped to false from the console it hides the chips on EVERY
     * phone (his and his wife's) with no rebuild and no release.
     *
     * Tri-state: 0 = not read yet, 1 = on, -1 = off.
     */
    private final java.util.concurrent.atomic.AtomicInteger pricingRemote =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private volatile boolean pricingRemoteChecked = false;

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

        // 2026-12-20 (v1.6): live search filter. Types → re-render the list
        // from the last snapshot (no Firestore round-trip).
        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) { }
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) { }
            @Override public void afterTextChanged(android.text.Editable e) {
                searchQuery = e == null ? "" : e.toString().trim();
                rerenderItems();
            }
        });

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

        // 2026-12-21 (v1.7): first launch of a new build → show what changed.
        maybeShowWhatsNew();
    }

    /**
     * 2026-12-21 (v1.7): the update dialog only fires while a NEWER version is
     * published. Once installed, the notes would never be seen — so show them
     * once on the first open of the running version (prefs-tracked).
     */
    private void maybeShowWhatsNew() {
        final int current = BuildConfig.VERSION_CODE;
        if (!com.midhun.shoppinglist.data.WhatsNew.shouldShow(this, current)) return;
        com.midhun.shoppinglist.data.WhatsNew.markShown(this, current);
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(getString(R.string.whats_new_title, BuildConfig.VERSION_NAME))
                .setMessage(getString(R.string.whats_new_notes))
                .setPositiveButton("Got it", null)
                .show();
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
    private String lastUpdateCheckDay = null;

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
        // 2026-12-20: the launch check only runs in onCreate(), so an app that
        // sits in the background for days never sees a new release. Re-check
        // on resume, once per day (same guard shape as the cleanup above).
        if (!today.equals(lastUpdateCheckDay)) {
            lastUpdateCheckDay = today;
            maybeOfferUpdate();
        }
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

        // 2026-12-20 (v1.6): the search filter only applies to Shopping —
        // clear it when leaving so returning doesn't show a stale filter.
        if (idx != 0 && !searchQuery.isEmpty()) {
            searchQuery = "";
            search.setText("");
        }
        if (idx != 0) search.clearFocus();

        if (idx == 0) {
            screenTitle.setText("Our List");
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
            // 2026-12-24 (v1.9.1): price-lookup credits — ADMIN ONLY. Shown
            // only in this admin branch (and its WithCode re-render below),
            // never in showMemberView, so Malavika's phone never offers it.
            addAdminCard("Price credits", "…");
            new Thread(() -> {
                int left = com.midhun.shoppinglist.data.PriceClient.creditsRemaining();
                int used = com.midhun.shoppinglist.data.PriceClient.creditsUsed();
                runOnUiThread(() -> renderCreditsCard(left, used));
            }).start();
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
        // Price-lookup credits (admin only). Rendered with the rest of the
        // admin cards; the value is fetched off the UI thread below.
        addAdminCard("Price credits", "…");
        new Thread(() -> {
            int left = com.midhun.shoppinglist.data.PriceClient.creditsRemaining();
            int used = com.midhun.shoppinglist.data.PriceClient.creditsUsed();
            runOnUiThread(() -> renderCreditsCard(left, used));
        }).start();
        addAdminCard("Members", "…");
        new Thread(() -> {
            java.util.List<HouseholdStore.Member> ms = store.members(hid);
            runOnUiThread(() -> {
                if (activeTab != 3) return;
                renderMembersCard(ms);
            });
        }).start();
    }

    /**
     * Fill the "Price credits" admin card once the API answers (2026-12-24).
     *
     * -1 means the /v1/credits call failed — say so instead of showing 0
     * (a wrong 0 would look like an empty balance).
     * The card is tappable: opens the QuickCommerceAPI dashboard so he can
     * top up without hunting for the URL.
     */
    private void renderCreditsCard(int remaining, int used) {
        for (int i = 0; i < listContainer.getChildCount(); i++) {
            View row = listContainer.getChildAt(i);
            TextView name = row.findViewById(R.id.item_name);
            TextView meta = row.findViewById(R.id.item_meta);
            if (name != null && "Price credits".equals(name.getText().toString())) {
                if (remaining < 0) {
                    meta.setText("Could not reach the pricing service");
                } else {
                    StringBuilder sb = new StringBuilder();
                    sb.append(remaining).append(" left");
                    if (used >= 0) sb.append(" · ").append(used).append(" used");
                    meta.setText(sb.toString());
                }
                row.setOnClickListener(v -> {
                    try {
                        startActivity(new android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse("https://quickcommerceapi.com/dashboard")));
                    } catch (Exception ignored) { }
                });
                return;
            }
        }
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
     *
     * 2026-12-20 (v1.4): a third section sits between Pending and Ordered —
     * one collapsible group per recipe. Recipe rows are identified by
     * recipeId; the standalone Pending list excludes them so a dish never
     * mixes into the plain list.
     */
    private void renderList(String kind, List<Item> pending, List<Item> done) {
        listContainer.removeAllViews();
        lastKind = kind;
        lastPending = pending;
        lastDone = done;
        boolean reminder = "reminder".equals(kind);

        // 2026-12-20 (v1.6): search filter. Match on the item name (case-
        // insensitive substring) — a recipe group stays if ANY of its
        // ingredients match, and the recipe name itself also matches.
        final String q = searchQuery == null ? "" : searchQuery.trim().toLowerCase();
        if (!q.isEmpty()) {
            List<Item> fp = new ArrayList<>();
            List<Item> fd = new ArrayList<>();
            for (Item it : pending) if (matches(it, q)) fp.add(it);
            for (Item it : done) if (matches(it, q)) fd.add(it);
            pending = fp;
            done = fd;
        }

        // Split recipe rows out of the plain pending list.
        List<Item> plainPending = new ArrayList<>();
        java.util.LinkedHashMap<String, List<Item>> recipeGroups =
                new java.util.LinkedHashMap<>();
        java.util.HashMap<String, String> recipeNames = new java.util.HashMap<>();
        for (Item it : pending) {
            if (it.recipeId != null && !it.recipeId.isEmpty()) {
                List<Item> g = recipeGroups.get(it.recipeId);
                if (g == null) {
                    g = new ArrayList<>();
                    recipeGroups.put(it.recipeId, g);
                    recipeNames.put(it.recipeId,
                            it.recipeName == null || it.recipeName.isEmpty()
                                    ? "Recipe" : it.recipeName);
                }
                g.add(it);
            } else {
                plainPending.add(it);
            }
        }

        addSection("Pending · " + plainPending.size());
        if (plainPending.isEmpty()) {
            // 2026-12-20 (v1.6): with an active search, only say "no matches"
            // when nothing matched anywhere — a recipe group may still be
            // showing below. Without a search, the original hint text stays.
            if (q.isEmpty()) addEmpty(reminder ? "No reminders yet." : "Nothing to buy.");
            else if (recipeGroups.isEmpty() && done.isEmpty())
                addEmpty("No matches for \"" + searchQuery + "\".");
        }
        for (Item it : plainPending) addRow(it, false);

        // 2026-12-20 (v1.4): recipe groups — between Pending and Ordered.
        for (String rid : recipeGroups.keySet()) {
            List<Item> g = recipeGroups.get(rid);
            String rname = recipeNames.get(rid);
            boolean expanded = isRecipeExpanded(rid) || !q.isEmpty();
            addRecipeHeader(rname, g.size(), expanded, rid, g);
            if (expanded) {
                for (Item it : g) addRow(it, false);
            }
        }

        if (!done.isEmpty()) {
            boolean expanded = isHistoryExpanded(kind) || !q.isEmpty();
            addHistoryHeader((reminder ? "Done · " : "Ordered · ") + done.size(),
                    expanded, kind, pending, done);
            if (expanded) {
                for (Item it : done) addRow(it, true);
            }
        }
        // 2026-12-28 (Midhun): the rows are on screen — now, and only now, ask
        // whether a twice-a-day price refresh is due (never blocks the render).
        onListRendered();
    }

    /** Does this item match the (already-lowercased) search query? */
    private boolean matches(Item it, String q) {
        if (it.name != null && it.name.toLowerCase().contains(q)) return true;
        if (it.recipeName != null && it.recipeName.toLowerCase().contains(q)) return true;
        if (it.note != null && it.note.toLowerCase().contains(q)) return true;
        return false;
    }

    private android.content.SharedPreferences prefs() {
        return getApplicationContext().getSharedPreferences("shopping_prefs",
                MODE_PRIVATE);
    }

    private boolean isHistoryExpanded(String kind) {
        return prefs().getBoolean("history_open_" + kind, false);
    }

    /** 2026-12-20 (v1.4): per-recipe collapse state (default collapsed). */
    private boolean isRecipeExpanded(String recipeId) {
        return prefs().getBoolean("recipe_open_" + recipeId, false);
    }

    /** A recipe group header — same visual language as the Ordered header. */
    private void addRecipeHeader(String recipeName, int count, boolean expanded,
                                 String recipeId, List<Item> group) {
        // 2026-12-20 (v1.5): progress indicator — how many of the recipe's
        // ingredients have been ordered ("5/18"). `group` is the PENDING rows
        // only, so ordered = total - pending. Total is recovered from the
        // whole recipe already loaded in lastPending+lastDone.
        int pendingInGroup = group.size();
        int total = countRecipeRows(recipeId);
        int ordered = Math.max(0, total - pendingInGroup);
        String progress = total > 0 ? "  ·  " + ordered + "/" + total : "";

        TextView tv = new TextView(this);
        tv.setText((expanded ? "▾ " : "▸ ") + recipeName + " · " + pendingInGroup
                + progress + (expanded ? "" : "  ·  tap to open"));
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
            prefs().edit().putBoolean("recipe_open_" + recipeId, !expanded).apply();
            rerenderItems();
        });
        // 2026-12-20 (v1.5): long-press the header → recipe actions.
        tv.setOnLongClickListener(v -> {
            showRecipeActions(recipeName, recipeId, group);
            return true;
        });
        listContainer.addView(tv);
    }

    /** Total rows (pending + ordered) belonging to one recipe. */
    private int countRecipeRows(String recipeId) {
        int n = 0;
        if (lastPending != null) {
            for (Item it : lastPending) {
                if (recipeId.equals(it.recipeId)) n++;
            }
        }
        if (lastDone != null) {
            for (Item it : lastDone) {
                if (recipeId.equals(it.recipeId)) n++;
            }
        }
        return n;
    }

    /** All rows for a recipe, pending first then ordered — for the dialog. */
    private List<Item> recipeRows(String recipeId) {
        List<Item> out = new ArrayList<>();
        if (lastPending != null) {
            for (Item it : lastPending) {
                if (recipeId.equals(it.recipeId)) out.add(it);
            }
        }
        if (lastDone != null) {
            for (Item it : lastDone) {
                if (recipeId.equals(it.recipeId)) out.add(it);
            }
        }
        return out;
    }

    /**
     * 2026-12-20 (v1.5) — recipe view: long-press the recipe header to see
     * the full ingredient list (name + qty + bought state), the numbered
     * cooking steps (option 2), and to delete the whole recipe.
     */
    private void showRecipeActions(String recipeName, String recipeId,
                                   List<Item> pendingGroup) {
        final List<Item> rows = recipeRows(recipeId);
        new Thread(() -> {
            Map<String, Object> method = ItemsStore.recipeMethod(hid, recipeId);
            runOnUiThread(() -> showRecipeDialog(recipeName, recipeId, rows, method));
        }).start();
    }

    /** Build + show the recipe dialog once the method doc has loaded. */
    private void showRecipeDialog(String recipeName, String recipeId, List<Item> rows,
                                  Map<String, Object> method) {
        StringBuilder sb = new StringBuilder();
        int ordered = 0;
        for (Item it : rows) {
            if (it.isDone()) ordered++;
            sb.append(it.isDone() ? "✓ " : "• ");
            sb.append(it.name);
            if (it.note != null && !it.note.trim().isEmpty()) {
                sb.append("  —  ").append(it.note.trim());
            }
            sb.append('\n');
        }
        sb.append("\n").append(rows.size() - ordered).append(" of ").append(rows.size())
                .append(" still to buy.");

        // 2026-12-20 (v1.5): numbered cooking steps from recipes/{recipeId}.
        if (method != null) {
            Object stepsObj = method.get("steps");
            if (stepsObj instanceof java.util.List) {
                java.util.List<?> steps = (java.util.List<?>) stepsObj;
                if (!steps.isEmpty()) {
                    sb.append("\n\nMETHOD\n");
                    for (int i = 0; i < steps.size(); i++) {
                        sb.append(i + 1).append(". ").append(String.valueOf(steps.get(i)))
                                .append('\n');
                    }
                }
            }
            Object serves = method.get("serves");
            if (serves != null && !String.valueOf(serves).trim().isEmpty()) {
                sb.append("\nServes: ").append(String.valueOf(serves).trim());
            }
        }

        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(recipeName)
                .setMessage(sb.toString().trim())
                .setPositiveButton("Close", null)
                .setNeutralButton("Delete recipe", (d, w) -> confirmDeleteRecipe(recipeName, recipeId, rows))
                .show();
    }

    /** Confirm + delete every ingredient row of a recipe (cancelled plans). */
    private void confirmDeleteRecipe(String recipeName, String recipeId, List<Item> rows) {
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Delete " + recipeName + "?")
                .setMessage("Remove all " + rows.size()
                        + " ingredient(s) of this recipe from the list?")
                .setPositiveButton("Delete", (d, w) -> new Thread(() -> {
                    int n = ItemsStore.deleteRecipe(hid, recipeId);
                    runOnUiThread(() -> Toast.makeText(this,
                            n > 0 ? "Deleted " + recipeName + " (" + n + " ingredients)"
                                  : "Couldn't delete the recipe",
                            Toast.LENGTH_SHORT).show());
                }).start())
                .setNegativeButton("Cancel", null)
                .show();
    }

    /**
     * Re-render the current tab from the last snapshot we received.
     * 2026-12-20 (v1.4): needed because toggling a recipe group must
     * re-render the *whole* list, not just the group.
     */
    private List<Item> lastPending;
    private List<Item> lastDone;
    private String lastKind;

    private void rerenderItems() {
        if (lastKind != null) renderList(lastKind, lastPending, lastDone);
    }

    /**
     * 2026-12-28: called at the END of a list render — after the rows are on
     * screen (so the list never waits on the API), it asks whether a twice-a-day
     * price refresh is due. Debounced + atomically claimed, so the answer is
     * "yes" at most twice per calendar day across BOTH phones.
     */
    private void onListRendered() {
        maybeSweepPrices();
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

        // 2026-12-24: price chips. Non-blocking — the row renders at full
        // speed and the chips fill in when the API answers. Only pending
        // shopping rows (not reminders, not already-ordered rows) get prices,
        // because a price on something already bought is noise.
        bindPrices(row, it, done);

        if (it.isReminder() && it.dueAt != null && !done) {
            pill.setVisibility(View.VISIBLE);
            pill.setText("DUE");
        }
        // 2026-12-20 (v1.4): recipe-name pill on ingredient rows — kept when
        // the row moves to Ordered (done rows go through this same render).
        if (it.recipeName != null && !it.recipeName.isEmpty()
                && !(it.isReminder() && it.dueAt != null && !done)) {
            pill.setVisibility(View.VISIBLE);
            pill.setText(it.recipeName.toUpperCase(java.util.Locale.US));
        }

        // tap checkbox (or row) -> complete
        View.OnClickListener complete = v -> {
            if (done) return;
            new Thread(() -> {
                boolean ok = ItemsStore.complete(hid, it.id, it.kind);
                // 2026-12-20 (v1.4): one-way cascade. Ordering a recipe
                // ingredient also orders the matching standalone pending item
                // (same name). Ordering the standalone item never touches a
                // recipe row — see PLAN.md §14.8 #7.
                if (ok && it.recipeId != null && !it.recipeId.isEmpty()) {
                    ItemsStore.completePendingTwin(hid, it.name, it.id);
                }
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
        String nfc = "nfc".equals(it.source) ? " (NFC)" : "";
        // 2026-12-20 (v1.4): recipe quantities ride in `note`. Show them
        // first — "250 g · added by Midhun · 2m ago" — so the qty from the
        // Gemini parse is actually visible on the row.
        String qty = (it.note != null && !it.note.trim().isEmpty())
                ? it.note.trim() + " · " : "";
        if (it.isPending()) {
            String when = it.addedAt == null ? "" : " · " + ago(it.addedAt.toDate().getTime());
            return qty + "added by " + who + nfc + when;
        }
        // 2026-12-21 (v1.7): a done row must show when it was ORDERED/DONE,
        // not when it was added. It used to reuse addedAt, so a just-ticked
        // item read "ordered · 3h ago" (its creation time) — misleading.
        // Fall back to addedAt only when orderedAt is missing (old rows).
        com.google.firebase.Timestamp doneAt = it.orderedAt != null ? it.orderedAt : it.addedAt;
        String when = doneAt == null ? "" : " · " + ago(doneAt.toDate().getTime());
        return qty + (it.isReminder() ? "done" : "ordered") + when + nfc;
    }

    private String ago(long ms) {
        long s = Math.max(0, (System.currentTimeMillis() - ms) / 1000);
        if (s < 3600) return Math.max(1, s / 60) + "m ago";
        if (s < 86400) return (s / 3600) + "h ago";
        return (s / 86400) + "d ago";
    }

    // ---------------- price chips (2026-12-24) ----------------

    /**
     * Is this row a recipe ingredient? (2026-12-24, Midhun: "for recipe added
     * items do not do any price fetch … if any item needs a price fetch that
     * item needs to be added manually".)
     *
     * Two markers, either is enough: source=="recipe" (set by the recipe
     * writer) or a non-empty recipeId (the grouping key). Recipe ingredient
     * rows are the only ones with those.
     */
    private boolean isRecipeItem(Item it) {
        if (it == null) return false;
        if ("recipe".equals(it.source)) return true;
        return it.recipeId != null && !it.recipeId.isEmpty();
    }

    /**
     * Fill (or schedule the fill of) the three per-platform price chips for
     * one row. Never blocks: cached quotes paint instantly, a cache miss
     * triggers a background lookup and repaints the same row when it lands.
     *
     * Skipped entirely when the build has no QCA key (prod / wife's phone).
     */
    private void bindPrices(View row, Item it, boolean done) {
        if (!pricingEnabled) return;
        if (done || it.isReminder()) return;               // noise on done rows
        if (it.name == null || it.name.trim().isEmpty()) return;
        // 2026-12-24 (Midhun): recipe ingredients get NO price fetch. A recipe
        // adds N ingredient rows at once and each costs 3 credits — a big
        // ingredient list would burn the credit balance fast. If he wants a
        // price for one of them, he adds that item manually (source=manual).
        if (isRecipeItem(it)) return;

        android.view.ViewGroup box = row.findViewById(R.id.item_prices);
        if (box == null) return;

        // 2026-12-28 (Midhun): "twice a day, one after 8am and once after 4pm
        // — two refreshes per day no matter who opens the app." The row no
        // longer decides on its own whether to call the API; a sweep does.
        // bindPrices only PAINTS whatever is already cached (shared snapshot →
        // memory → disk) and lets the sweep repaint when it fetches.
        row.post(() -> schedulePriceFetch(row, it, done));

        // 2026-12-24 (v1.9.1): SHARED household prices first. The snapshot on
        // the item doc was written by whichever phone fetched it last, so the
        // other phone gets prices for FREE (no API call). Since 2026-12-28 the
        // snapshot is NOT clamped to a 2h TTL any more: the twice-a-day sweep
        // owns freshness, and a morning price must stay on screen all evening
        // (it can be up to ~16h old during the overnight dead zone and still
        // be the right thing to show — see PriceSchedule).
        java.util.Map<String, PriceClient.Quote> shared =
                com.midhun.shoppinglist.data.ItemsStore.pricesFrom(it);
        if (shared != null && !shared.isEmpty()) {
            String key = it.name.trim().toLowerCase(java.util.Locale.US);
            priceCache.put(key, shared);
            priceFetchedAt.put(key, System.currentTimeMillis());
            paintChips(box, row, shared);
            return;
        }

        // Cached quotes can paint immediately — no network, no wait.
        String key = it.name.trim().toLowerCase(java.util.Locale.US);
        java.util.Map<String, PriceClient.Quote> cached = priceCache.get(key);
        Long at = priceFetchedAt.get(key);
        boolean fresh = priceFresh(cached, at);
        if (!fresh) {
            java.util.Map<String, PriceClient.Quote> fromDisk =
                    com.midhun.shoppinglist.data.PriceCache.get(this, it.name);
            if (fromDisk != null) {
                priceCache.put(key, fromDisk);
                priceFetchedAt.put(key, System.currentTimeMillis());
                cached = fromDisk;
                fresh = true;
            }
        }
        if (fresh && cached != null && !cached.isEmpty()) {
            paintChips(box, row, cached);
        }
    }

    /**
     * The deferred half of bindPrices, 2026-12-28 (Midhun):
     *
     * "modify the price api calls to happen only twice a day. One after 8am
     *  and once after 4pm only. So two refreshes per day no matter who opens
     *  the app."
     *
     * So this method NO LONGER calls the API. It only paints what is already
     * cached (shared snapshot on the item doc → in-memory → disk). All fetching
     * moved to the sweep in {@link #sweepPrices()} which runs at most twice per
     * calendar day and is gated by a SHARED counter so his and her phone
     * together get two refreshes, not two each.
     */
    private void schedulePriceFetch(View row, Item it, boolean done) {
        if (done || it.isReminder()) return;
        if (isRecipeItem(it)) return;                      // see bindPrices
        android.view.ViewGroup box = row.findViewById(R.id.item_prices);
        if (box == null) return;

        // Remote kill switch (see pricingRemote). Read once per session on a
        // worker thread; until it lands the default is ON.
        if (!pricingRemoteChecked) {
            pricingRemoteChecked = true;
            new Thread(() -> {
                boolean on = com.midhun.shoppinglist.data.UpdateChecker.pricingEnabled();
                pricingRemote.set(on ? 1 : -1);
                if (!on) {
                    runOnUiThread(() -> showTab(activeTab));
                }
            }).start();
        }
        if (pricingRemote.get() == -1) return;             // remotely disabled

        // 2026-12-24 (v1.9.1): the SHARED snapshot on the item doc wins. If the
        // other phone already fetched it, we must NOT call the API — that is
        // the whole point of the shared cache.
        java.util.Map<String, PriceClient.Quote> sharedNow =
                com.midhun.shoppinglist.data.ItemsStore.pricesFrom(it);
        if (sharedNow != null && !sharedNow.isEmpty()) {
            String skey = it.name.trim().toLowerCase(java.util.Locale.US);
            priceCache.put(skey, sharedNow);
            priceFetchedAt.put(skey, System.currentTimeMillis());
            paintChips(box, row, sharedNow);
            return;
        }

        String key = it.name.trim().toLowerCase(java.util.Locale.US);
        java.util.Map<String, PriceClient.Quote> quotes = priceCache.get(key);
        Long at = priceFetchedAt.get(key);
        boolean fresh = priceFresh(quotes, at);

        if (!fresh) {
            java.util.Map<String, PriceClient.Quote> fromDisk =
                    com.midhun.shoppinglist.data.PriceCache.get(this, it.name);
            if (fromDisk != null) {
                priceCache.put(key, fromDisk);
                priceFetchedAt.put(key, System.currentTimeMillis());
                quotes = fromDisk;
            }
        }

        if (quotes != null && !quotes.isEmpty()) {
            paintChips(box, row, quotes);
        }
        // NOTE: no network here any more. The twice-a-day sweep owns fetching.
    }

    /**
     * 2026-12-28 (Midhun): "when we add a new item the price can be fetched
     * immediately."
     *
     * The twice-a-day rule (see maybeSweepPrices) governs the EXISTING list:
     * two sweeps a day, shared by both phones. A row the user just created is
     * a different animal — waiting until 4pm to show a price for something
     * they are looking at right now reads as broken. So a new item gets ONE
     * immediate lookup, then drops into the normal schedule (the row gains a
     * pricesAt inside the current window, so the next sweep treats it as done).
     *
     * COST CONTROL (his credit concern): this path is per-ADD, so it is
     * bounded by how many items a person actually adds, not by app opens or
     * list size. It is NOT granted on every render — only from this call site,
     * which runs once per successful add. The in-flight set stops a
     * double-tap from billing twice for the same name.
     *
     * Recipe rows never come through here (addRecipe uses ItemsStore.addRecipe,
     * which doesn't call this), matching the rule that recipe ingredients get
     * no price fetch at all.
     */
    private void priceNewItem(String itemId, String name) {
        if (itemId == null || name == null || name.trim().isEmpty()) return;
        final String key = name.trim().toLowerCase(java.util.Locale.US);
        if (!priceInFlight.add(key)) return;              // already looking it up
        new Thread(() -> {
            try {
                java.util.Map<String, PriceClient.Quote> got = PriceClient.lookup(name);
                priceInFlight.remove(key);
                if (got == null || got.isEmpty()) return; // outage — next sweep retries
                priceCache.put(key, got);
                priceFetchedAt.put(key, System.currentTimeMillis());
                PriceCache.put(this, name, got);
                try {
                    ItemsStore.putPrices(hid, itemId, got);
                } catch (Exception ignored) { }
                runOnUiThread(this::rerenderItems);
            } catch (Exception e) {
                priceInFlight.remove(key);
                android.util.Log.w("Prices", "priceNewItem failed", e);
            }
        }).start();
    }

    /**
     * 2026-12-28 (Midhun): the twice-a-day price REFRESH.
     *
     * "price api calls to happen only twice a day. One after 8am and once after
     *  4pm only … no matter who opens the app."
     *
     * Called once per list render (after the list has painted) and debounced to
     * one gate decision per window, so opening the app 20 times does NOT mean 20
     * decisions. A sweep happens only if:
     *
     *   1. it is past 07:59 local (PriceSchedule.slotAt().window >= 0),
     *   2. this window has NOT been claimed yet — the claim is a CREATE of
     *      households/{hid}/priceSchedule/window/{day}T{window}, so exactly one
     *      phone in the household wins it (Repo.claimWindowTx),
     *   3. there is at least one pending item whose snapshot was NOT taken in
     *      this window (ItemsStore.staleForPricing) — nothing is claimed just to
     *      re-price rows that are already current.
     *
     * The second phone to open sees the claim, does nothing, and renders the
     * prices the first phone published on the item docs — "if one phone fetches
     * the data then the same data can be displayed on the second phone".
     *
     * He chose (2026-12-28) the rescuing variant: a missed window is rescued on
     * the next open, still capped at 2 windows per calendar day.
     */
    private void maybeSweepPrices() {
        if (!pricingEnabled) return;
        if (hid == null) return;
        final long now = System.currentTimeMillis();
        final com.midhun.shoppinglist.data.PriceSchedule.Slot slot =
                com.midhun.shoppinglist.data.PriceSchedule.slotAt(now);
        // Debounce: one gate decision per window per process.
        String stamp = slot.day + "#" + slot.window;
        if (stamp.equals(lastSweepDecision)) return;
        lastSweepDecision = stamp;
        if (slot.window < 0) return;                       // before 8am — no window
        if (pricingRemote.get() == -1) return;             // remotely disabled

        final String wid = PriceSchedule.windowId(slot.day, slot.window);
        new Thread(() -> {
            try {
                // 1. Has THIS window been claimed already? Then the other phone
                //    (or this app earlier in the same window) already swept and
                //    published the prices — we only read them. That is exactly
                //    "if one phone fetches the data the same data is displayed
                //    on the second phone". Still paint cached prices if we have
                //    them; the snapshot listener does the rest.
                if (ItemsStore.windowClaimed(hid, wid)) return;

                // 2. Is anything actually stale? Cheap check before claiming —
                //    a window where every row is already current costs no
                //    claim, so the budget can be spent on a real refresh.
                java.util.List<Item> stale =
                        ItemsStore.staleForPricing(hid, slot.opensAtMs, slot.closesAtMs);
                if (stale.isEmpty()) return;

                // 3. Claim the window. This is a CREATE of a doc whose ID is
                //    the window: exactly one phone in the household can win it.
                if (!ItemsStore.claimWindow(hid, wid)) return;   // lost the race → do nothing
                PriceSchedule.markSwept(this, slot.day, slot.window);

                for (Item it : stale) {
                    if (it.name == null || it.name.trim().isEmpty()) continue;
                    java.util.Map<String, PriceClient.Quote> got =
                            PriceClient.lookup(it.name);
                    if (got.isEmpty()) continue;           // platform outage: retry next window
                    String key = it.name.trim().toLowerCase(java.util.Locale.US);
                    priceCache.put(key, got);
                    priceFetchedAt.put(key, System.currentTimeMillis());
                    PriceCache.put(this, it.name, got);
                    try {
                        ItemsStore.putPrices(hid, it.id, got);
                    } catch (Exception ignored) { }
                }
                runOnUiThread(this::rerenderItems);
            } catch (Exception e) {
                android.util.Log.w("Prices", "sweep failed", e);
            }
        }).start();
    }

    /** Write the fetched quotes into the three logo+price columns. */
    private void paintChips(android.view.ViewGroup box, View row,
                           java.util.Map<String, PriceClient.Quote> quotes) {
        boolean any = false;
        any |= paintChip(row, R.id.price_col_bb, R.id.price_bigbasket,
                quotes.get("BigBasket"));
        any |= paintChip(row, R.id.price_col_bl, R.id.price_blinkit,
                quotes.get("BlinkIt"));
        any |= paintChip(row, R.id.price_col_zp, R.id.price_zepto,
                quotes.get("Zepto"));
        box.setVisibility(any ? View.VISIBLE : View.GONE);
    }

    /**
     * One column: the logo is static (in the layout), this sets the price and
     * hides the WHOLE column when that platform had no quote — otherwise an
     * orphan logo with no price would sit there.
     *
     * 2026-12-24 (phase 2, Midhun): the column is ALSO the tap target — tap
     * the BlinkIt price and the product opens in BlinkIt. See openProduct().
     */
    private boolean paintChip(View row, int colId, int priceId, PriceClient.Quote q) {
        View col = row.findViewById(colId);
        TextView tv = row.findViewById(priceId);
        if (col == null || tv == null) return false;
        if (q == null || q.price == null || q.price.isEmpty()) {
            col.setVisibility(View.GONE);
            return false;
        }
        tv.setText("₹" + q.price);
        col.setVisibility(View.VISIBLE);
        // Phase 2: tap the column to open the product in that platform's app.
        final String link = q.deeplink == null ? "" : q.deeplink.trim();
        final String platform = q.platform;
        col.setOnClickListener(v -> openProduct(platform, link, q.product));
        col.setClickable(link != null && !link.isEmpty());
        col.setFocusable(link != null && !link.isEmpty());
        return true;
    }

    /**
     * Open a priced product in its own app (2026-12-24, phase 2).
     *
     * Order of preference:
     *   1. an installed app that handles this https link (Android App Links —
     *      blinkit.com / bigbasket.com / zepto.com all declare their host, so
     *      an implicit VIEW intent lands in the app when it is installed and
     *      silently falls through to the browser when it is not);
     *   2. the browser, explicitly, if no app claims it;
     *   3. a Toast if there is no link at all (platform was out of stock, or
     *      the API gave no deeplink) — never a silent dead tap.
     */
    private void openProduct(String platform, String url, String product) {
        if (url == null || url.trim().isEmpty()) {
            Toast.makeText(this, "No " + (platform == null ? "link" : platform)
                    + " link for this item", Toast.LENGTH_SHORT).show();
            return;
        }
        android.content.Intent view = new android.content.Intent(
                android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url.trim()));
        // FLAG_ACTIVITY_NEW_TASK is the normal flag for handing off to another
        // app. Tried REMOVING it (hoping Back would return to our list) and it
        // made no difference: BlinkIt's own app-link activity starts in ITS
        // task anyway (verified with dumpsys — task 3650 vs our 3655), so Back
        // lands on BlinkIt's home. The shopping apps control that, not us.
        view.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(view);
        } catch (android.content.ActivityNotFoundException e) {
            // No browser either — extremely unlikely; say so rather than die.
            Toast.makeText(this, "Couldn't open the link", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "Couldn't open the link", Toast.LENGTH_SHORT).show();
        }
    }

    // ---------------- add sheet ----------------

    private void openAddSheet() {
        boolean reminderTab = activeTab == 1;
        View sheet = LayoutInflater.from(this).inflate(R.layout.sheet_add_item, null,
                false);
        EditText inputName = sheet.findViewById(R.id.input_name);
        TextView segShop = sheet.findViewById(R.id.seg_shopping);
        TextView segRem = sheet.findViewById(R.id.seg_reminder);
        TextView segRecipe = sheet.findViewById(R.id.seg_recipe);
        TextView btnAdd = sheet.findViewById(R.id.btn_add);
        View recentScroll = sheet.findViewById(R.id.recent_scroll);
        LinearLayout recentRow = sheet.findViewById(R.id.recent_row);

        final String[] kind = {reminderTab ? "reminder" : "shopping"};
        // 2026-12-20 (v1.4): 3-way mode — "shopping" | "reminder" | "recipe".
        final String[] mode = {reminderTab ? "reminder" : "shopping"};
        segShop.setBackgroundResource(reminderTab ? R.drawable.bg_segment : R.drawable.bg_segment_on);
        segRem.setBackgroundResource(reminderTab ? R.drawable.bg_segment_on : R.drawable.bg_segment);
        segShop.setTextColor(getColor(reminderTab ? R.color.text_section : R.color.accent));
        segRem.setTextColor(getColor(reminderTab ? R.color.accent : R.color.text_section));
        // Recipes are a Shopping-tab concept (no due date, no reminder form).
        segRecipe.setVisibility(reminderTab ? View.GONE : View.VISIBLE);
        if (reminderTab) segShop.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        segRecipe.setBackgroundResource(R.drawable.bg_segment);
        segRecipe.setTextColor(getColor(R.color.text_section));

        segShop.setOnClickListener(v -> {
            kind[0] = "shopping"; mode[0] = "shopping";
            syncSeg3(segShop, segRem, segRecipe, 0);
            syncRecipeInput(inputName, false);
        });
        segRem.setOnClickListener(v -> {
            kind[0] = "reminder"; mode[0] = "reminder";
            syncSeg3(segShop, segRem, segRecipe, 1);
            syncRecipeInput(inputName, false);
        });
        segRecipe.setOnClickListener(v -> {
            if (reminderTab) return;
            kind[0] = "shopping"; mode[0] = "recipe";
            syncSeg3(segShop, segRem, segRecipe, 2);
            syncRecipeInput(inputName, true);
        });

        // 2026-12-20 (v1.4): quick-add pills — last N names, one tap prefills.
        populateRecentPills(recentScroll, recentRow, inputName);

        androidx.appcompat.app.AlertDialog dlg =
                new androidx.appcompat.app.AlertDialog.Builder(this)
                        .setView(sheet).create();

        // 2026-12-18: reminders get a due date/time; reminderTick fires it.
        final long[] dueMs = {0L};
        btnAdd.setOnClickListener(v -> {
            String name = inputName.getText().toString().trim();
            if (name.isEmpty()) {
                inputName.setError("Name required");
                return;
            }
            final String k = kind[0];
            if ("reminder".equals(k) && dueMs[0] == 0L) {
                pickDue(ms -> {
                    dueMs[0] = ms;
                    dlg.setMessage("Due " + prettyDue(ms));
                });
                return;
            }
            if ("recipe".equals(mode[0])) {
                // 2026-12-20 (v1.4): recipe path — Gemini parses the field
                // (dish name OR pasted recipe text) and writes N ingredient
                // rows + ONE recipe_added notification. See PLAN.md §14.4/14.5.
                dlg.dismiss();
                startRecipeAdd(name);
                return;
            }

            // 2026-12-19 (Midhun): the sheet used to stay up until THREE
            // sequential Firestore round-trips finished (dup query → item
            // write → event write) — 1-2s on a phone network, with a disabled
            // TextView giving no visual feedback. Malavika tapped Add again
            // and again thinking the app had hung.
            // Now: dismiss on the first tap (instant feedback — the list is a
            // snapshot listener so the item appears on its own) and do the
            // write in the background. Failures come back as a toast.
            dlg.dismiss();
            final long due = dueMs[0];
            new Thread(() -> {
                // addWithDue already runs the duplicate gate — it returns
                // DUPLICATE (not null) for an existing item, so no extra query.
                String id = ItemsStore.addWithDue(hid, k, name, "",
                        due == 0L ? null
                                : new com.google.firebase.Timestamp(new java.util.Date(due)));
                if (ItemsStore.DUPLICATE.equals(id)) {
                    runOnUiThread(() -> Toast.makeText(this, "Already on list",
                            Toast.LENGTH_SHORT).show());
                } else if (id == null) {
                    runOnUiThread(() -> Toast.makeText(this,
                            "Couldn't save — check your connection",
                            Toast.LENGTH_SHORT).show());
                } else {
                    RecentNames.remember(MainActivity.this, name);
                    // 2026-12-28 (Midhun): "when we add a new item the price can
                    // be fetched immediately." The twice-a-day sweep stays the
                    // rule for everything already on the list; a brand-new row
                    // gets ONE immediate lookup so the user doesn't stare at an
                    // empty chip column for hours. See priceNewItem().
                    if ("shopping".equals(k) && pricingEnabled) {
                        priceNewItem(id, name);
                    }
                }
            }).start();
        });

        dlg.show();
    }

    /** 3-way segment highlight (2026-12-20, v1.4). */
    private void syncSeg3(TextView shop, TextView rem, TextView recipe, int which) {
        TextView[] all = {shop, rem, recipe};
        for (int i = 0; i < all.length; i++) {
            all[i].setBackgroundResource(i == which ? R.drawable.bg_segment_on : R.drawable.bg_segment);
            all[i].setTextColor(getColor(i == which ? R.color.accent : R.color.text_section));
        }
    }

    /**
     * 2026-12-20 (v1.4): in Recipe mode the input is a large, scrollable
     * multi-line editor (~6 lines, internal scroll) for a pasted recipe.
     * Normal modes stay a single-line field.
     */
    private void syncRecipeInput(EditText input, boolean recipe) {
        if (recipe) {
            input.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                    | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            input.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_ENTER_ACTION);
            input.setMinLines(6);
            input.setMaxLines(6);
            input.setGravity(android.view.Gravity.TOP | android.view.Gravity.START);
            // 2026-12-20: do NOT call setVerticalScrollBarEnabled(true) here —
            // this style has no scrollbar drawable, so View.onDrawScrollBars()
            // NPEs on ScrollBarDrawable.mutate() (crash seen on device).
            // A multi-line EditText already scrolls internally on its own.
            input.setHint("Dish name or paste a recipe…");
        } else {
            input.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                    | android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            input.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
            input.setMinLines(1);
            input.setMaxLines(1);
            input.setGravity(android.view.Gravity.CENTER_VERTICAL | android.view.Gravity.START);
            input.setHint("Item name");
        }
    }

    /** 2026-12-20 (v1.4): render the quick-add chips from the local ring. */
    private void populateRecentPills(View scroll, LinearLayout row, EditText input) {
        row.removeAllViews();
        java.util.List<String> names = RecentNames.load(this);
        if (names.isEmpty()) {
            scroll.setVisibility(View.GONE);
            return;
        }
        scroll.setVisibility(View.VISIBLE);
        for (String n : names) {
            TextView chip = new TextView(this);
            chip.setText(n);
            chip.setTextSize(12);
            chip.setTextColor(getColor(R.color.accent_text));
            chip.setBackgroundResource(R.drawable.bg_pill);
            chip.setPadding(dp(12), dp(6), dp(12), dp(6));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(8);
            chip.setLayoutParams(lp);
            chip.setOnClickListener(v -> {
                input.setText(n);
                input.setSelection(input.getText().length());
            });
            // 2026-12-21 (v1.8): long-press a pill to delete it from the ring.
            // The ring is device-local prefs (no server), so a pill can only
            // be removed from the phone that holds it — this is the in-app
            // lever for that, no update needed once this build is on the phone.
            chip.setOnLongClickListener(v -> {
                new androidx.appcompat.app.AlertDialog.Builder(this)
                        .setTitle("Remove \"" + n + "\" from quick add?")
                        .setPositiveButton("Remove", (d, w) -> {
                            RecentNames.remove(this, n);
                            populateRecentPills(scroll, row, input);
                        })
                        .setNegativeButton("Cancel", null)
                        .show();
                return true;
            });
            row.addView(chip);
        }
    }

    /**
     * 2026-12-20 (v1.4): recipe add path. Gemini parses the field (dish name
     * OR pasted recipe text) → N ingredient rows + ONE recipe_added event.
     * Runs off the UI thread; the sheet is already dismissed so the user sees
     * an immediate toast, then the rows arrive via the snapshot listener.
     */
    private void startRecipeAdd(String text) {
        Toast.makeText(this, "Asking Gemini for the ingredients…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            com.midhun.shoppinglist.data.GeminiClient.Recipe r =
                    com.midhun.shoppinglist.data.GeminiClient.parseRecipe(text);
            if (r == null) {
                runOnUiThread(() -> Toast.makeText(this,
                        "Couldn't read that recipe — try a dish name or paste the text",
                        Toast.LENGTH_SHORT).show());
                return;
            }
            java.util.List<String[]> rows = new ArrayList<>();
            for (com.midhun.shoppinglist.data.GeminiClient.Ingredient ing : r.ingredients) {
                rows.add(new String[]{ing.name, ing.qty == null ? "" : ing.qty});
            }
            // 2026-12-20 (v1.5): pass the cooking steps so they're stored with
            // the recipe (recipes/{recipeId}) for the recipe view.
            int n = ItemsStore.addRecipe(hid, r.name, rows, r.steps, r.serves);
            runOnUiThread(() -> Toast.makeText(this,
                    n > 0 ? "Added " + r.name + " (" + n + " ingredients)"
                          : "Couldn't save the recipe — check your connection",
                    Toast.LENGTH_SHORT).show());
        }).start();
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
