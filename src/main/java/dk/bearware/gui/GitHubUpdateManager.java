package dk.bearware.gui;

import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.AsyncTask;
import android.os.Build;
import android.preference.PreferenceManager;
import android.util.Log;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import dk.bearware.data.Preferences;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonArray;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

public class GitHubUpdateManager {
    private static final String TAG = "GitHubUpdateManager";
    // List endpoint, not /releases/latest: the latest endpoint never returns
    // prereleases, so alpha builds would be invisible to the updater.
    private static final String REPO_URL = "https://api.github.com/repos/JoaoDEVWHADS/TeamTalkPlus/releases?per_page=100";
    // Builds carry the channel identifier at the end of the version/tag:
    // alpha builds end in "-alpha" (e.g. v20261216.092327-alpha) and
    // official/stable builds end in "-stable" (e.g. v20261216.092327-stable).
    // Older official releases have no suffix and are still recognized.
    static final String ALPHA_SUFFIX = "-alpha";
    static final String STABLE_SUFFIX = "-stable";
    public static final int REQUEST_INSTALL_UNKNOWN_SOURCES = 10001;
    private final android.app.Activity activity;
    private static final String PREF_PENDING_APK = "pending_update_apk";
    private static final String PREF_PENDING_TAG = "pending_update_tag";
    private File pendingApkFile;

    public GitHubUpdateManager(android.app.Activity activity) {
        this.activity = activity;
    }

    public void checkForUpdates() {
        android.content.SharedPreferences prefs =
                PreferenceManager.getDefaultSharedPreferences(activity);
        boolean autoCheck = prefs.getBoolean(Preferences.PREF_UPDATE_AUTO_CHECK, true);
        if (!autoCheck) {
            Log.d(TAG, "Automatic update check is disabled in preferences");
            return;
        }
        boolean includeAlpha = prefs.getBoolean(Preferences.PREF_UPDATE_ALPHA_CHECK, false);
        new CheckUpdateTask(includeAlpha).execute();
    }

    static boolean isAlphaTag(String tagName) {
        return tagName != null && tagName.trim().toLowerCase().endsWith(ALPHA_SUFFIX);
    }

    // The channel identifier does not change the version number itself.
    private static String stripChannelSuffix(String value) {
        String lower = value.toLowerCase();
        if (lower.endsWith(ALPHA_SUFFIX)) {
            return value.substring(0, value.length() - ALPHA_SUFFIX.length());
        }
        if (lower.endsWith(STABLE_SUFFIX)) {
            return value.substring(0, value.length() - STABLE_SUFFIX.length());
        }
        return value;
    }

    private class CheckUpdateTask extends AsyncTask<Void, Void, UpdateInfo> {
        private final boolean includeAlpha;

        CheckUpdateTask(boolean includeAlpha) {
            this.includeAlpha = includeAlpha;
        }

        @Override
        protected UpdateInfo doInBackground(Void... voids) {
            try {
                URL url = new URL(REPO_URL);
                HttpURLConnection connection = (HttpURLConnection) url.openConnection();
                connection.setRequestMethod("GET");
                connection.setRequestProperty("User-Agent", "TeamTalk-Android-Updater");
                connection.setConnectTimeout(5000);
                connection.setReadTimeout(5000);

                int responseCode = connection.getResponseCode();
                Log.d(TAG, "GitHub API Response Code: " + responseCode);
                if (responseCode == 200) {
                    InputStream in = new BufferedInputStream(connection.getInputStream());
                    String response = dk.bearware.gui.Utils.readInputStream(in);
                    connection.disconnect();

                    Gson gson = new Gson();
                    JsonArray releases = gson.fromJson(response, JsonArray.class);
                    UpdateInfo best = null;

                    for (int r = 0; r < releases.size(); r++) {
                        JsonObject release = releases.get(r).getAsJsonObject();
                        if (release.has("draft") && release.get("draft").getAsBoolean()) {
                            continue;
                        }
                        String tagName = release.get("tag_name").getAsString();
                        boolean alpha = isAlphaTag(tagName);
                        boolean prerelease = release.has("prerelease")
                                && release.get("prerelease").getAsBoolean();
                        // Official means no alpha identifier and not a prerelease.
                        // Alpha is only considered when the user opted in.
                        if (alpha || prerelease) {
                            if (!includeAlpha || !alpha) {
                                continue;
                            }
                        }

                        String downloadUrl = null;
                        JsonArray assets = release.getAsJsonArray("assets");
                        for (int i = 0; i < assets.size(); i++) {
                            JsonObject asset = assets.get(i).getAsJsonObject();
                            if (asset.get("name").getAsString().endsWith(".apk")) {
                                downloadUrl = asset.get("browser_download_url").getAsString();
                                break;
                            }
                        }
                        if (downloadUrl == null) {
                            continue;
                        }
                        if (best == null || compareVersions(tagName, best.tagName) > 0) {
                            best = new UpdateInfo(tagName, downloadUrl, alpha);
                        }
                    }

                    return best;
                }
            } catch (Exception e) {
                Log.e(TAG, "Error checking for updates", e);
            }
            return null;
        }

