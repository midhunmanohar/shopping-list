package com.midhun.shoppinglist;

import android.content.Intent;
import android.net.Uri;
import android.nfc.NdefMessage;
import android.nfc.NfcAdapter;
import android.os.Bundle;
import android.os.Parcelable;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import com.midhun.shoppinglist.data.HouseholdStore;
import com.midhun.shoppinglist.data.ItemsStore;
import com.midhun.shoppinglist.data.Repo;
import com.midhun.shoppinglist.data.TagsStore;
import com.midhun.shoppinglist.nfc.NfcTag;

/**
 * "Scan to add" — opened by the system when an NDEF tag with our private MIME
 * type is held to the phone (ACTION_NDEF_DISCOVERED intent filter).
 *
 * Resolves tags/{uidHex} in Firestore → shows the item name → one tap adds it.
 * Unknown or deactivated tag → "Not configured", nothing added.
 * Duplicate (tag already has a pending item) → decision #3: ignore + say so.
 */
public class ScanActivity extends AppCompatActivity {

    private String hid;
    private String uidHex;
    private TagsStore.TagCfg tag;
    private TextView title, subtitle, itemName, note, addBtn, dismissBtn;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        setContentView(R.layout.activity_scan);

        applyInsets();

        hid = new HouseholdStore(this).hid();
        title = findViewById(R.id.scan_title);
        subtitle = findViewById(R.id.scan_subtitle);
        itemName = findViewById(R.id.scan_item_name);
        note = findViewById(R.id.scan_note);
        addBtn = findViewById(R.id.scan_add_btn);
        dismissBtn = findViewById(R.id.scan_dismiss_btn);

        dismissBtn.setOnClickListener(v -> finish());
        addBtn.setOnClickListener(v -> addAndFinish());

        uidHex = uidFromIntent(getIntent());
        if (uidHex == null) {
            showUnknown("Tap a tag to add an item");
            return;
        }
        resolve(uidHex);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        uidHex = uidFromIntent(intent);
        if (uidHex != null) resolve(uidHex);
    }

    /** Our MIME record → UID hex; fall back to the tag UID if no record. */
    private String uidFromIntent(Intent intent) {
        if (intent == null) return null;
        // Foreground-dispatch path: MainActivity read the tag UID and passed it.
        String extraHex = intent.getStringExtra("uidHex");
        if (extraHex != null) return extraHex.toUpperCase(java.util.Locale.US);
        if (!NfcAdapter.ACTION_NDEF_DISCOVERED.equals(intent.getAction())) return null;
        Parcelable[] raw = intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES);
        if (raw != null && raw.length > 0) {
            NdefMessage msg = (NdefMessage) raw[0];
            String hex = NfcTag.uidFromMessage(msg);
            if (hex != null) return hex;
        }
        // No readable record — the tag may have been partially read.
        return null;
    }

    private void resolve(String uidHex) {
        itemName.setText("…");
        note.setText("");
        addBtn.setVisibility(View.GONE);
        new Thread(() -> {
            TagsStore.TagCfg found = hid == null ? null
                    : TagsStore.resolve(hid, uidHex);
            runOnUiThread(() -> {
                if (found == null) {
                    showUnknown("Tag not configured");
                } else {
                    tag = found;
                    title.setText("Add " + found.itemName + "?");
                    itemName.setText(found.itemName);
                    note.setText("Tag: " + (found.label == null ? "(no label)" : found.label));
                    addBtn.setVisibility(View.VISIBLE);
                }
            });
        }).start();
    }

    private void showUnknown(String message) {
        title.setText("Scan to add");
        itemName.setText("Not configured");
        note.setText(message);
        addBtn.setVisibility(View.GONE);
    }

    private void addAndFinish() {
        if (tag == null || uidHex == null) return;
        addBtn.setEnabled(false);
        new Thread(() -> {
            // Decision #3: if this tag already has a pending item, ignore + say so.
            boolean dup = TagsStore.isPending(hid, tag.uidHex);
            if (dup) {
                runOnUiThread(() -> {
                    Toast.makeText(this, "Already on list", Toast.LENGTH_SHORT).show();
                    finish();
                });
                return;
            }
            String id = ItemsStore.addFromTag(hid, tag.itemName, tag.uidHex);
            if (ItemsStore.DUPLICATE.equals(id)) {
                runOnUiThread(() -> {
                    Toast.makeText(this, "Already on list", Toast.LENGTH_SHORT).show();
                    finish();
                });
                return;
            }
            if (id != null) {
                TagsStore.touch(hid, tag.id);
                android.content.Intent i = new android.content.Intent(this, MainActivity.class);
                i.putExtra("hid", hid);
                i.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                final String added = tag.itemName;
                runOnUiThread(() -> {
                    Toast.makeText(this, "Added " + added, Toast.LENGTH_SHORT).show();
                    startActivity(i);
                    finish();
                });
            } else {
                runOnUiThread(() -> {
                    addBtn.setEnabled(true);
                    Toast.makeText(this, "Could not add", Toast.LENGTH_SHORT).show();
                });
            }
        }).start();
    }

    private void applyInsets() {
        View root = findViewById(R.id.scan_activity_root);
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(v.getPaddingLeft(), bars.top + dp(20),
                    v.getPaddingRight(), bars.bottom + dp(16));
            return insets;
        });
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
