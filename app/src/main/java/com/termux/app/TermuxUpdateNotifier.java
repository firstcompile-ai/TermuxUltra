package com.termux.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;

import com.termux.BuildConfig;
import com.termux.R;
import com.termux.shared.logger.Logger;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Silent background release checker for Termux Ultra.
 * Preserves the exact 1:1 Termux UI (no popups, no extra drawer buttons) and
 * only posts a standard Android notification when a newer GitHub Release exists.
 * Users can update interactively inside the terminal using `ultra-update` ([Y/n]).
 */
final class TermuxUpdateNotifier {

    private static final String LOG_TAG = "TermuxUpdateNotifier";
    private static final String RELEASES_API_URL = "https://api.github.com/repos/firstcompile-ai/TermuxUltra/releases/latest";
    private static final String PREFS_NAME = "termux_ultra_update_prefs";
    private static final String KEY_LAST_CHECK_MS = "last_check_ms";
    private static final String KEY_NOTIFIED_TAG = "last_notified_tag";
    private static final String CHANNEL_ID = "termux_ultra_updates";
    private static final int NOTIFICATION_ID = 7331;
    private static final long CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L; // 24 hours

    private TermuxUpdateNotifier() {}

    static void checkInBackground(final Context context) {
        final Context appContext = context.getApplicationContext();
        final SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        final long now = System.currentTimeMillis();
        final long lastCheck = prefs.getLong(KEY_LAST_CHECK_MS, 0L);
        if (now - lastCheck < CHECK_INTERVAL_MS) {
            return;
        }
        prefs.edit().putLong(KEY_LAST_CHECK_MS, now).apply();

        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(RELEASES_API_URL);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("User-Agent", "TermuxUltra/" + BuildConfig.VERSION_NAME);

                int code = conn.getResponseCode();
                if (code != HttpURLConnection.HTTP_OK) {
                    Logger.logDebug(LOG_TAG, "Release check HTTP " + code);
                    return;
                }

                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream()))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        sb.append(line);
                    }
                }

                JSONObject json = new JSONObject(sb.toString());
                String tagName = json.optString("tag_name", "").trim();
                String htmlUrl = json.optString("html_url", "https://github.com/firstcompile-ai/TermuxUltra/releases").trim();
                if (tagName.isEmpty()) return;

                String latestVersion = tagName.startsWith("v") || tagName.startsWith("V") ? tagName.substring(1) : tagName;
                if (!isNewerVersion(latestVersion, BuildConfig.VERSION_NAME)) {
                    return;
                }

                if (tagName.equals(prefs.getString(KEY_NOTIFIED_TAG, ""))) {
                    return;
                }

                String downloadUrl = htmlUrl;
                JSONArray assets = json.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject asset = assets.optJSONObject(i);
                        if (asset == null) continue;
                        String name = asset.optString("name", "");
                        String browserUrl = asset.optString("browser_download_url", "");
                        if (name.endsWith(".apk") && !browserUrl.isEmpty()) {
                            if (name.contains("release-signed")) {
                                downloadUrl = browserUrl;
                                break;
                            }
                            if (downloadUrl.equals(htmlUrl)) downloadUrl = browserUrl;
                        }
                    }
                }

                postUpdateNotification(appContext, tagName, downloadUrl);
                prefs.edit().putString(KEY_NOTIFIED_TAG, tagName).apply();
            } catch (Exception e) {
                Logger.logDebug(LOG_TAG, "Update check skipped: " + e.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }, "TermuxUltraUpdateCheck").start();
    }

    private static boolean isNewerVersion(String remote, String local) {
        int[] r = parseSemver(remote);
        int[] l = parseSemver(local);
        for (int i = 0; i < 3; i++) {
            if (r[i] != l[i]) return r[i] > l[i];
        }
        return false;
    }

    private static int[] parseSemver(String v) {
        int[] out = new int[]{0, 0, 0};
        if (v == null) return out;
        String clean = v.split("[-+]")[0];
        String[] parts = clean.split("\\.");
        for (int i = 0; i < Math.min(3, parts.length); i++) {
            try {
                out[i] = Integer.parseInt(parts[i].trim());
            } catch (NumberFormatException ignored) {}
        }
        return out;
    }

    private static void postUpdateNotification(Context context, String tagName, String targetUrl) {
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "Termux Ultra Updates",
                NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("Notifications when a new Termux Ultra release is available on GitHub");
            nm.createNotificationChannel(channel);
        }

        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pendingIntent = PendingIntent.getActivity(context, 0, intent, flags);

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
            ? new Notification.Builder(context, CHANNEL_ID)
            : new Notification.Builder(context);

        builder.setSmallIcon(R.drawable.ic_service_notification)
            .setContentTitle("Termux Ultra update available (" + tagName + ")")
            .setContentText("Run `ultra-update` in terminal or tap to download")
            .setContentIntent(pendingIntent)
            .setAutoCancel(true);

        nm.notify(NOTIFICATION_ID, builder.build());
    }
}
