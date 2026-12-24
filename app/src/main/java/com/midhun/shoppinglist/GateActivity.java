package com.midhun.shoppinglist;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.EditText;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import com.midhun.shoppinglist.auth.GoogleAuth;
import com.midhun.shoppinglist.data.HouseholdStore;

/**
 * Sign-in + household gate.
 *   not signed in  -> Google button
 *   signed in, no household -> create (admin) / join with code (member)
 *   has household -> MainActivity
 */
public class GateActivity extends AppCompatActivity {

    private TextView btnGoogle, btnCreate, btnJoin, status;
    private View householdStep;
    private EditText inputCode;
    private HouseholdStore store;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        setContentView(R.layout.activity_gate);

        applyInsets();

        store = new HouseholdStore(this);
        btnGoogle = findViewById(R.id.btn_google);
        btnCreate = findViewById(R.id.btn_create);
        btnJoin = findViewById(R.id.btn_join);
        status = findViewById(R.id.gate_status);
        householdStep = findViewById(R.id.household_step);
        inputCode = findViewById(R.id.input_code);

        btnGoogle.setOnClickListener(v -> signedInFlow());
        btnCreate.setOnClickListener(v -> createHousehold());
        btnJoin.setOnClickListener(v -> joinHousehold());

        // Already signed in? go straight to the household step.
        if (GoogleAuth.current() != null) {
            btnGoogle.setVisibility(View.GONE);
            showHouseholdStep();
        }
    }

    private void applyInsets() {
        View root = findViewById(R.id.gate_root);
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(0, bars.top, 0, bars.bottom);
            return insets;
        });
    }

    private void setStatus(String s) {
        status.setVisibility(s == null ? View.GONE : View.VISIBLE);
        if (s != null) status.setText(s);
    }

    private void signedInFlow() {
        setStatus("Opening Google sign-in…");
        GoogleAuth.signIn(this, new GoogleAuth.Cb() {
            @Override public void onSignedIn(com.google.firebase.auth.FirebaseUser user) {
                setStatus(null);
                btnGoogle.setVisibility(View.GONE);
                com.midhun.shoppinglist.push.PushRegistrar.register();
                showHouseholdStep();
            }
            @Override public void onError(String msg) {
                setStatus(msg);
            }
        });
    }

    private void showHouseholdStep() {
        // 2026-12-18 (Midhun): login must not re-ask for a household / invite
        // code once the user has joined one. Membership is stored in Firestore
        // (households/{hid}/members/{uid}) and survives logout — only the
        // local prefs cache is wiped by clear(). So: try the cache, and if it
        // is empty (fresh login), look the membership up on the server.
        // NOTE: Tasks.await blocks — always on a worker thread.
        String hid = store.hid();
        new Thread(() -> {
            String resolvedHid = hid;
            if (resolvedHid == null) {
                String[] found = store.findMyHousehold();
                if (found != null) resolvedHid = found[0];
            } else if (!store.hasMembership(resolvedHid)) {
                // Stale cache (e.g. removed from the household) — re-resolve.
                resolvedHid = null;
                String[] found = store.findMyHousehold();
                if (found != null) resolvedHid = found[0];
            }

            final String goHid = resolvedHid;
            runOnUiThread(() -> {
                if (goHid != null) {
                    store.refreshRole(goHid);
                    goMain(goHid);
                } else {
                    householdStep.setVisibility(View.VISIBLE);
                }
            });
        }).start();
    }

    private void createHousehold() {
        setStatus("Creating household…");
        // 2026-12-24: staging households are named "STAGING" so they are
        // unmistakable in the Firestore console and can never be confused
        // with the real household.
        String name = BuildConfig.IS_STAGING ? "STAGING" : "HH1";
        store.createHousehold(name, new HouseholdStore.Callback() {
            @Override public void ok(String hid, String code) {
                runOnUiThread(() -> {
                    setStatus("Household ready — invite code: " + code);
                    goMain(hid);
                });
            }
            @Override public void fail(String msg) {
                runOnUiThread(() -> setStatus("Could not create: " + msg));
            }
        });
    }

    private void joinHousehold() {
        String code = inputCode.getText().toString().trim().toUpperCase();
        if (code.length() < 4) { setStatus("Enter the invite code"); return; }
        setStatus("Joining…");
        store.joinByCode(code, new HouseholdStore.Callback() {
            @Override public void ok(String hid, String c) { runOnUiThread(() -> goMain(hid)); }
            @Override public void fail(String msg) { runOnUiThread(() -> setStatus(msg)); }
        });
    }

    private void goMain(String hid) {
        Intent i = new Intent(this, MainActivity.class);
        i.putExtra("hid", hid);
        startActivity(i);
        finish();
    }
}
