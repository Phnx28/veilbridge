package io.github.phnx28.veilbridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Arrays;

/** Curated, transport-aware bridge settings. Location lives exclusively in ServerActivity. */
public final class SettingsActivity extends Activity {
    private Prefs prefs;
    private Spinner spMode, spSni, spScan, spExit, spNoize;
    private CheckBox cbFragment;
    private LinearLayout groupNoize, groupFragment;
    private TextView tvExitSummary, badgeExitSettings;
    private boolean animateChanges;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        prefs = new Prefs(this);
        prefs.migrateCurated(this);

        spMode = findViewById(R.id.spMode);
        spSni = findViewById(R.id.spSni);
        spScan = findViewById(R.id.spScan);
        spExit = findViewById(R.id.spExit);
        spNoize = findViewById(R.id.spNoize);
        cbFragment = findViewById(R.id.cbFragment);
        groupNoize = findViewById(R.id.groupNoize);
        groupFragment = findViewById(R.id.groupFragment);
        tvExitSummary = findViewById(R.id.tvExitSummary);
        badgeExitSettings = findViewById(R.id.badgeExitSettings);

        BottomNav.attach(this, BottomNav.TAB_SETTINGS);
        BottomNav.applyEdgeToEdge(this);

        bindSpinner(spMode, Modes.MODE_LABELS, Modes.modeIndex(prefs.mode()));
        bindSpinner(spSni, Modes.SNI_LABELS, Modes.sniIndex(prefs.sni()));
        bindSpinner(spScan, Modes.SCAN_LABELS, Modes.scanIndex(prefs.scan()));
        bindSpinner(spExit, Modes.EXIT_LABELS, Modes.exitIndex(prefs.exitLoc()));
        bindSpinner(spNoize, Modes.NOIZE_LABELS, Modes.noizeIndex(prefs.noize()));
        cbFragment.setChecked(prefs.fragmentHello());

