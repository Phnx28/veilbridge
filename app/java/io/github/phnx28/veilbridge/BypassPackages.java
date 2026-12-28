package io.github.phnx28.veilbridge;

import android.content.Context;
import android.content.pm.PackageManager;

import java.util.HashSet;
import java.util.Set;

/** Filters and prunes uninstalled packages from the saved VPN bypass list. */
final class BypassPackages {
    private static final String TAG = "HssBypass";

    static final class PruneResult {
        final Set<String> keep;
        final Set<String> removed;

        PruneResult(Set<String> keep, Set<String> removed) {
            this.keep = keep;
            this.removed = removed;
        }
    }

    private BypassPackages() {}

    /** Pure helper: keeps only non-empty, non-self packages present in {@code installed}. */
    static PruneResult pruneMissing(Set<String> saved, Set<String> installed, String selfPkg) {
        Set<String> keep = new HashSet<>();
        Set<String> removed = new HashSet<>();
        if (saved == null || saved.isEmpty()) return new PruneResult(keep, removed);
        for (String pkg : saved) {
            if (pkg == null || pkg.isEmpty() || pkg.equals(selfPkg)) {
                if (pkg != null && !pkg.isEmpty()) removed.add(pkg);
                continue;
            }
            if (installed != null && installed.contains(pkg)) {
                keep.add(pkg);
            } else {
                removed.add(pkg);
            }
        }
        return new PruneResult(keep, removed);
    }

    /** Checks each saved bypassed package against PackageManager and persists the cleaned set. */
    static Set<String> pruneUninstalled(Context ctx, Prefs prefs) {
        Set<String> saved = prefs.bypassApps();
        if (saved.isEmpty()) return saved;
        PackageManager pm = ctx.getPackageManager();
        String self = ctx.getPackageName();
        Set<String> installed = new HashSet<>();
        for (String pkg : saved) {
            if (pkg == null || pkg.isEmpty() || pkg.equals(self)) continue;
            try {
                pm.getApplicationInfo(pkg, 0);
                installed.add(pkg);
            } catch (PackageManager.NameNotFoundException ignored) {
                // App was uninstalled; pruned below.
            } catch (Throwable e) {
                Logx.w(TAG, "package lookup failed for " + pkg + ": " + e.getMessage());
            }
        }
        PruneResult res = pruneMissing(saved, installed, self);
        if (!res.removed.isEmpty()) {
            prefs.setBypassApps(res.keep);
            Logx.i(TAG, "pruned " + res.removed.size() + " missing bypassed app(s)");
        }
        return res.keep;
    }
}
