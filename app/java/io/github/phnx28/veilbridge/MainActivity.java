package io.github.phnx28.veilbridge;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.VpnService;
import android.os.Bundle;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.PathInterpolator;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/** Home (Tunnel) screen: Midnight Rail Map 4-stop route diagram and single primary action. */
public final class MainActivity extends Activity implements TunnelManager.Listener {
    private static final int REQ_VPN = 1001;
    private static final int STAGE_COUNT = 5;
    static final PathInterpolator EASE_OUT = new PathInterpolator(0.23f, 1f, 0.32f, 1f);

    private TextView tvStatus, tvSub, tvTunnel, tvAether, tvMode, tvErrorBody, tvProgressTitle;
    private TextView tvStopBridgeMeta, tvStopHssMeta, tvStopExitName;
    private TextView badgeBridge, badgeHss, badgeExit;
    private View statusDot, nodeDevice, nodeBridge, nodeHss, nodeExit;
    private RoutePathView routePath;
    private GradientDrawable nodeDeviceBg, nodeBridgeBg, nodeHssBg, nodeExitBg;
    private Button btnConnect, btnReconnect, btnErrorAction, btnLog;
    private LinearLayout connectLog, logRows, errorPanel;
    private TunnelManager manager;
    private Prefs prefs;
    private String versionName = "";
    private final ArrayDeque<LogEntry> logEntries = new ArrayDeque<>();
    private final SimpleDateFormat logTimeFmt = new SimpleDateFormat("HH:mm:ss", Locale.US);
    private String lastLogMessage = "";
    private String promptedDivergeKey = "";
    private boolean renderedOnce;
    private boolean renderedOnceNotify;
    private Runnable errorActionTarget;

    private static final class LogEntry {
        final String time;
        final String label;
        final boolean failed;
        LogEntry(String time, String label, boolean failed) {
            this.time = time;
            this.label = label;
            this.failed = failed;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        prefs = new Prefs(this);
        manager = TunnelManager.get();

        tvStatus = findViewById(R.id.tvStatus);
        tvSub = findViewById(R.id.tvSub);
        tvTunnel = findViewById(R.id.tvTunnel);
        tvAether = findViewById(R.id.tvAether);
        tvMode = findViewById(R.id.tvMode);
        tvErrorBody = findViewById(R.id.tvErrorBody);
        tvProgressTitle = findViewById(R.id.tvProgressTitle);
        tvStopBridgeMeta = findViewById(R.id.tvStopBridgeMeta);
        tvStopHssMeta = findViewById(R.id.tvStopHssMeta);
        tvStopExitName = findViewById(R.id.tvStopExitName);
        badgeBridge = findViewById(R.id.badgeBridge);
        badgeHss = findViewById(R.id.badgeHss);
        badgeExit = findViewById(R.id.badgeExit);
        statusDot = findViewById(R.id.statusDot);
        nodeDevice = findViewById(R.id.nodeDevice);
        nodeBridge = findViewById(R.id.nodeBridge);
        nodeHss = findViewById(R.id.nodeHss);
        nodeExit = findViewById(R.id.nodeExit);
        routePath = findViewById(R.id.routePath);
        routePath.setStops(nodeDevice, nodeBridge, nodeHss, nodeExit);
        routePath.setLegColors(getColor(R.color.accent), getColor(R.color.connecting), getColor(R.color.rail_idle));
        nodeDeviceBg = makeNodeDrawable();
        nodeBridgeBg = makeNodeDrawable();
        nodeHssBg = makeNodeDrawable();
        nodeExitBg = makeNodeDrawable();
        nodeDevice.setBackground(nodeDeviceBg);
        nodeBridge.setBackground(nodeBridgeBg);
        nodeHss.setBackground(nodeHssBg);
        nodeExit.setBackground(nodeExitBg);
        btnConnect = findViewById(R.id.btnConnect);
        btnReconnect = findViewById(R.id.btnReconnect);
        btnErrorAction = findViewById(R.id.btnErrorAction);
        btnLog = findViewById(R.id.tvLog);
        connectLog = findViewById(R.id.connectLog);
        logRows = findViewById(R.id.logRows);
        errorPanel = findViewById(R.id.errorPanel);

        BottomNav.attach(this, BottomNav.TAB_TUNNEL);
        BottomNav.applyEdgeToEdge(this);
        animatePress(btnConnect);

        btnConnect.setOnClickListener(v -> onConnectClick());
        btnReconnect.setOnClickListener(v -> startConnect());
        btnLog.setOnClickListener(v -> LogDialog.show(this, "VeilBridge log"));
        btnErrorAction.setOnClickListener(v -> {
            if (errorActionTarget != null) errorActionTarget.run();
        });
        findViewById(R.id.rowStopBridge).setOnClickListener(v -> BottomNav.open(this, SettingsActivity.class));
        findViewById(R.id.rowStopHss).setOnClickListener(v -> BottomNav.open(this, SettingsActivity.class));
        findViewById(R.id.rowStopExit).setOnClickListener(v -> BottomNav.open(this, ServerActivity.class));

        tvStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        tvSub.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        try {
            versionName = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception ignored) {}
    }

