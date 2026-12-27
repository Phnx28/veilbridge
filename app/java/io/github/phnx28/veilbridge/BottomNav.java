package io.github.phnx28.veilbridge;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.os.Build;
import android.view.View;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

/** Shared 4-destination bottom navigation wired identically across all activities. */
final class BottomNav {
    static final int TAB_TUNNEL = 0;
    static final int TAB_SERVERS = 1;
    static final int TAB_SETTINGS = 2;
    static final int TAB_ACCOUNT = 3;
    private static Typeface fontRegular;
    private static Typeface fontSemiBold;

    private BottomNav() {}

    static void applyEdgeToEdge(Activity activity) {
        if (Build.VERSION.SDK_INT < 30) return;
        View root = activity.findViewById(android.R.id.content);
        if (root == null) return;
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            Insets ime = insets.getInsets(WindowInsets.Type.ime());
            v.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
            return insets;
        });
        root.requestApplyInsets();
    }

    static void attach(Activity activity, int activeTab) {
        bind(activity, R.id.navTunnel, R.id.pillTunnel, R.id.icTunnel, R.id.lblTunnel,
                TAB_TUNNEL == activeTab, MainActivity.class);
        bind(activity, R.id.navServers, R.id.pillServers, R.id.icServers, R.id.lblServers,
                TAB_SERVERS == activeTab, ServerActivity.class);
        bind(activity, R.id.navSettings, R.id.pillSettings, R.id.icSettings, R.id.lblSettings,
                TAB_SETTINGS == activeTab, SettingsActivity.class);
        bind(activity, R.id.navAccount, R.id.pillAccount, R.id.icAccount, R.id.lblAccount,
                TAB_ACCOUNT == activeTab, AccountActivity.class);
    }

    private static void bind(Activity activity, int tabId, int pillId, int iconId, int labelId,
                             boolean active, Class<?> target) {
        View tab = activity.findViewById(tabId);
        FrameLayout pill = activity.findViewById(pillId);
        ImageView icon = activity.findViewById(iconId);
        TextView label = activity.findViewById(labelId);
        if (tab == null || pill == null || icon == null || label == null) return;

        int tint = activity.getColor(active ? R.color.nav_active_ink : R.color.nav_inactive_ink);
        pill.setBackgroundResource(active ? R.drawable.bg_nav_pill : 0);
        icon.setImageTintList(ColorStateList.valueOf(tint));
        label.setTextColor(tint);
        if (fontRegular == null) fontRegular = activity.getResources().getFont(R.font.bevietnampro_regular);
        if (fontSemiBold == null) fontSemiBold = activity.getResources().getFont(R.font.bevietnampro_semibold);
        label.setTypeface(active ? fontSemiBold : fontRegular);
        tab.setBackgroundResource(active ? 0 : R.drawable.btn_ghost);
        tab.setSelected(active);

        if (active) {
            tab.setOnClickListener(null);
            tab.setClickable(false);
        } else {
            tab.setOnClickListener(v -> open(activity, target));
        }
    }

    static void open(Activity activity, Class<?> target) {
        Intent i = new Intent(activity, target);
        i.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        activity.startActivity(i);
        activity.overridePendingTransition(0, 0);
    }
}
