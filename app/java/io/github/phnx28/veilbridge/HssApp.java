package io.github.phnx28.veilbridge;

import android.app.Application;

/** Initializes the file logger early. */
public final class HssApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        Logx.init(this);
        Prefs p = new Prefs(this); p.migrateCurated(this);
        Thread mig = new Thread(p::migrateSecrets, "prefs-migrate");
        mig.setDaemon(true);
        mig.start();
        Logx.i("HssApp", "started " + getPackageName());
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try { Logx.e("HssCrash", "uncaught in thread " + t.getName(), e); } catch (Throwable ignored) {}
            if (prev != null) prev.uncaughtException(t, e);
        });
    }
}