    private void animatePress(View v) {
        v.setOnTouchListener((view, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    if (ValueAnimator.areAnimatorsEnabled()) {
                        view.animate().scaleX(0.98f).scaleY(0.98f)
                                .setDuration(100).setInterpolator(EASE_OUT).start();
                    }
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (ValueAnimator.areAnimatorsEnabled()) {
                        view.animate().scaleX(1f).scaleY(1f)
                                .setDuration(160).setInterpolator(EASE_OUT).start();
                    } else {
                        view.animate().cancel();
                        view.setScaleX(1f);
                        view.setScaleY(1f);
                    }
                    break;
                default:
                    break;
            }
            return false;
        });
    }

    static void showWithEntrance(View v, int offsetPx, boolean animate) {
        if (v.getVisibility() == View.VISIBLE) return;
        v.animate().cancel();
        if (animate && ValueAnimator.areAnimatorsEnabled()) {
            v.setAlpha(0f);
            v.setTranslationY(offsetPx);
            v.setVisibility(View.VISIBLE);
            v.animate().alpha(1f).translationY(0f)
                    .setDuration(180).setInterpolator(EASE_OUT).start();
        } else {
            v.setAlpha(1f);
            v.setTranslationY(0f);
            v.setVisibility(View.VISIBLE);
        }
    }

    static void hidePanel(View v) {
        if (v.getVisibility() == View.GONE) return;
        v.animate().cancel();
        v.setAlpha(1f);
        v.setTranslationY(0f);
        v.setVisibility(View.GONE);
    }

    @Override
    protected void onResume() {
        super.onResume();
        BottomNav.attach(this, BottomNav.TAB_TUNNEL);
        manager.setListener(this);
        maybePromptReconnect();
    }

    private String currentSettingsKey() {
        java.util.List<String> apps = new java.util.ArrayList<>(prefs.bypassApps());
        java.util.Collections.sort(apps);
        return prefs.mode() + "|" + prefs.sni() + "|" + prefs.scan() + "|" + prefs.noize()
                + "|" + prefs.fragmentHello() + "|" + prefs.exitLoc() + "|" + prefs.location()
                + "|" + prefs.bypassIran() + "|" + apps;
    }

    private void maybePromptReconnect() {
        if (manager.state() != TunnelManager.State.CONNECTED || !settingsDiverged()) {
            promptedDivergeKey = "";
            return;
        }
        String key = currentSettingsKey();
        if (key.equals(promptedDivergeKey)) return;
        promptedDivergeKey = key;
        new AlertDialog.Builder(this)
                .setTitle("Reconnect to apply changes?")
                .setMessage("Your settings or server location changed. Reconnect now to apply them.")
                .setPositiveButton("Reconnect", (d, w) -> startConnect())
                .setNegativeButton("Later", null)
                .show();
    }

    @Override
    protected void onPause() {
        super.onPause();
        manager.setListener(null);
    }

    private void populateRouteMeta(String modeKey, boolean useActiveSnapshot) {
        String safeMode = (modeKey == null || modeKey.isEmpty()) ? prefs.mode() : modeKey;
        String sni = useActiveSnapshot && !manager.activeSni().isEmpty() ? manager.activeSni() : prefs.sni();
        String scan = useActiveSnapshot && !manager.activeScan().isEmpty() ? manager.activeScan() : prefs.scan();
        tvStopBridgeMeta.setText(sni);
        badgeBridge.setText(Modes.modeShort(safeMode).toUpperCase(Locale.US));

        tvStopHssMeta.setText("WireGuard · " + Modes.scanLabel(scan));
        badgeHss.setText("WG");

        String rawName = useActiveSnapshot ? manager.activeLocation() : prefs.location();
        String exitLabel = useActiveSnapshot ? manager.activeLocationLabel() : prefs.locationLabel();
        String display = exitLabel;
        if (display == null || display.isEmpty()) {
            display = (rawName == null || rawName.isEmpty()) ? "Automatic" : rawName;
        }
        String[] split = Modes.splitLocation(display);
        tvStopExitName.setText(split[0]);
        setLocationBadge(badgeExit, rawName, exitLabel, split);
    }

