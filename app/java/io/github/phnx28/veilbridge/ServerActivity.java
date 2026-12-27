package io.github.phnx28.veilbridge;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Single authoritative exit-location picker with virtualized rows, flags, and search. */
public final class ServerActivity extends Activity {
    private Prefs prefs;
    private TextView tvStatus, tvError, tvEmptyTitle, tvEmptyBody;
    private EditText etSearch;
    private LinearLayout errorPanel, emptyPanel;
    private ListView listView;
    private ProgressBar progress;
    private ImageButton refresh;
    private Button btnRetryLocations;
    private JSONArray locations;
    private boolean loading;
    private boolean hasList;
    private String query = "";
    private final List<ServerRow> rows = new ArrayList<>();
    private final List<IndexedLocation> indexed = new ArrayList<>();
    private ServerAdapter adapter;
    private final Handler searchHandler = new Handler(Looper.getMainLooper());
    private final Runnable applyFilter = () -> {
        if (!isFinishing() && !isDestroyed() && !indexed.isEmpty()) {
            showList();
        }
    };

    private static final class IndexedLocation {
        final String code;
        final String flag;
        final String country;
        final String sub;
        final String desc;
        final String name;
        final String hay;
        final boolean ok;

        IndexedLocation(String code, String flag, String country, String sub, String desc,
                        String name, boolean ok) {
            this.code = code;
            this.flag = flag;
            this.country = country;
            this.sub = sub;
            this.desc = desc;
            this.name = name;
            this.ok = ok;
            this.hay = (desc + " " + name + " " + code).toLowerCase(Locale.US);
        }
    }

    private static final class ServerRow {
        final String code;
        final String flag;
        final String country;
        final String subtitle;
        final String rawLabel;
        final String name;
        final boolean ok;
        final boolean selected;

        ServerRow(String code, String flag, String country, String subtitle, String rawLabel,
                  String name, boolean ok, boolean selected) {
            this.code = code;
            this.flag = flag;
            this.country = country;
            this.subtitle = subtitle;
            this.rawLabel = rawLabel;
            this.name = name;
            this.ok = ok;
            this.selected = selected;
        }
    }

    private static final class ViewHolder {
        TextView tvFlag;
        ImageView ivGlobe;
        TextView tvCountry;
        TextView tvCity;
        View node;
        GradientDrawable nodeBg;
    }

