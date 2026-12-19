package com.midhun.shoppinglist;

import android.app.PendingIntent;
import android.content.Intent;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.nfc.tech.Ndef;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import com.midhun.shoppinglist.data.HouseholdStore;
import com.midhun.shoppinglist.data.TagsStore;
import com.midhun.shoppinglist.nfc.NfcTag;

import java.util.List;

/**
 * Admin → Tags (Phase 4). Admin-only in practice: the Firestore rules reject
 * tag writes from a member, and we only surface this from the admin card.
 *
 * Flow: "Add a tag" → hold a blank NTAG to the phone → we read the UID, write
 * the marker NDEF record (application/vnd.midhun.tagv1 + UID hex), then ask
 * for the item name and save households/{hid}/tags.
 */
public class TagAdminActivity extends AppCompatActivity {

    private String hid;
    private boolean adding = false;
    private byte[] pendingTagUid;
    private NfcAdapter nfcAdapter;
    private LinearLayout list;
    private TextView hint;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        setContentView(R.layout.activity_tag_admin);

        hid = new HouseholdStore(this).hid();
        list = findViewById(R.id.tag_admin_list);
        hint = findViewById(R.id.tag_admin_hint);

        View root = findViewById(R.id.tag_admin_root);
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(v.getPaddingLeft(), bars.top + dp(30),
                    v.getPaddingRight(), bars.bottom + dp(10));
            return insets;
        });

        nfcAdapter = NfcAdapter.getDefaultAdapter(this);

        findViewById(R.id.tag_add_btn).setOnClickListener(v -> {
            adding = true;
            pendingTagUid = null;
            hint.setText("Hold a blank tag to the phone…");
        });

        reload();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (nfcAdapter != null) {
            PendingIntent pi = PendingIntent.getActivity(this, 0,
                    new Intent(this, getClass()).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            nfcAdapter.enableForegroundDispatch(this, pi, null, null);
        }
        if (hid == null || !new HouseholdStore(this).isAdmin()) {
            hint.setText("Only the household admin can configure tags.");
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (nfcAdapter != null) nfcAdapter.disableForegroundDispatch(this);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        Tag tag = intent.getParcelableExtra(NfcAdapter.EXTRA_TAG);
        if (tag == null) return;
        if (!adding) return;

        String uidHex = NfcTag.uidHex(tag);
        // Write the marker record so later scans carry our private MIME type.
        String err = NfcTag.writeMarker(tag, uidHex);
        if (err != null) {
            hint.setText("Could not write tag: " + err);
            return;
        }
        pendingTagUid = tag.getId();
        adding = false;
        hint.setText("Tag written (" + uidHex + "). Name it now.");
        askName(uidHex);
    }

    private void askName(String uidHex) {
        final EditText input = new EditText(this);
        input.setHint("Item name (e.g. Pumpkin)");
        new AlertDialog.Builder(this)
                .setTitle("Name this tag")
                .setView(input)
                .setPositiveButton("Save", (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty()) { input.setError("Name required"); return; }
                    saveTag(uidHex, name);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void saveTag(String uidHex, String name) {
        new Thread(() -> {
            String id = TagsStore.save(hid, uidHex, name, name);
            runOnUiThread(() -> {
                if (id == null) {
                    Toast.makeText(this, "Could not save tag", Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, "Tag saved: " + name, Toast.LENGTH_SHORT).show();
                    hint.setText("Tap \"Add a tag\" to configure another.");
                    reload();
                }
            });
        }).start();
    }

    private void reload() {
        list.removeAllViews();
        if (hid == null) return;
        new Thread(() -> {
            List<TagsStore.TagCfg> tags = TagsStore.list(hid);
            runOnUiThread(() -> render(tags));
        }).start();
    }

    private void render(List<TagsStore.TagCfg> tags) {
        list.removeAllViews();
        if (tags.isEmpty()) {
            TextView t = new TextView(this);
            t.setText("No tags yet.");
            t.setTextSize(13);
            t.setTextColor(getColor(R.color.text_meta));
            t.setPadding(0, dp(8), 0, 0);
            list.addView(t);
            return;
        }
        for (TagsStore.TagCfg t : tags) {
            View row = LayoutInflater.from(this).inflate(R.layout.row_item, list, false);
            TextView name = row.findViewById(R.id.item_name);
            TextView meta = row.findViewById(R.id.item_meta);
            View check = row.findViewById(R.id.item_check);
            name.setText(t.itemName);
            meta.setText((t.active ? "active" : "inactive") + " · " + t.uidHex);
            check.setVisibility(View.GONE);
            row.setOnLongClickListener(v -> {
                new AlertDialog.Builder(this)
                        .setTitle(t.active ? "Deactivate " + t.itemName + "?" : "Activate " + t.itemName + "?")
                        .setPositiveButton(t.active ? "Deactivate" : "Activate", (d, w) -> new Thread(() -> {
                            boolean ok = TagsStore.setActive(hid, t.id, !t.active);
                            runOnUiThread(() -> {
                                if (!ok) Toast.makeText(this, "Could not update", Toast.LENGTH_SHORT).show();
                                reload();
                            });
                        }).start())
                        .setNegativeButton("Cancel", null)
                        .show();
                return true;
            });
            list.addView(row);
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