        @Override
        protected void onPostExecute(UpdateInfo updateInfo) {
            String pendingTag = activity.getSharedPreferences(TAG, Context.MODE_PRIVATE).getString(PREF_PENDING_TAG, "");
            String pendingPath = activity.getSharedPreferences(TAG, Context.MODE_PRIVATE).getString(PREF_PENDING_APK, "");

            if (updateInfo != null && isNewerVersion(updateInfo.tagName)) {
                if (updateInfo.tagName.equals(pendingTag) && !pendingPath.isEmpty()) {
                    File file = new File(pendingPath);
                    if (file.exists()) {
                        pendingApkFile = file;
                        showUpdateDialog(updateInfo);
                        return;
                    }
                }
                showUpdateDialog(updateInfo);
            } else {
                clearPendingUpdate();
            }
        }
    }

    private boolean isNewerVersion(String latestVersion) {
        try {
            PackageInfo pInfo = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
            String currentVersion = pInfo.versionName;
            
            // Basic comparison: strip 'v' prefix if present
            String latest = latestVersion.startsWith("v") ? latestVersion.substring(1) : latestVersion;
            String current = currentVersion.startsWith("v") ? currentVersion.substring(1) : currentVersion;

            return compareVersions(latest, current) > 0;
        } catch (PackageManager.NameNotFoundException e) {
            Log.e(TAG, "Package name not found", e);
        }
        return false;
    }

    private int compareVersions(String v1, String v2) {
        String timestamp1 = normalizeTimestampVersion(v1);
        String timestamp2 = normalizeTimestampVersion(v2);

        // Both supported release formats are converted to yyyyMMddHHmmss.
        // This keeps old and new tags comparable with each other.
        if (timestamp1 != null && timestamp2 != null) {
            // yyyy-MM-dd.HHmm has minute precision only. If one side is that old
            // format and both timestamps fall in the same minute, their ordering is
            // unknowable; treat them as equal rather than incorrectly downgrading or
            // repeatedly prompting. New pretty versions should use HHmmss.
            boolean minute1 = isMinutePrecisionVersion(v1);
            boolean minute2 = isMinutePrecisionVersion(v2);
            if ((minute1 || minute2) && timestamp1.substring(0, 12).equals(timestamp2.substring(0, 12))) {
                return 0;
            }
            return timestamp1.compareTo(timestamp2);
        }

        // Preserve the previous generic comparison as a fallback for unexpected tags.
        String[] vals1 = v1.split("\\.");
        String[] vals2 = v2.split("\\.");
        int i = 0;
        while (i < vals1.length && i < vals2.length && vals1[i].equals(vals2[i])) {
            i++;
        }
        if (i < vals1.length && i < vals2.length) {
            try {
                int diff = Integer.valueOf(vals1[i]).compareTo(Integer.valueOf(vals2[i]));
                return Integer.signum(diff);
            } catch (NumberFormatException e) {
                return v1.compareTo(v2);
            }
        }
        return Integer.signum(vals1.length - vals2.length);
    }

