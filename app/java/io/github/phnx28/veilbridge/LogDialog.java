package io.github.phnx28.veilbridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.widget.Toast;

/** Diagnostics dialog with confirmation before putting redacted logs on clipboard. */
final class LogDialog {
    private LogDialog() {}

    static void show(final Activity activity, final String title) {
        final Context app = activity.getApplicationContext();
        Thread t = new Thread(() -> {
            final String text = Logx.tailFriendly(app, 200);
            activity.runOnUiThread(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                new AlertDialog.Builder(activity)
                        .setTitle(title)
                        .setMessage(text)
                        .setPositiveButton("Close", null)
                        .setNeutralButton("Copy", (d, w) -> confirmCopy(activity, text))
                        .show();
            });
        }, "log-tail");
        t.setDaemon(true);
        t.start();
    }

    private static void confirmCopy(final Activity activity, final String text) {
        new AlertDialog.Builder(activity)
                .setTitle("Copy log?")
                .setMessage("Personal info (IPs, emails, tokens) is hidden. Copy to clipboard?")
                .setPositiveButton("Copy", (d, w) -> {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("veilbridge-log", text));
                        Toast.makeText(activity, "Log copied to clipboard", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }
}