    private final class ServerAdapter extends BaseAdapter {
        @Override public int getCount() { return rows.size(); }
        @Override public ServerRow getItem(int position) { return rows.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public boolean areAllItemsEnabled() { return false; }
        @Override public boolean isEnabled(int position) { return rows.get(position).ok; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            ViewHolder vh;
            LinearLayout row;
            if (convertView == null) {
                row = new LinearLayout(ServerActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setBackgroundResource(R.drawable.bg_row_selector);
                row.setForeground(getDrawable(R.drawable.ripple_row));
                row.setPadding(dp(14), dp(12), dp(14), dp(12));
                row.setMinimumHeight(dp(64));

                vh = new ViewHolder();
                LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(dp(36), dp(36));
                flp.setMarginEnd(dp(12));

                vh.tvFlag = new TextView(ServerActivity.this);
                vh.tvFlag.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
                vh.tvFlag.setTypeface(Typeface.DEFAULT);
                vh.tvFlag.setGravity(Gravity.CENTER);
                vh.tvFlag.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                row.addView(vh.tvFlag, flp);

                LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(dp(36), dp(36));
                glp.setMarginEnd(dp(12));
                vh.ivGlobe = new ImageView(ServerActivity.this);
                vh.ivGlobe.setImageResource(R.drawable.ic_globe);
                vh.ivGlobe.setPadding(dp(6), dp(6), dp(6), dp(6));
                vh.ivGlobe.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                row.addView(vh.ivGlobe, glp);

                LinearLayout textCol = new LinearLayout(ServerActivity.this);
                textCol.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                row.addView(textCol, tlp);

                vh.tvCountry = new TextView(ServerActivity.this);
                vh.tvCountry.setTextColor(getColor(R.color.text));
                vh.tvCountry.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
                vh.tvCountry.setTypeface(getResources().getFont(R.font.bevietnampro_semibold));
                vh.tvCountry.setMaxLines(1);
                vh.tvCountry.setEllipsize(TextUtils.TruncateAt.END);
                textCol.addView(vh.tvCountry);

                vh.tvCity = new TextView(ServerActivity.this);
                vh.tvCity.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                vh.tvCity.setTypeface(getResources().getFont(R.font.bevietnampro_regular));
                vh.tvCity.setMaxLines(1);
                vh.tvCity.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                slp.topMargin = dp(2);
                textCol.addView(vh.tvCity, slp);

                vh.node = new View(ServerActivity.this);
                vh.nodeBg = new GradientDrawable();
                vh.nodeBg.setShape(GradientDrawable.OVAL);
                vh.nodeBg.setColor(getColor(R.color.rail_idle));
                vh.node.setBackground(vh.nodeBg);
                LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(dp(18), dp(18));
                nlp.setMarginStart(dp(10));
                row.addView(vh.node, nlp);

                row.setTag(vh);
            } else {
                row = (LinearLayout) convertView;
                vh = (ViewHolder) row.getTag();
            }

            final ServerRow item = getItem(position);
            row.setEnabled(item.ok);
            row.setSelected(item.selected);
            String a11yLabel = item.subtitle.isEmpty() ? item.country : item.country + ", " + item.subtitle;
            row.setContentDescription(a11yLabel + (item.selected ? ", selected" : "") + (item.ok ? "" : ", unavailable"));
            row.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override
                public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setClassName("android.widget.RadioButton");
                    info.setCheckable(true);
                    info.setChecked(item.selected);
                }
            });

            if (!item.flag.isEmpty()) {
                vh.tvFlag.setText(item.flag);
                vh.tvFlag.setVisibility(View.VISIBLE);
                vh.ivGlobe.setVisibility(View.GONE);
            } else {
                vh.tvFlag.setVisibility(View.GONE);
                vh.ivGlobe.setVisibility(View.VISIBLE);
                vh.ivGlobe.setImageTintList(ColorStateList.valueOf(
                        getColor(item.selected ? R.color.accent : R.color.code_ink)));
            }

            vh.tvCountry.setText(item.country);
            vh.tvCountry.setTextColor(getColor(!item.ok ? R.color.text_disabled
                    : item.selected ? R.color.connected : R.color.text));
            if (item.subtitle.isEmpty()) {
                vh.tvCity.setVisibility(View.GONE);
            } else {
                vh.tvCity.setText(item.subtitle);
                vh.tvCity.setTextColor(getColor(item.ok
                        ? (item.selected ? R.color.connected : R.color.text_muted)
                        : R.color.danger_text));
                vh.tvCity.setVisibility(View.VISIBLE);
            }

            if (!item.ok) {
                vh.nodeBg.setColor(getColor(R.color.danger));
            } else if (item.selected) {
                vh.nodeBg.setColor(getColor(R.color.connected_rail));
            } else {
                vh.nodeBg.setColor(getColor(R.color.rail_idle));
            }
            return row;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_servers);
        prefs = new Prefs(this);

        tvStatus = findViewById(R.id.tvServerStatus);
        tvError = findViewById(R.id.tvServerError);
        tvEmptyTitle = findViewById(R.id.tvEmptyTitle);
        tvEmptyBody = findViewById(R.id.tvEmptyBody);
        etSearch = findViewById(R.id.etSearch);
        errorPanel = findViewById(R.id.errorPanel);
        emptyPanel = findViewById(R.id.emptyPanel);
        listView = findViewById(R.id.serverListView);
        progress = findViewById(R.id.progress);
        refresh = findViewById(R.id.btnRefresh);
        btnRetryLocations = findViewById(R.id.btnRetryLocations);