    private String normalizeTimestampVersion(String version) {
        if (version == null) {
            return null;
        }

        String value = version.trim();
        if (value.startsWith("v")) {
            value = value.substring(1);
        }
        value = stripChannelSuffix(value);

        // Current/legacy format: yyyyMMdd.HHmmss (example: 20260908.123456)
        if (value.matches("\\d{8}\\.\\d{6}")) {
            return value.substring(0, 8) + value.substring(9);
        }

        // Pretty format with full precision: yyyy-MM-dd.HHmmss (example: 2026-09-08.123456)
        if (value.matches("\\d{4}-\\d{2}-\\d{2}\\.\\d{6}")) {
            return value.substring(0, 4)
                    + value.substring(5, 7)
                    + value.substring(8, 10)
                    + value.substring(11, 17);
        }

        // Alternate format previously used: yyyy-MM-dd.HHmm (example: 2026-09-08.1234)
        if (value.matches("\\d{4}-\\d{2}-\\d{2}\\.\\d{4}")) {
            return value.substring(0, 4)
                    + value.substring(5, 7)
                    + value.substring(8, 10)
                    + value.substring(11, 15)
                    + "00";
        }

        return null;
    }

    private boolean isMinutePrecisionVersion(String version) {
        if (version == null) return false;
        String value = version.trim();
        if (value.startsWith("v")) value = value.substring(1);
        value = stripChannelSuffix(value);
        return value.matches("\\d{4}-\\d{2}-\\d{2}\\.\\d{4}");
    }