    private void setExitMeta(String extra, boolean useActiveSnapshot) {
        String rawName = useActiveSnapshot ? manager.activeLocation() : prefs.location();
        String exitLabel = useActiveSnapshot ? manager.activeLocationLabel() : prefs.locationLabel();
        String display = exitLabel;
        if (display == null || display.isEmpty()) {
            display = (rawName == null || rawName.isEmpty()) ? "Automatic" : rawName;
        }
        String city = Modes.splitLocation(display)[1];
        String line;
        if (extra != null && !extra.isEmpty()) {
            line = city.isEmpty() ? extra : city + " · " + extra;
        } else {
            line = city;
        }
        if (line.isEmpty()) {
            tvTunnel.setText("");
            tvTunnel.setVisibility(View.GONE);
        } else {
            tvTunnel.setText(line);
            tvTunnel.setVisibility(View.VISIBLE);
        }
    }

    private boolean settingsDiverged() {
        return !prefs.mode().equals(manager.activeModeSnap())
                || !prefs.sni().equals(manager.activeSni())
                || !prefs.scan().equals(manager.activeScan())
                || !prefs.noize().equals(manager.activeNoize())
                || prefs.fragmentHello() != manager.activeFragment()
                || !prefs.exitLoc().equals(manager.activeExitLoc())
                || !prefs.location().equals(manager.activeLocation())
                || prefs.bypassIran() != manager.activeBypassIran()
                || !prefs.bypassApps().equals(manager.activeBypassApps());
    }

    private void setLocationBadge(TextView badge, String rawName, String label, String[] split) {
        String value = Modes.locationBadge(rawName, label, split);
        badge.setText(value);
        badge.setVisibility(value.isEmpty() ? View.GONE : View.VISIBLE);
        badge.setTextSize(value.equals("AUTO") ? 12f : 16f);
        badge.setTypeface(value.equals("AUTO")
                ? getResources().getFont(R.font.bevietnampro_semibold)
                : Typeface.DEFAULT);
    }

    private GradientDrawable makeNodeDrawable() {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(getColor(R.color.rail_idle));
        return gd;
    }

    private void setNodeColor(GradientDrawable gd, int colorRes) {
        gd.setColor(getColor(colorRes));
    }

    private void setRail(int cDev, int s1, int cBridge, int s2, int cHss, int s3, int cExit) {
        setNodeColor(nodeDeviceBg, cDev);
        setNodeColor(nodeBridgeBg, cBridge);
        setNodeColor(nodeHssBg, cHss);
        setNodeColor(nodeExitBg, cExit);
        routePath.setLegColors(getColor(s1), getColor(s2), getColor(s3));
    }

    private void setStatusBadge(String label, int dotColorRes) {
        tvMode.setText(label);
        statusDot.setBackgroundTintList(ColorStateList.valueOf(getColor(dotColorRes)));
    }

    private void setFooterStatus(String text) {
        if (versionName.isEmpty()) {
            tvAether.setText(text == null ? "" : text);
        } else if (text == null || text.isEmpty()) {
            tvAether.setText("v" + versionName);
        } else {
            tvAether.setText("v" + versionName + " · " + text);
        }
    }

    private void setSub(String text) {
        if (text == null || text.isEmpty()) {
            tvSub.setText("");
            tvSub.setVisibility(View.GONE);
        } else {
            tvSub.setText(text);
            tvSub.setVisibility(View.VISIBLE);
        }
    }

    private void applyButton(int textRes, int bgRes, int inkRes) {
        btnConnect.setEnabled(true);
        btnConnect.setAlpha(1f);
        btnConnect.setText(textRes);
        btnConnect.setBackgroundResource(bgRes);
        btnConnect.setTextColor(getColor(inkRes));
        btnConnect.setContentDescription(getString(textRes));
    }