        AdapterView.OnItemSelectedListener onChanged = new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                updateConditionalControls();
        animateChanges = true;
                saveIfChanged();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        };
        spMode.setOnItemSelectedListener(onChanged);
        spSni.setOnItemSelectedListener(onChanged);
        spScan.setOnItemSelectedListener(onChanged);
        spExit.setOnItemSelectedListener(onChanged);
        spNoize.setOnItemSelectedListener(onChanged);
        cbFragment.setOnCheckedChangeListener((btn, checked) -> saveIfChanged());
        updateConditionalControls();
        animateChanges = true;

        findViewById(R.id.rowExitShortcut).setOnClickListener(v -> BottomNav.open(this, ServerActivity.class));
        findViewById(R.id.rowViewLog).setOnClickListener(v -> LogDialog.show(this, "VeilBridge log"));
        findViewById(R.id.btnLicenses).setOnClickListener(v -> showLicenses());
    }

    @Override
    protected void onResume() {
        super.onResume();
        BottomNav.attach(this, BottomNav.TAB_SETTINGS);
        BottomNav.applyEdgeToEdge(this);
        String rawName = prefs.location();
        String label = prefs.locationLabel();
        String display = label;
        if (display == null || display.isEmpty()) {
            display = (rawName == null || rawName.isEmpty()) ? "Automatic" : rawName;
        }
        String[] split = Modes.splitLocation(display);
        tvExitSummary.setText(split[1].isEmpty() ? split[0] : split[0] + " · " + split[1]);
        String badge = Modes.locationBadge(rawName, label, split);
        badgeExitSettings.setText(badge);
        badgeExitSettings.setVisibility(badge.isEmpty() ? View.GONE : View.VISIBLE);
        badgeExitSettings.setTextSize(badge.equals("AUTO") ? 12f : 16f);
        badgeExitSettings.setTypeface(badge.equals("AUTO")
                ? getResources().getFont(R.font.bevietnampro_semibold)
                : Typeface.DEFAULT);
    }

    private static int sel(Spinner s, int len) {
        int p = s.getSelectedItemPosition();
        if (p < 0) return 0;
        return p >= len ? len - 1 : p;
    }

    private void updateConditionalControls() {
        int offset = Math.round(6f * getResources().getDisplayMetrics().density);

        String mode = Modes.MODE_KEYS[sel(spMode, Modes.MODE_KEYS.length)];
        boolean usesH3 = "h3".equals(mode) || "auto".equals(mode);
        boolean usesH2 = "h2".equals(mode) || "auto".equals(mode);

        spNoize.setEnabled(usesH3);
        setPanelVisible(groupNoize, usesH3, offset);

        cbFragment.setEnabled(usesH2);
        setPanelVisible(groupFragment, usesH2, offset);
    }

    private void setPanelVisible(View v, boolean show, int offsetPx) {
        if (show) MainActivity.showWithEntrance(v, offsetPx, animateChanges);
        else MainActivity.hidePanel(v);
    }

    private void bindSpinner(Spinner s, String[] labels, int selected) {
        ArrayAdapter<String> ad = new ArrayAdapter<>(this, R.layout.spinner_item, labels);
        ad.setDropDownViewResource(R.layout.spinner_dropdown_item);
        s.setAdapter(ad);
        s.setSelection(Math.max(0, Math.min(selected, labels.length - 1)));
    }

    private void saveIfChanged() {
        String mode = Modes.MODE_KEYS[sel(spMode, Modes.MODE_KEYS.length)];
        String sni = Modes.SNI_KEYS[sel(spSni, Modes.SNI_KEYS.length)];
        String scan = Modes.SCAN_KEYS[sel(spScan, Modes.SCAN_KEYS.length)];
        String exit = Modes.EXIT_KEYS[sel(spExit, Modes.EXIT_KEYS.length)];
        String noize = Modes.NOIZE_KEYS[sel(spNoize, Modes.NOIZE_KEYS.length)];
        boolean fragment = cbFragment.isChecked();

        if (mode.equals(prefs.mode())
                && sni.equals(prefs.sni())
                && scan.equals(prefs.scan())
                && exit.equals(prefs.exitLoc())
                && noize.equals(prefs.noize())
                && fragment == prefs.fragmentHello()) {
            return;
        }
        prefs.saveBridge(mode, scan, noize, exit, sni, fragment);
    }

    private void showLicenses() {
        final String[] files;
        try { files = getAssets().list("licenses"); } catch (Exception e) { return; }
        if (files == null || files.length == 0) {
            Toast.makeText(this, "No bundled license files found", Toast.LENGTH_SHORT).show();
            return;
        }
        Arrays.sort(files);
        new AlertDialog.Builder(this)
                .setTitle("Licenses and notices")
                .setItems(files, (d, which) -> showLicenseFile(files[which]))
                .setNegativeButton("Close", null)
                .show();
    }

    private void showLicenseFile(String name) {
        new Thread(() -> {
            String body;
            try (java.io.InputStream in = getAssets().open("licenses/" + name);
                 java.io.InputStreamReader reader = new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8)) {
                StringBuilder sb = new StringBuilder();
                char[] buf = new char[4096];
                int n;
                int cap = 1536 * 1024;
                boolean truncated = false;
                while ((n = reader.read(buf)) > 0) {
                    if (sb.length() + n > cap) {
                        sb.append(buf, 0, cap - sb.length());
                        truncated = true;
                        break;
                    }
                    sb.append(buf, 0, n);
                }
                body = sb.toString();
                if (truncated) body += "\n\n[Truncated at 1.5M characters. Full text is in APK assets/licenses/" + name + "]";
            } catch (Exception e) {
                body = "Could not read license: " + e.getMessage();
            }
            final String text = body;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                new AlertDialog.Builder(this)
                        .setTitle(name)
                        .setMessage(text)
                        .setPositiveButton("Back", (d, w) -> showLicenses())
                        .show();
            });
        }, "license-read").start();
    }
}