        adapter = new ServerAdapter();
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= rows.size()) return;
            ServerRow item = rows.get(position);
            if (item.ok) pick(item.rawLabel, item.name);
        });

        BottomNav.attach(this, BottomNav.TAB_SERVERS);
        BottomNav.applyEdgeToEdge(this);
        tvStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        refresh.setOnClickListener(v -> load(hasList));
        btnRetryLocations.setOnClickListener(v -> load(false));

        if (savedInstanceState != null) {
            query = savedInstanceState.getString("search_query", "");
            etSearch.setText(query);
        }

        etSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                query = s == null ? "" : s.toString().trim().toLowerCase(Locale.US);
                searchHandler.removeCallbacks(applyFilter);
                searchHandler.postDelayed(applyFilter, 120);
            }
        });

        loadFromCache();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString("search_query", query);
    }

    @Override
    protected void onDestroy() {
        searchHandler.removeCallbacks(applyFilter);
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        BottomNav.attach(this, BottomNav.TAB_SERVERS);
        if (!indexed.isEmpty()) showList();
    }

    private void loadFromCache() {
        JSONArray cached = readCache();
        long age = System.currentTimeMillis() - prefs.locationsAt();
        if (cached != null && cached.length() > 0) {
            locations = cached;
            indexLocations(cached);
            showList();
            tvStatus.setText(summary(cached, age));
            if (age > 24L * 60 * 60 * 1000 && prefs.hasAccount()) load(true);
        } else if (cached != null) {
            locations = cached;
            showEmpty("No locations", "Tap refresh to retry.");
        } else if (!prefs.hasAccount()) {
            showEmpty("Sign in required", "Open Account to sign in before loading locations.");
            tvStatus.setText("Not signed in");
        } else {
            listView.setVisibility(View.GONE);
            tvStatus.setText("Loading server locations…");
            load(false);
        }
    }

    private JSONArray readCache() {
        String raw = prefs.locationsJson();
        if (raw == null || raw.isEmpty()) return null;
        try {
            return new JSONArray(raw);
        } catch (Exception e) {
            return null;
        }
    }

    private String ageLabel(long age) {
        if (age < 60_000) return "just now";
        if (age < 3_600_000) return (age / 60_000) + " min ago";
        if (age < 86_400_000) return (age / 3_600_000) + " h ago";
        return (age / 86_400_000) + " d ago";
    }

    private String summary(JSONArray arr, long age) {
        int ok = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && "OK".equals(o.optString("status", ""))) ok++;
        }
        return ok + "/" + arr.length() + " · " + ageLabel(age);
    }

    private void setBusy(boolean busy, String message) {
        loading = busy;
        progress.setVisibility(busy ? View.VISIBLE : View.GONE);
        refresh.setEnabled(!busy);
        refresh.setAlpha(busy ? 0.5f : 1f);
        if (message != null) tvStatus.setText(message);
    }

    private void load(boolean keepList) {
        if (loading) return;
        if (!prefs.hasAccount()) {
            showEmpty("Sign in required", "Open Account to sign in before loading locations.");
            tvStatus.setText("Not signed in");
            return;
        }
        if (!keepList && !hasList) {
            errorPanel.setVisibility(View.GONE);
            emptyPanel.setVisibility(View.GONE);
            listView.setVisibility(View.GONE);
        }
        setBusy(true, keepList ? "Refreshing locations…" : "Loading server locations…");
        KeepAliveService.start(this, "Loading server locations…");
        TunnelManager.get().listLocations(this, new TunnelManager.LocationsListener() {
            @Override
            public void onProgress(String message) {
                if (!isFinishing() && !isDestroyed() && !hasList) tvStatus.setText(message);
            }

            @Override
            public void onDone(boolean ok, String message, JSONArray arr) {
                if (isFinishing() || isDestroyed()) return;
                setBusy(false, null);
                if (ok && arr != null) {
                    locations = arr;
                    errorPanel.setVisibility(View.GONE);
                    if (arr.length() == 0) {
                        indexed.clear();
                        showEmpty("No locations", "Tap refresh to retry.");
                    } else {
                        indexLocations(arr);
                        showList();
                    }
                    tvStatus.setText(summary(arr, 0));
                } else {
                    showError(message);
                }
            }
        });
    }

    private void showEmpty(String title, String body) {
        hasList = false;
        rows.clear();
        adapter.notifyDataSetChanged();
        tvEmptyTitle.setText(title);
        tvEmptyBody.setText(body);
        emptyPanel.setVisibility(View.VISIBLE);
        errorPanel.setVisibility(View.GONE);
        listView.setVisibility(View.GONE);
    }

    private void showError(String message) {
        errorPanel.setVisibility(View.VISIBLE);
        String detail = ConnectionText.compactDetail(message == null ? "" : message);
        if (detail.startsWith("Failed:")) detail = detail.substring(7).trim();
        tvError.setText((hasList ? "Cached list · " : "") + detail);
        if (!hasList) {
            emptyPanel.setVisibility(View.GONE);
            listView.setVisibility(View.GONE);
            tvStatus.setText("Locations unavailable");
        } else {
            tvStatus.setText(summary(locations, System.currentTimeMillis() - prefs.locationsAt()) + " · refresh failed");
        }
    }

    private void indexLocations(JSONArray arr) {
        indexed.clear();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject l = arr.optJSONObject(i);
            if (l == null) continue;
            String name = l.optString("name", "");
            String desc = l.optString("description", name);
            String status = l.optString("status", "");
            String[] split = Modes.splitLocation(desc);
            // Flags resolve from the real description; a bare name only matches exact countries or ISO codes.
            String code = Modes.countryCode(name, l.optString("description", ""), split);
            String country = split[0];
            String city = split[1];
            boolean ok = "OK".equals(status);
            String note = ok ? "" : status.toLowerCase(Locale.US);
            String sub = note.isEmpty() ? city : (city.isEmpty() ? note : city + " · " + note);
            indexed.add(new IndexedLocation(code, Modes.countryFlag(code), country, sub, desc, name, ok));
        }
    }

    private void showList() {
        hasList = true;
        emptyPanel.setVisibility(View.GONE);
        errorPanel.setVisibility(View.GONE);
        listView.setVisibility(View.VISIBLE);

        String current = prefs.location();
        rows.clear();
        int selectedIndex = -1;

        if (query.isEmpty() || "automatic".contains(query) || "best".contains(query) || "auto".contains(query)) {
            boolean sel = current.isEmpty();
            if (sel) selectedIndex = rows.size();
            rows.add(new ServerRow("AUTO", "", "Automatic", "", "Automatic", "", true, sel));
        }

        for (IndexedLocation loc : indexed) {
            if (!query.isEmpty() && !loc.hay.contains(query)) continue;
            boolean sel = loc.name.equals(current);
            if (sel) selectedIndex = rows.size();
            rows.add(new ServerRow(loc.code, loc.flag, loc.country, loc.sub, loc.desc, loc.name, loc.ok, sel));
        }

        adapter.notifyDataSetChanged();

        if (rows.isEmpty()) {
            emptyPanel.setVisibility(View.VISIBLE);
            tvEmptyTitle.setText("No matches");
            tvEmptyBody.setText("\"" + query + "\"");
        } else if (query.isEmpty() && selectedIndex >= 0) {
            final int pos = selectedIndex;
            listView.post(() -> {
                if (isFinishing() || isDestroyed() || pos >= rows.size()) return;
                int h = listView.getHeight();
                int offset = h > 0 ? Math.max(0, (h - dp(64)) / 2) : 0;
                listView.setSelectionFromTop(pos, offset);
            });
        } else {
            listView.setSelection(0);
        }
    }

    private void pick(String desc, String name) {
        if (name.isEmpty()) {
            prefs.setLocation("", "Automatic");
            Toast.makeText(this, "Exit: Automatic", Toast.LENGTH_SHORT).show();
        } else {
            prefs.setLocation(name, desc);
            Toast.makeText(this, "Exit: " + desc, Toast.LENGTH_SHORT).show();
        }
        BottomNav.open(this, MainActivity.class);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
