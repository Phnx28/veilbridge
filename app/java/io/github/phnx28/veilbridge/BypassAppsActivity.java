package io.github.phnx28.veilbridge;

import android.app.Activity;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Lets users select installed user and system apps that bypass the VPN tunnel. */
public final class BypassAppsActivity extends Activity {
    private Prefs prefs;
    private Set<String> selected;
    private final List<AppEntry> allApps = new ArrayList<>();
    private final List<AppEntry> visibleApps = new ArrayList<>();
    private AppAdapter adapter;
    private EditText etSearch;
    private CheckBox cbShowSystem;
    private TextView tvCount;
    private ProgressBar progress;
    private ListView listView;
    private String query = "";
    private boolean showSystem;

    private static final class AppEntry {
        final String pkg;
        final String label;
        final String lower;
        final boolean isSystem;
        Drawable icon;

        AppEntry(String pkg, String label, boolean isSystem) {
            this.pkg = pkg;
            this.label = label;
            this.lower = (label + " " + pkg).toLowerCase(Locale.US);
            this.isSystem = isSystem;
        }
    }

    private static final class ViewHolder {
        ImageView icon;
        TextView name;
        TextView pkg;
        CheckBox cb;
    }

    private final class AppAdapter extends BaseAdapter {
        @Override public int getCount() { return visibleApps.size(); }
        @Override public AppEntry getItem(int pos) { return visibleApps.get(pos); }
        @Override public long getItemId(int pos) { return pos; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            ViewHolder vh;
            LinearLayout row;
            if (convertView == null) {
                row = new LinearLayout(BypassAppsActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setBackgroundResource(R.drawable.bg_row_selector);
                row.setPadding(dp(12), dp(10), dp(10), dp(10));
                row.setMinimumHeight(dp(60));

                vh = new ViewHolder();
                vh.icon = new ImageView(BypassAppsActivity.this);
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(36), dp(36));
                ilp.setMarginEnd(dp(12));
                row.addView(vh.icon, ilp);

                LinearLayout col = new LinearLayout(BypassAppsActivity.this);
                col.setOrientation(LinearLayout.VERTICAL);
                row.addView(col, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

                vh.name = new TextView(BypassAppsActivity.this);
                vh.name.setTextColor(getColor(R.color.text));
                vh.name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                vh.name.setTypeface(getResources().getFont(R.font.bevietnampro_medium));
                vh.name.setMaxLines(1);
                vh.name.setEllipsize(TextUtils.TruncateAt.END);
                col.addView(vh.name);

                vh.pkg = new TextView(BypassAppsActivity.this);
                vh.pkg.setTextColor(getColor(R.color.text_muted));
                vh.pkg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                vh.pkg.setMaxLines(1);
                vh.pkg.setEllipsize(TextUtils.TruncateAt.END);
                col.addView(vh.pkg);

                vh.cb = new CheckBox(BypassAppsActivity.this);
                vh.cb.setButtonTintList(android.content.res.ColorStateList.valueOf(getColor(R.color.accent)));
                vh.cb.setClickable(false);
                vh.cb.setFocusable(false);
                row.addView(vh.cb);

                row.setTag(vh);
            } else {
                row = (LinearLayout) convertView;
                vh = (ViewHolder) row.getTag();
            }

            AppEntry item = getItem(position);
            boolean checked = selected.contains(item.pkg);
            vh.name.setText(item.isSystem ? item.label + " (system)" : item.label);
            vh.pkg.setText(item.pkg);
            vh.cb.setChecked(checked);
            row.setSelected(checked);
            if (item.icon == null) {
                try { item.icon = getPackageManager().getApplicationIcon(item.pkg); }
                catch (Exception ignored) {}
            }
            if (item.icon != null) vh.icon.setImageDrawable(item.icon);
            else vh.icon.setImageResource(R.drawable.ic_shield);
            return row;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_bypass_apps);
        BottomNav.applyEdgeToEdge(this);

        prefs = new Prefs(this);
        selected = prefs.bypassApps();

        etSearch = findViewById(R.id.etSearchApps);
        cbShowSystem = findViewById(R.id.cbShowSystem);
        tvCount = findViewById(R.id.tvBypassCount);
        progress = findViewById(R.id.progressApps);
        listView = findViewById(R.id.appsListView);

        findViewById(R.id.btnBack).setOnClickListener(v -> finish());

        if (savedInstanceState != null) {
            query = savedInstanceState.getString("search_query", "");
            showSystem = savedInstanceState.getBoolean("show_system", false);
            etSearch.setText(query);
            cbShowSystem.setChecked(showSystem);
        }

        adapter = new AppAdapter();
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((parent, view, pos, id) -> {
            if (pos < 0 || pos >= visibleApps.size()) return;
            AppEntry item = visibleApps.get(pos);
            if (selected.contains(item.pkg)) selected.remove(item.pkg);
            else selected.add(item.pkg);
            prefs.setBypassApps(selected);
            updateCount();
            adapter.notifyDataSetChanged();
        });

        cbShowSystem.setOnCheckedChangeListener((btn, isChecked) -> {
            showSystem = isChecked;
            applyFilter();
        });

        etSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                query = s == null ? "" : s.toString().trim().toLowerCase(Locale.US);
                applyFilter();
            }
        });

        updateCount();
        loadApps();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString("search_query", query);
        outState.putBoolean("show_system", showSystem);
    }

    private void updateCount() {
        int n = selected.size();
        tvCount.setText(n == 1 ? "1 bypassed" : n + " bypassed");
    }

    private void loadApps() {
        final String self = getPackageName();
        new Thread(() -> {
            PackageManager pm = getPackageManager();
            List<ApplicationInfo> installed = pm.getInstalledApplications(0);
            List<AppEntry> loaded = new ArrayList<>();
            Set<String> installedPkgs = new HashSet<>();
            for (ApplicationInfo ai : installed) {
                if (ai == null || self.equals(ai.packageName)) continue;
                installedPkgs.add(ai.packageName);
                boolean sys = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                CharSequence cs = pm.getApplicationLabel(ai);
                String label = cs == null ? ai.packageName : cs.toString().trim();
                if (label.isEmpty()) label = ai.packageName;
                loaded.add(new AppEntry(ai.packageName, label, sys));
            }
            BypassPackages.PruneResult pruned = BypassPackages.pruneMissing(prefs.bypassApps(), installedPkgs, self);
            loaded.sort(Comparator.comparing((AppEntry a) -> a.label.toLowerCase(Locale.US)));
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (!pruned.removed.isEmpty()) {
                    selected.clear();
                    selected.addAll(pruned.keep);
                    prefs.setBypassApps(selected);
                    updateCount();
                }
                allApps.clear();
                allApps.addAll(loaded);
                progress.setVisibility(View.GONE);
                listView.setVisibility(View.VISIBLE);
                applyFilter();
            });
        }, "load-bypass-apps").start();
    }

    private void applyFilter() {
        visibleApps.clear();
        for (AppEntry a : allApps) {
            boolean isSel = selected.contains(a.pkg);
            if (!showSystem && a.isSystem && !isSel) continue;
            if (!query.isEmpty() && !a.lower.contains(query)) continue;
            visibleApps.add(a);
        }
        visibleApps.sort((a, b) -> {
            boolean sa = selected.contains(a.pkg);
            boolean sb = selected.contains(b.pkg);
            if (sa != sb) return sa ? -1 : 1;
            return a.label.toLowerCase(Locale.US).compareTo(b.label.toLowerCase(Locale.US));
        });
        adapter.notifyDataSetChanged();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