    private void onConnectClick() {
        TunnelManager.State s = manager.state();
        if (s == TunnelManager.State.CONNECTED || s == TunnelManager.State.CONNECTING) {
            manager.stop();
            return;
        }
        if (!prefs.hasAccount()) {
            BottomNav.open(this, AccountActivity.class);
            return;
        }
        Intent consent = VpnService.prepare(this);
        if (consent != null) {
            startActivityForResult(consent, REQ_VPN);
        } else {
            startConnect();
        }
    }

    private void startConnect() {
        KeepAliveService.start(this, "Connecting through Aether…");
        manager.start(getApplicationContext());
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) startConnect();
            else Toast.makeText(this, "VPN permission denied", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public void onState(TunnelManager.State state, String main, String detail) {
        render(state, main, detail);
    }

    private int stageFor(String detail) {
        String d = detail == null ? "" : detail;
        if (d.startsWith("Aether bridge ready")) return 1;
        if (d.startsWith("Signing in")) return 2;
        if (d.startsWith("Negotiating")) return 3;
        if (d.startsWith("Opening")) return 4;
        return 0;
    }

    private void addLog(String message, boolean failed) {
        if (message == null || message.isEmpty()) return;
        String label = failed ? ConnectionText.friendlyError(message) : ConnectionText.compactDetail(message);
        if (label.equals(lastLogMessage)) return;
        lastLogMessage = label;
        if (logEntries.size() >= 6) logEntries.removeFirst();
        String time = logTimeFmt.format(new Date());
        logEntries.addLast(new LogEntry(time, label, failed));
    }

    private void renderLog(boolean failed) {
        if (logEntries.isEmpty()) {
            hidePanel(connectLog);
            return;
        }
        showWithEntrance(connectLog, dp(6), renderedOnce);
        tvProgressTitle.setText(failed ? "Last failure" : "Connection progress");
        logRows.removeAllViews();
        int idx = 0;
        for (LogEntry entry : logEntries) {
            idx++;
            boolean latest = idx == logEntries.size();
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            if (idx > 1) rlp.topMargin = dp(6);
            row.setLayoutParams(rlp);

            View dot = new View(this);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(7), dp(7));
            dlp.setMarginEnd(dp(9));
            dot.setLayoutParams(dlp);
            dot.setBackgroundResource(R.drawable.dot_circle);
            dot.setBackgroundTintList(ColorStateList.valueOf(
                    getColor(entry.failed ? R.color.danger : R.color.connected_rail)));

            TextView tv = new TextView(this);
            tv.setText(entry.time + "  " + entry.label);
            tv.setTextColor(getColor(latest ? R.color.text : R.color.text_muted));
            tv.setTextSize(12f);
            tv.setFontFeatureSettings("tnum");
            tv.setTypeface(getResources().getFont(latest && !failed
                    ? R.font.bevietnampro_semibold : R.font.bevietnampro_regular));
            tv.setLineSpacing(dp(2), 1f);

            row.addView(dot);
            row.addView(tv);
            logRows.addView(row);
        }
    }

