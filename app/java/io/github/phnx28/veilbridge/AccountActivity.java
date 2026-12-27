package io.github.phnx28.veilbridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.text.method.HideReturnsTransformationMethod;
import android.text.method.PasswordTransformationMethod;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

/** Sign in, create a free Hotspot Shield account, or clear saved credentials. */
public final class AccountActivity extends Activity {
    private EditText etEmail, etPassword;
    private Button btnSignIn, btnSignUp, btnSignOut;
    private ImageButton btnTogglePassword;
    private LinearLayout statusCard, credentialsCard;
    private TextView tvTitle, tvStatus;
    private ProgressBar progress;
    private Prefs prefs;
    private boolean busy;
    private boolean destroyed;
    private boolean passwordVisible;

    @Override
    protected void onDestroy() {
        destroyed = true;
        super.onDestroy();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_account);
        prefs = new Prefs(this);

        etEmail = findViewById(R.id.etEmail);
        etPassword = findViewById(R.id.etPassword);
        btnSignIn = findViewById(R.id.btnSignIn);
        btnSignUp = findViewById(R.id.btnSignUp);
        btnSignOut = findViewById(R.id.btnSignOut);
        btnTogglePassword = findViewById(R.id.btnTogglePassword);
        statusCard = findViewById(R.id.statusCard);
        credentialsCard = findViewById(R.id.credentialsCard);
        tvTitle = findViewById(R.id.tvAccountTitle);
        tvStatus = findViewById(R.id.tvAccountStatus);
        progress = findViewById(R.id.progress);

        BottomNav.attach(this, BottomNav.TAB_ACCOUNT);
        tvStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);

        etEmail.setText(prefs.email());
        // Never prefill stored password into the EditText.
        etPassword.setText("");
        syncAccountCard();

        btnTogglePassword.setOnClickListener(v -> togglePassword());
        btnSignIn.setOnClickListener(v -> submit(false));
        btnSignUp.setOnClickListener(v -> submit(true));
        findViewById(R.id.btnLog).setOnClickListener(v -> LogDialog.show(this, "VeilBridge log"));
        btnSignOut.setOnClickListener(v -> {
            if (busy) return;
            new AlertDialog.Builder(this)
                    .setTitle("Sign out?")
                    .setMessage("Clears saved credentials, keys, and logs, and disconnects the tunnel.")
                    .setPositiveButton("Sign out", (d, w) -> performSignOut())
                    .setNegativeButton("Cancel", null)
                    .show();
        });
    }

    private void performSignOut() {
        prefs.clearAccount();
        try { KeepAliveService.stop(this); } catch (Throwable ignored) {}
        TunnelManager.get().stop();
        try { AetherProcess.shared(this).stop(); } catch (Throwable ignored) {}
        etEmail.setText("");
        etPassword.setText("");
        etEmail.setError(null);
        etPassword.setError(null);
        syncAccountCard();
        Toast.makeText(this, "Signed out", Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        BottomNav.attach(this, BottomNav.TAB_ACCOUNT);
        if (!busy) syncAccountCard();
    }

    private void syncAccountCard() {
        boolean signedIn = prefs.hasAccount();
        credentialsCard.setVisibility(signedIn ? View.GONE : View.VISIBLE);
        btnSignIn.setVisibility(signedIn ? View.GONE : View.VISIBLE);
        btnSignUp.setVisibility(signedIn ? View.GONE : View.VISIBLE);
        btnSignOut.setVisibility(signedIn ? View.VISIBLE : View.GONE);
        if (signedIn) {
            String email = prefs.email();
            String title = email == null || email.isEmpty() ? "Signed in" : "Signed in · " + email;
            showStatus(title, "", R.drawable.bg_card_success, R.color.connected);
        } else {
            showStatus("Not signed in", "", R.drawable.bg_card, R.color.text_dim);
        }
    }

    private void togglePassword() {
        int pos = etPassword.getSelectionEnd();
        passwordVisible = !passwordVisible;
        if (passwordVisible) {
            etPassword.setTransformationMethod(HideReturnsTransformationMethod.getInstance());
            btnTogglePassword.setImageResource(R.drawable.ic_eye_off);
            btnTogglePassword.setContentDescription("Hide password");
        } else {
            etPassword.setTransformationMethod(PasswordTransformationMethod.getInstance());
            btnTogglePassword.setImageResource(R.drawable.ic_eye);
            btnTogglePassword.setContentDescription("Show password");
        }
        if (pos >= 0) etPassword.setSelection(pos);
    }

    private void showStatus(String title, String body, int bgRes, int bodyColorRes) {
        statusCard.setBackgroundResource(bgRes);
        tvTitle.setText(title);
        if (body == null || body.isEmpty()) {
            tvStatus.setText("");
            tvStatus.setVisibility(View.GONE);
        } else {
            tvStatus.setText(body);
            tvStatus.setTextColor(getColor(bodyColorRes));
            tvStatus.setVisibility(View.VISIBLE);
        }
    }

    private void setBusy(boolean on) {
        busy = on;
        progress.setVisibility(on ? View.VISIBLE : View.GONE);
        btnSignIn.setEnabled(!on);
        btnSignUp.setEnabled(!on);
        btnSignOut.setEnabled(!on);
        btnSignIn.setAlpha(on ? 0.55f : 1f);
        btnSignUp.setAlpha(on ? 0.55f : 1f);
        btnSignOut.setAlpha(on ? 0.45f : 1f);
    }

    private void submit(boolean signup) {
        if (busy) return;
        String email = etEmail.getText().toString().trim();
        String password = etPassword.getText().toString();
        etEmail.setError(null);
        etPassword.setError(null);
        if (email.isEmpty()) {
            etEmail.setError("Email required");
            showStatus("Email required", "", R.drawable.bg_card_error, R.color.danger_text);
            etEmail.requestFocus();
            return;
        }
        if (password.isEmpty()) {
            etPassword.setError("Password required");
            showStatus("Password required", "", R.drawable.bg_card_error, R.color.danger_text);
            etPassword.requestFocus();
            return;
        }
        setBusy(true);
        (signup ? btnSignUp : btnSignIn).setText(signup ? "Creating…" : "Signing in…");
        showStatus(signup ? "Creating account" : "Signing in", "", R.drawable.bg_card, R.color.text_dim);
        KeepAliveService.start(this, signup ? "Creating account…" : "Signing in…");
        TunnelManager.get().account(this, email, password, signup, new TunnelManager.AccountListener() {
            @Override
            public void onProgress(String message) {
                if (!destroyed && !isFinishing()) tvStatus.setText(message);
            }

            @Override
            public void onDone(boolean ok, String message) {
                if (destroyed || isFinishing()) return;
                setBusy(false);
                btnSignIn.setText("Sign in");
                btnSignUp.setText("Create free account");
                if (ok) {
                    etPassword.setText("");
                    syncAccountCard();
                    Toast.makeText(AccountActivity.this, "Signed in", Toast.LENGTH_SHORT).show();
                } else {
                    String detail = ConnectionText.friendlyError(message);
                    showStatus("Couldn't sign in", detail, R.drawable.bg_card_error, R.color.danger_text);
                }
            }
        });
    }
}