    private void showUpdateDialog(final UpdateInfo updateInfo) {
        new AlertDialog.Builder(activity)
                .setTitle(dk.bearware.gui.R.string.update_available_title)
                .setMessage(activity.getString(dk.bearware.gui.R.string.update_available_msg, updateInfo.tagName))
                .setPositiveButton(android.R.string.yes, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        if (pendingApkFile != null && pendingApkFile.exists()) {
                            installApk(pendingApkFile);
                        } else {
                            downloadAndInstall(updateInfo.downloadUrl, updateInfo.tagName);
                        }
                    }
                })
                .setNegativeButton(android.R.string.no, null)
                .show();
    }

    private void downloadAndInstall(String url, String tagName) {
        new DownloadTask(activity, tagName).execute(url);
    }

    private static class UpdateInfo {
        String tagName;
        String downloadUrl;
        boolean alpha;

        UpdateInfo(String tagName, String downloadUrl, boolean alpha) {
            this.tagName = tagName;
            this.downloadUrl = downloadUrl;
            this.alpha = alpha;
        }
    }

    private class DownloadTask extends AsyncTask<String, Integer, File> {
        private final Context context;
        private final String tagName;
        private ProgressDialog progressDialog;

        DownloadTask(Context context, String tagName) {
            this.context = context;
            this.tagName = tagName;
        }

        @Override
        protected void onPreExecute() {
            progressDialog = new ProgressDialog(context);
            progressDialog.setMessage(context.getString(dk.bearware.gui.R.string.update_downloading));
            progressDialog.setIndeterminate(false);
            progressDialog.setMax(100);
            progressDialog.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
            progressDialog.setCancelable(false);
            progressDialog.show();
        }

        @Override
        protected File doInBackground(String... urls) {
            try {
                URL url = new URL(urls[0]);
                HttpURLConnection connection = (HttpURLConnection) url.openConnection();
                connection.setRequestProperty("User-Agent", "TeamTalk-Android-Updater");
                connection.setConnectTimeout(15000);
                connection.setReadTimeout(30000);
                connection.setInstanceFollowRedirects(true);
                connection.connect();

                int responseCode = connection.getResponseCode();
                if (responseCode < 200 || responseCode >= 300) {
                    Log.e(TAG, "Update download failed with HTTP " + responseCode);
                    connection.disconnect();
                    return null;
                }

                long fileLength = connection.getContentLength();
                if (fileLength <= 0)
                    publishProgress(-1);

                File cacheDir = context.getExternalCacheDir();
                if (cacheDir == null)
                    cacheDir = context.getCacheDir();
                File apkFile = new File(cacheDir, "update.apk");
                try (InputStream input = new BufferedInputStream(connection.getInputStream());
                     FileOutputStream output = new FileOutputStream(apkFile)) {
                    byte[] data = new byte[8192];
                    long total = 0;
                    int count;
                    while ((count = input.read(data)) != -1) {
                        total += count;
                        if (fileLength > 0)
                            publishProgress((int) Math.min(100, total * 100 / fileLength));
                        output.write(data, 0, count);
                    }
                    output.flush();
                } finally {
                    connection.disconnect();
                }

                return apkFile;
            } catch (Exception e) {
                Log.e(TAG, "Download error", e);
                return null;
            }
        }

        @Override
        protected void onProgressUpdate(Integer... progress) {
            if (progress[0] < 0) {
                progressDialog.setIndeterminate(true);
            } else {
                if (progressDialog.isIndeterminate())
                    progressDialog.setIndeterminate(false);
                progressDialog.setProgress(progress[0]);
            }
        }

        @Override
        protected void onPostExecute(File apkFile) {
            progressDialog.dismiss();
            if (apkFile != null) {
                pendingApkFile = apkFile;
                activity.getSharedPreferences(TAG, Context.MODE_PRIVATE).edit()
                        .putString(PREF_PENDING_APK, apkFile.getAbsolutePath())
                        .putString(PREF_PENDING_TAG, tagName)
                        .apply();
                installApk(apkFile);
            } else {
                Toast.makeText(activity, dk.bearware.gui.R.string.update_error, Toast.LENGTH_SHORT).show();
            }
        }
    }

    public void resumeInstallation() {
        if (pendingApkFile != null) {
            installApk(pendingApkFile);
        } else {
            String pendingPath = activity.getSharedPreferences(TAG, Context.MODE_PRIVATE).getString(PREF_PENDING_APK, "");
            if (!pendingPath.isEmpty()) {
                File file = new File(pendingPath);
                if (file.exists()) {
                    pendingApkFile = file;
                    installApk(file);
                }
            }
        }
    }

    private void installApk(File apkFile) {
        if (!apkFile.exists()) return;

        Intent intent = new Intent(Intent.ACTION_VIEW);
        Uri apkUri;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            apkUri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".fileprovider", apkFile);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } else {
            apkUri = Uri.fromFile(apkFile);
        }

        intent.setDataAndType(apkUri, "application/vnd.android.package-archive");
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!activity.getPackageManager().canRequestPackageInstalls()) {
                // Should ideally show a dialog explaining why we need this, then open settings
                new AlertDialog.Builder(activity)
                    .setTitle(dk.bearware.gui.R.string.unknown_sources_title)
                    .setMessage(dk.bearware.gui.R.string.unknown_sources_msg)
                    .setPositiveButton(dk.bearware.gui.R.string.action_settings_title, new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            Intent settingsIntent = new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
                            settingsIntent.setData(Uri.parse("package:" + activity.getPackageName()));
                            activity.startActivityForResult(settingsIntent, REQUEST_INSTALL_UNKNOWN_SOURCES);
                        }
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
                return;
            }
        }

        activity.startActivity(intent);
    }

    private void clearPendingUpdate() {
        String pendingPath = activity.getSharedPreferences(TAG, Context.MODE_PRIVATE).getString(PREF_PENDING_APK, "");
        if (!pendingPath.isEmpty()) {
            File file = new File(pendingPath);
            if (file.exists()) {
                file.delete();
            }
        }
        clearCachedUpdateApk();
        activity.getSharedPreferences(TAG, Context.MODE_PRIVATE).edit()
                .remove(PREF_PENDING_APK)
                .remove(PREF_PENDING_TAG)
                .apply();
    }

    private void clearCachedUpdateApk() {
        File externalCache = activity.getExternalCacheDir();
        File cacheDir = externalCache != null ? externalCache : activity.getCacheDir();
        File apkFile = new File(cacheDir, "update.apk");
        if (apkFile.exists()) {
            if (apkFile.delete()) {
                Log.d(TAG, "Cached update APK deleted.");
            } else {
                Log.w(TAG, "Failed to delete cached update APK.");
            }
        }
    }
}