    private void render(TunnelManager.State state, String main, String detail) {
        boolean noAccount = !prefs.hasAccount();
        boolean active = state == TunnelManager.State.CONNECTED || state == TunnelManager.State.CONNECTING;
        String shownMode = active && !prefs.activeMode().isEmpty() ? prefs.activeMode() : prefs.mode();
        String d = detail == null ? "" : detail.trim();
        populateRouteMeta(shownMode, active);
        if (state != TunnelManager.State.ERROR) hidePanel(errorPanel);
        if (state != TunnelManager.State.CONNECTING && state != TunnelManager.State.ERROR) hidePanel(connectLog);
        tvStatus.setTextColor(getColor(R.color.text));
        errorActionTarget = null;

        if (state == TunnelManager.State.CONNECTED) {
            boolean diverged = settingsDiverged();
            setStatusBadge("Protected", R.color.connected_rail);
            tvStatus.setText(R.string.connected);
            tvStatus.setTextColor(getColor(R.color.connected));
            setSub(diverged ? "Reconnect to apply new settings" : "");
            btnReconnect.setVisibility(diverged ? View.VISIBLE : View.GONE);
            String ip = "";
            int sep = d.lastIndexOf(" · ");
            if (sep > 0) ip = d.substring(sep + 3).trim();
            setExitMeta(ip, true);
            setRail(R.color.connected_rail, R.color.connected_rail, R.color.connected_rail,
                    R.color.connected_rail, R.color.connected_rail, R.color.connected_rail, R.color.connected_rail);
            applyButton(R.string.disconnect, R.drawable.btn_connect_on, R.color.danger_text);
            setFooterStatus("");
            logEntries.clear();
            lastLogMessage = "";
        } else if (state == TunnelManager.State.CONNECTING) {
            btnReconnect.setVisibility(View.GONE);
            if (!renderedOnce || lastLogMessage.isEmpty() || !manager.isRunning()) {
                logEntries.clear();
                lastLogMessage = "";
            }
            int stage = stageFor(d);
            setStatusBadge("Step " + (stage + 1) + "/" + STAGE_COUNT, R.color.connecting);
            tvStatus.setText(R.string.connecting);
            tvStatus.setTextColor(getColor(R.color.connecting_text));
            String phase = d.isEmpty() ? "Starting Aether engine" : d;
            setSub(phase);
            setExitMeta("", true);
            setRail(
                    R.color.connected_rail,
                    stage >= 1 ? R.color.connected_rail : R.color.accent,
                    stage >= 1 ? R.color.connected_rail : R.color.accent,
                    stage >= 2 ? R.color.connected_rail : (stage == 1 ? R.color.connecting : R.color.rail_idle),
                    stage >= 3 ? R.color.connected_rail : (stage >= 2 ? R.color.connecting : R.color.rail_idle),
                    stage >= 4 ? R.color.connecting : R.color.rail_idle,
                    stage >= 4 ? R.color.connecting : R.color.rail_idle);
            addLog(phase, false);
            renderLog(false);
            applyButton(R.string.cancel_connection, R.drawable.btn_connect_connecting, R.color.cta_connecting_ink);
            setFooterStatus("");
        } else if (state == TunnelManager.State.ERROR) {
            btnReconnect.setVisibility(View.GONE);
            setStatusBadge("Failed", R.color.danger);
            tvStatus.setText(R.string.connection_failed);
            tvStatus.setTextColor(getColor(R.color.danger));
            setSub("");
            String raw = ConnectionText.messageOf(d);
            String friendly = ConnectionText.friendlyError(raw);
            String lower = raw.toLowerCase(Locale.US);
            tvErrorBody.setText(friendly);
            if (ConnectionText.isOptionError(raw)) {
                btnErrorAction.setText("Settings");
                errorActionTarget = () -> BottomNav.open(this, SettingsActivity.class);
            } else if (lower.contains("login") || lower.contains("401") || lower.contains("403")
                    || lower.contains("password") || lower.contains("credential")) {
                btnErrorAction.setText("Account");
                errorActionTarget = () -> BottomNav.open(this, AccountActivity.class);
            } else {
                btnErrorAction.setText("Log");
                errorActionTarget = () -> LogDialog.show(this, "VeilBridge log");
            }
            showWithEntrance(errorPanel, dp(6), renderedOnce);
            setExitMeta("", false);
            setRail(R.color.white, R.color.accent, R.color.danger,
                    R.color.danger, R.color.danger, R.color.rail_idle, R.color.rail_idle);
            addLog(raw, true);
            renderLog(true);
            applyButton(R.string.try_again, R.drawable.btn_connect_error, R.color.cta_error_ink);
            setFooterStatus("");
        } else if (noAccount) {
            btnReconnect.setVisibility(View.GONE);
            setStatusBadge("No account", R.color.connecting);
            tvStatus.setText(R.string.not_signed_in);
            setSub("");
            setExitMeta("", false);
            setRail(R.color.white, R.color.rail_idle, R.color.rail_idle,
                    R.color.rail_idle, R.color.rail_idle, R.color.rail_idle, R.color.rail_idle);
            applyButton(R.string.add_account, R.drawable.btn_primary, R.color.on_accent);
            setFooterStatus("");
            logEntries.clear();
            lastLogMessage = "";
        } else {
            btnReconnect.setVisibility(View.GONE);
            setStatusBadge("Idle", R.color.connecting);
            tvStatus.setText(R.string.route_standing_by);
            setSub("");
            setExitMeta("", false);
            setRail(R.color.white, R.color.accent, R.color.accent,
                    R.color.connecting, R.color.connecting, R.color.rail_idle, R.color.connected_rail);
            applyButton(R.string.start_route, R.drawable.btn_connect_idle, R.color.cta_connect_ink);
            setFooterStatus("");
            logEntries.clear();
            lastLogMessage = "";
        }
        renderedOnce = true;
        if (!renderedOnceNotify) {
            renderedOnceNotify = true;
            if (android.os.Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1003);
            }
        }
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
