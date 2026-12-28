package android.content;
import android.content.pm.ApplicationInfo;
import java.io.File;
import java.util.*;
public class Context {
    public static final int MODE_PRIVATE = 0;
    public static final String CONNECTIVITY_SERVICE = "connectivity";
    public final Map<String, Map<String, Object>> stores = new HashMap<>();
    public String filesDir = "/tmp/veilbridge-test-files";
    public String packageName = "io.github.phnx28.veilbridge";
    public android.content.pm.PackageManager packageManager = new android.content.pm.PackageManager();
    public String getPackageName() { return packageName; }
    public android.content.pm.PackageManager getPackageManager() { return packageManager; }
    public Object getSystemService(String name) { return null; }
    public File getFilesDir() { File f = new File(filesDir); f.mkdirs(); return f; }
    public File getCacheDir() { File f = new File(filesDir + "-cache"); f.mkdirs(); return f; }
    public ApplicationInfo getApplicationInfo() { ApplicationInfo a = new ApplicationInfo(); a.nativeLibraryDir = filesDir + "/native"; return a; }
    public Context getApplicationContext() { return this; }
    public android.content.res.AssetManager getAssets() { return new android.content.res.AssetManager(); }
    public boolean deleteSharedPreferences(String n) { stores.remove(n); return true; }
    public SharedPreferences getSharedPreferences(String name, int mode) {
        final Map<String, Object> m = stores.computeIfAbsent(name, k -> new HashMap<String, Object>());
        return new SharedPreferences() {
            public String getString(String k, String d) { Object v = m.get(k); return v instanceof String ? (String) v : d; }
            public long getLong(String k, long d) { Object v = m.get(k); return v instanceof Long ? (Long) v : d; }
            public boolean getBoolean(String k, boolean d) { Object v = m.get(k); return v instanceof Boolean ? (Boolean) v : d; }
            @SuppressWarnings("unchecked")
            public Set<String> getStringSet(String k, Set<String> d) { Object v = m.get(k); return v instanceof Set ? (Set<String>) v : d; }
            public Editor edit() { return new Editor() {
                final Map<String, Object> put = new HashMap<>(); final Set<String> rem = new HashSet<>(); boolean clr;
                public Editor putString(String k, String v) { put.put(k, v); return this; }
                public Editor putLong(String k, long v) { put.put(k, v); return this; }
                public Editor putBoolean(String k, boolean v) { put.put(k, v); return this; }
                public Editor putStringSet(String k, Set<String> v) { put.put(k, v == null ? null : new HashSet<>(v)); return this; }
                public Editor remove(String k) { rem.add(k); return this; }
                public Editor clear() { clr = true; return this; }
                public void apply() { if (clr) m.clear(); for (String k : rem) m.remove(k); m.putAll(put); }
            }; }
        };
    }
}
