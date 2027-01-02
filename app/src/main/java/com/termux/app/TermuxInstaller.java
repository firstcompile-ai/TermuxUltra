package com.termux.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Context;
import android.os.Build;
import android.os.Environment;
import android.system.Os;
import android.util.Pair;
import android.view.WindowManager;

import com.termux.R;
import com.termux.shared.file.FileUtils;
import com.termux.shared.termux.crash.TermuxCrashUtils;
import com.termux.shared.termux.file.TermuxFileUtils;
import com.termux.shared.interact.MessageDialogUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.markdown.MarkdownUtils;
import com.termux.shared.errors.Error;
import com.termux.shared.android.PackageUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxUtils;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static com.termux.shared.termux.TermuxConstants.TERMUX_PREFIX_DIR;
import static com.termux.shared.termux.TermuxConstants.TERMUX_PREFIX_DIR_PATH;
import static com.termux.shared.termux.TermuxConstants.TERMUX_STAGING_PREFIX_DIR;
import static com.termux.shared.termux.TermuxConstants.TERMUX_STAGING_PREFIX_DIR_PATH;

/**
 * Install the Termux bootstrap packages if necessary by following the below steps:
 * <p/>
 * (1) If $PREFIX already exist, assume that it is correct and be done. Note that this relies on that we do not create a
 * broken $PREFIX directory below.
 * <p/>
 * (2) A progress dialog is shown with "Installing..." message and a spinner.
 * <p/>
 * (3) A staging directory, $STAGING_PREFIX, is cleared if left over from broken installation below.
 * <p/>
 * (4) The zip file is loaded from a shared library.
 * <p/>
 * (5) The zip, containing entries relative to the $PREFIX, is is downloaded and extracted by a zip input stream
 * continuously encountering zip file entries:
 * <p/>
 * (5.1) If the zip entry encountered is SYMLINKS.txt, go through it and remember all symlinks to setup.
 * <p/>
 * (5.2) For every other zip entry, extract it into $STAGING_PREFIX and set execute permissions if necessary.
 */
final class TermuxInstaller {

    private static final String LOG_TAG = "TermuxInstaller";

    /** Performs bootstrap setup if necessary. */
    static void setupBootstrapIfNeeded(final Activity activity, final Runnable whenDone) {
        String bootstrapErrorMessage;
        Error filesDirectoryAccessibleError;

        // This will also call Context.getFilesDir(), which should ensure that termux files directory
        // is created if it does not already exist
        filesDirectoryAccessibleError = TermuxFileUtils.isTermuxFilesDirectoryAccessible(activity, true, true);
        boolean isFilesDirectoryAccessible = filesDirectoryAccessibleError == null;

        // Termux can only be run as the primary user (device owner) since only that
        // account has the expected file system paths. Verify that:
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !PackageUtils.isCurrentUserThePrimaryUser(activity)) {
            bootstrapErrorMessage = activity.getString(R.string.bootstrap_error_not_primary_user_message,
                MarkdownUtils.getMarkdownCodeForString(TERMUX_PREFIX_DIR_PATH, false));
            Logger.logError(LOG_TAG, "isFilesDirectoryAccessible: " + isFilesDirectoryAccessible);
            Logger.logError(LOG_TAG, bootstrapErrorMessage);
            sendBootstrapCrashReportNotification(activity, bootstrapErrorMessage);
            MessageDialogUtils.exitAppWithErrorMessage(activity,
                activity.getString(R.string.bootstrap_error_title),
                bootstrapErrorMessage);
            return;
        }

        if (!isFilesDirectoryAccessible) {
            bootstrapErrorMessage = Error.getMinimalErrorString(filesDirectoryAccessibleError);
            //noinspection SdCardPath
            if (PackageUtils.isAppInstalledOnExternalStorage(activity) &&
                !TermuxConstants.TERMUX_FILES_DIR_PATH.equals(activity.getFilesDir().getAbsolutePath().replaceAll("^/data/user/0/", "/data/data/"))) {
                bootstrapErrorMessage += "\n\n" + activity.getString(R.string.bootstrap_error_installed_on_portable_sd,
                    MarkdownUtils.getMarkdownCodeForString(TERMUX_PREFIX_DIR_PATH, false));
            }

            Logger.logError(LOG_TAG, bootstrapErrorMessage);
            sendBootstrapCrashReportNotification(activity, bootstrapErrorMessage);
            MessageDialogUtils.showMessage(activity,
                activity.getString(R.string.bootstrap_error_title),
                bootstrapErrorMessage, null);
            return;
        }

        // Always sync active Android DNS servers to $PREFIX/etc/resolv.conf and register network listener
        TermuxNetworkHelper.syncResolvConf(activity);
        TermuxNetworkHelper.registerNetworkCallback(activity);

        // Always ensure bundled ultra-proot launcher is installed outside $PREFIX (survives pkg upgrade)
        installUltraProotIfNeeded(activity);

        // Ensure Go/TLS shell profile helper exists
        installNetworkProfileIfNeeded();

        // Create default ~/.termux/termux.properties with 2-row Extra Keys & swipe-up alternates (only if missing)
        installDefaultTermuxPropertiesIfMissing(activity);

        // Install terminal `ultra-update` CLI tool ([Y/n] prompt just like pkg upgrade)
        installUltraUpdateCliIfNeeded();

        // Install custom Termux Ultra MOTD banner (~/.termux/motd.sh, safe across pkg upgrade)
        installDefaultMotdIfMissing();

        // If prefix directory exists and was extracted with clean proot prefix marker, we're done
        boolean needsCleanProotReinstall = false;
        if (FileUtils.directoryFileExists(TERMUX_PREFIX_DIR_PATH, true)) {
            if (TermuxFileUtils.isTermuxPrefixDirectoryEmpty()) {
                Logger.logInfo(LOG_TAG, "The termux prefix directory \"" + TERMUX_PREFIX_DIR_PATH + "\" exists but is empty or only contains specific unimportant files.");
            } else if (!"com.termux".equals(TermuxConstants.TERMUX_PACKAGE_NAME) &&
                !new File(TERMUX_PREFIX_DIR_PATH, ".ultra_proot_prefix_v1").exists()) {
                Logger.logInfo(LOG_TAG, "Upgrading existing prefix to clean official Termux bootstrap for proot pkg/apt compatibility.");
                needsCleanProotReinstall = true;
            } else {
                whenDone.run();
                return;
            }
        } else if (FileUtils.fileExists(TERMUX_PREFIX_DIR_PATH, false)) {
            Logger.logInfo(LOG_TAG, "The termux prefix directory \"" + TERMUX_PREFIX_DIR_PATH + "\" does not exist but another file exists at its destination.");
        }
        final boolean isPrefixUpgrade = needsCleanProotReinstall;

        final ProgressDialog progress = ProgressDialog.show(activity, null, activity.getString(R.string.bootstrap_installer_body), true, false);
        new Thread() {
            @Override
            public void run() {
                try {
                    Logger.logInfo(LOG_TAG, "Installing " + TermuxConstants.TERMUX_APP_NAME + " bootstrap packages.");

                    Error error;

                    // Delete prefix staging directory or any file at its destination
                    error = FileUtils.deleteFile("termux prefix staging directory", TERMUX_STAGING_PREFIX_DIR_PATH, true);
                    if (error != null) {
                        showBootstrapErrorDialog(activity, whenDone, Error.getErrorMarkdownString(error));
                        return;
                    }

                    // Delete prefix directory or any file at its destination
                    error = FileUtils.deleteFile("termux prefix directory", TERMUX_PREFIX_DIR_PATH, true);
                    if (error != null) {
                        showBootstrapErrorDialog(activity, whenDone, Error.getErrorMarkdownString(error));
                        return;
                    }

                    // Create prefix staging directory if it does not already exist and set required permissions
                    error = TermuxFileUtils.isTermuxPrefixStagingDirectoryAccessible(true, true);
                    if (error != null) {
                        showBootstrapErrorDialog(activity, whenDone, Error.getErrorMarkdownString(error));
                        return;
                    }

                    // Create prefix directory if it does not already exist and set required permissions
                    error = TermuxFileUtils.isTermuxPrefixDirectoryAccessible(true, true);
                    if (error != null) {
                        showBootstrapErrorDialog(activity, whenDone, Error.getErrorMarkdownString(error));
                        return;
                    }

                    Logger.logInfo(LOG_TAG, "Extracting bootstrap zip to prefix staging directory \"" + TERMUX_STAGING_PREFIX_DIR_PATH + "\".");

                    final byte[] buffer = new byte[8096];
                    final List<Pair<String, String>> symlinks = new ArrayList<>(50);

                    final byte[] zipBytes = loadZipBytes();
                    try (ZipInputStream zipInput = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
                        ZipEntry zipEntry;
                        while ((zipEntry = zipInput.getNextEntry()) != null) {
                            if (zipEntry.getName().equals("SYMLINKS.txt")) {
                                BufferedReader symlinksReader = new BufferedReader(new InputStreamReader(zipInput));
                                String line;
                                while ((line = symlinksReader.readLine()) != null) {
                                    String[] parts = line.split("←");
                                    if (parts.length != 2)
                                        throw new RuntimeException("Malformed symlink line: " + line);
                                    String oldPath = parts[0];
                                    String newPath = TERMUX_STAGING_PREFIX_DIR_PATH + "/" + parts[1];
                                    symlinks.add(Pair.create(oldPath, newPath));

                                    error = ensureDirectoryExists(new File(newPath).getParentFile());
                                    if (error != null) {
                                        showBootstrapErrorDialog(activity, whenDone, Error.getErrorMarkdownString(error));
                                        return;
                                    }
                                }
                            } else {
                                String zipEntryName = zipEntry.getName();
                                File targetFile = new File(TERMUX_STAGING_PREFIX_DIR_PATH, zipEntryName);
                                boolean isDirectory = zipEntry.isDirectory();

                                error = ensureDirectoryExists(isDirectory ? targetFile : targetFile.getParentFile());
                                if (error != null) {
                                    showBootstrapErrorDialog(activity, whenDone, Error.getErrorMarkdownString(error));
                                    return;
                                }

                                if (!isDirectory) {
                                    try (FileOutputStream outStream = new FileOutputStream(targetFile)) {
                                        int readBytes;
                                        while ((readBytes = zipInput.read(buffer)) != -1)
                                            outStream.write(buffer, 0, readBytes);
                                    }
                                    if (zipEntryName.startsWith("bin/") || zipEntryName.startsWith("libexec") ||
                                        zipEntryName.startsWith("lib/apt/apt-helper") || zipEntryName.startsWith("lib/apt/methods")) {
                                        //noinspection OctalInteger
                                        Os.chmod(targetFile.getAbsolutePath(), 0700);
                                    }
                                }
                            }
                        }
                    }

                    if (symlinks.isEmpty())
                        throw new RuntimeException("No SYMLINKS.txt encountered");
                    for (Pair<String, String> symlink : symlinks) {
                        Os.symlink(symlink.first, symlink.second);
                    }

                    Logger.logInfo(LOG_TAG, "Moving termux prefix staging to prefix directory.");

                    if (!TERMUX_STAGING_PREFIX_DIR.renameTo(TERMUX_PREFIX_DIR)) {
                        throw new RuntimeException("Moving termux prefix staging to prefix directory failed");
                    }

                    Logger.logInfo(LOG_TAG, "Bootstrap packages installed successfully." + (isPrefixUpgrade ? " (clean proot upgrade, $HOME preserved)" : ""));

                    // Mark clean untouched official bootstrap prefix for ultra-proot bind-mount
                    try {
                        new File(TERMUX_PREFIX_DIR, ".ultra_proot_prefix_v1").createNewFile();
                    } catch (Exception ignored) {}

                    // Sync active DNS servers and install Go/TLS profile helper after fresh bootstrap extraction
                    TermuxNetworkHelper.syncResolvConf(activity);
                    installNetworkProfileIfNeeded();

                    // Ensure ultra-proot launcher exists outside $PREFIX
                    installUltraProotIfNeeded(activity);

                    // Install terminal `ultra-update` CLI tool ([Y/n] prompt just like pkg upgrade)
                    installUltraUpdateCliIfNeeded();

                    // Recreate env file since termux prefix was wiped earlier
                    TermuxShellEnvironment.writeEnvironmentToFile(activity);

                    activity.runOnUiThread(whenDone);

                } catch (final Exception e) {
                    showBootstrapErrorDialog(activity, whenDone, Logger.getStackTracesMarkdownString(null, Logger.getStackTracesStringArray(e)));

                } finally {
                    activity.runOnUiThread(() -> {
                        try {
                            progress.dismiss();
                        } catch (RuntimeException e) {
                            // Activity already dismissed - ignore.
                        }
                    });
                }
            }
        }.start();
    }

    public static void showBootstrapErrorDialog(Activity activity, Runnable whenDone, String message) {
        Logger.logErrorExtended(LOG_TAG, "Bootstrap Error:\n" + message);

        // Send a notification with the exception so that the user knows why bootstrap setup failed
        sendBootstrapCrashReportNotification(activity, message);

        activity.runOnUiThread(() -> {
            try {
                new AlertDialog.Builder(activity).setTitle(R.string.bootstrap_error_title).setMessage(R.string.bootstrap_error_body)
                    .setNegativeButton(R.string.bootstrap_error_abort, (dialog, which) -> {
                        dialog.dismiss();
                        activity.finish();
                    })
                    .setPositiveButton(R.string.bootstrap_error_try_again, (dialog, which) -> {
                        dialog.dismiss();
                        FileUtils.deleteFile("termux prefix directory", TERMUX_PREFIX_DIR_PATH, true);
                        TermuxInstaller.setupBootstrapIfNeeded(activity, whenDone);
                    }).show();
            } catch (WindowManager.BadTokenException e1) {
                // Activity already dismissed - ignore.
            }
        });
    }

    private static void sendBootstrapCrashReportNotification(Activity activity, String message) {
        final String title = TermuxConstants.TERMUX_APP_NAME + " Bootstrap Error";

        // Add info of all install Termux plugin apps as well since their target sdk or installation
        // on external/portable sd card can affect Termux app files directory access or exec.
        TermuxCrashUtils.sendCrashReportNotification(activity, LOG_TAG,
            title, null, "## " + title + "\n\n" + message + "\n\n" +
                TermuxUtils.getTermuxDebugMarkdownString(activity),
            true, false, TermuxUtils.AppInfoMode.TERMUX_AND_PLUGIN_PACKAGES, true);
    }

    static void setupStorageSymlinks(final Context context) {
        final String LOG_TAG = "termux-storage";
        final String title = TermuxConstants.TERMUX_APP_NAME + " Setup Storage Error";

        Logger.logInfo(LOG_TAG, "Setting up storage symlinks.");

        new Thread() {
            public void run() {
                try {
                    Error error;
                    File storageDir = TermuxConstants.TERMUX_STORAGE_HOME_DIR;

                    error = FileUtils.clearDirectory("~/storage", storageDir.getAbsolutePath());
                    if (error != null) {
                        Logger.logErrorAndShowToast(context, LOG_TAG, error.getMessage());
                        Logger.logErrorExtended(LOG_TAG, "Setup Storage Error\n" + error.toString());
                        TermuxCrashUtils.sendCrashReportNotification(context, LOG_TAG, title, null,
                            "## " + title + "\n\n" + Error.getErrorMarkdownString(error),
                            true, false, TermuxUtils.AppInfoMode.TERMUX_PACKAGE, true);
                        return;
                    }

                    Logger.logInfo(LOG_TAG, "Setting up storage symlinks at ~/storage/shared, ~/storage/downloads, ~/storage/dcim, ~/storage/pictures, ~/storage/music and ~/storage/movies for directories in \"" + Environment.getExternalStorageDirectory().getAbsolutePath() + "\".");

                    // Get primary storage root "/storage/emulated/0" symlink
                    File sharedDir = Environment.getExternalStorageDirectory();
                    Os.symlink(sharedDir.getAbsolutePath(), new File(storageDir, "shared").getAbsolutePath());

                    File documentsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);
                    Os.symlink(documentsDir.getAbsolutePath(), new File(storageDir, "documents").getAbsolutePath());

                    File downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    Os.symlink(downloadsDir.getAbsolutePath(), new File(storageDir, "downloads").getAbsolutePath());

                    File dcimDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM);
                    Os.symlink(dcimDir.getAbsolutePath(), new File(storageDir, "dcim").getAbsolutePath());

                    File picturesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES);
                    Os.symlink(picturesDir.getAbsolutePath(), new File(storageDir, "pictures").getAbsolutePath());

                    File musicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC);
                    Os.symlink(musicDir.getAbsolutePath(), new File(storageDir, "music").getAbsolutePath());

                    File moviesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES);
                    Os.symlink(moviesDir.getAbsolutePath(), new File(storageDir, "movies").getAbsolutePath());

                    File podcastsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PODCASTS);
                    Os.symlink(podcastsDir.getAbsolutePath(), new File(storageDir, "podcasts").getAbsolutePath());

                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        File audiobooksDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_AUDIOBOOKS);
                        Os.symlink(audiobooksDir.getAbsolutePath(), new File(storageDir, "audiobooks").getAbsolutePath());
                    }

                    // Dir 0 should ideally be for primary storage
                    // https://cs.android.com/android/platform/superproject/+/android-12.0.0_r32:frameworks/base/core/java/android/app/ContextImpl.java;l=818
                    // https://cs.android.com/android/platform/superproject/+/android-12.0.0_r32:frameworks/base/core/java/android/os/Environment.java;l=219
                    // https://cs.android.com/android/platform/superproject/+/android-12.0.0_r32:frameworks/base/core/java/android/os/Environment.java;l=181
                    // https://cs.android.com/android/platform/superproject/+/android-12.0.0_r32:frameworks/base/services/core/java/com/android/server/StorageManagerService.java;l=3796
                    // https://cs.android.com/android/platform/superproject/+/android-7.0.0_r36:frameworks/base/services/core/java/com/android/server/MountService.java;l=3053

                    // Create "Android/data/com.termux" symlinks
                    File[] dirs = context.getExternalFilesDirs(null);
                    if (dirs != null && dirs.length > 0) {
                        for (int i = 0; i < dirs.length; i++) {
                            File dir = dirs[i];
                            if (dir == null) continue;
                            String symlinkName = "external-" + i;
                            Logger.logInfo(LOG_TAG, "Setting up storage symlinks at ~/storage/" + symlinkName + " for \"" + dir.getAbsolutePath() + "\".");
                            Os.symlink(dir.getAbsolutePath(), new File(storageDir, symlinkName).getAbsolutePath());
                        }
                    }

                    // Create "Android/media/com.termux" symlinks
                    dirs = context.getExternalMediaDirs();
                    if (dirs != null && dirs.length > 0) {
                        for (int i = 0; i < dirs.length; i++) {
                            File dir = dirs[i];
                            if (dir == null) continue;
                            String symlinkName = "media-" + i;
                            Logger.logInfo(LOG_TAG, "Setting up storage symlinks at ~/storage/" + symlinkName + " for \"" + dir.getAbsolutePath() + "\".");
                            Os.symlink(dir.getAbsolutePath(), new File(storageDir, symlinkName).getAbsolutePath());
                        }
                    }

                    Logger.logInfo(LOG_TAG, "Storage symlinks created successfully.");
                } catch (Exception e) {
                    Logger.logErrorAndShowToast(context, LOG_TAG, e.getMessage());
                    Logger.logStackTraceWithMessage(LOG_TAG, "Setup Storage Error: Error setting up link", e);
                    TermuxCrashUtils.sendCrashReportNotification(context, LOG_TAG, title, null,
                        "## " + title + "\n\n" + Logger.getStackTracesMarkdownString(null, Logger.getStackTracesStringArray(e)),
                        true, false, TermuxUtils.AppInfoMode.TERMUX_PACKAGE, true);
                }
            }
        }.start();
    }

    private static void installDefaultMotdIfMissing() {
        if ("com.termux".equals(TermuxConstants.TERMUX_PACKAGE_NAME)) return;
        try {
            File termuxDir = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".termux");
            if (!termuxDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                termuxDir.mkdirs();
            }
            File motdFile = new File(termuxDir, "motd.sh");
            if (motdFile.exists()) return;

            String motd =
                "#!/data/data/com.termux/files/usr/bin/sh\n" +
                "cat <<'BANNER'\n" +
                "Welcome to Termux Ultra!\n" +
                "\n" +
                "Repo:       https://github.com/firstcompile-ai/TermuxUltra\n" +
                "App Update: ultra-update\n" +
                "\n" +
                "Working with packages:\n" +
                "\n" +
                " - Search:  pkg search <query>\n" +
                " - Install: pkg install <package>\n" +
                " - Upgrade: pkg upgrade\n" +
                "\n" +
                "Subscribing to additional repositories:\n" +
                "\n" +
                " - Root:    pkg install root-repo\n" +
                " - X11:     pkg install x11-repo\n" +
                "\n" +
                "For fixing any repository issues,\n" +
                "try 'termux-change-repo' command.\n" +
                "\n" +
                "Report issues at https://github.com/firstcompile-ai/TermuxUltra/issues\n" +
                "BANNER\n";

            try (FileOutputStream fos = new FileOutputStream(motdFile)) {
                fos.write(motd.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            //noinspection OctalInteger
            Os.chmod(motdFile.getAbsolutePath(), 0700);
            Logger.logInfo(LOG_TAG, "Created default MOTD at " + motdFile.getAbsolutePath());
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to create default motd.sh: " + e.getMessage());
        }
    }

    private static void installUltraUpdateCliIfNeeded() {
        if ("com.termux".equals(TermuxConstants.TERMUX_PACKAGE_NAME)) return;
        File binDir = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH);
        if (!binDir.isDirectory()) return;

        File versionFile = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".ultra_version");
        try {
            File homeDir = new File(TermuxConstants.TERMUX_HOME_DIR_PATH);
            if (!homeDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                homeDir.mkdirs();
            }
            try (FileOutputStream fos = new FileOutputStream(versionFile)) {
                fos.write(com.termux.BuildConfig.VERSION_NAME.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {}

        File scriptFile = new File(binDir, "ultra-update");
        String cli =
            "#!/data/data/com.termux/files/usr/bin/bash\n" +
            "set -e\n" +
            "API_URL=\"https://api.github.com/repos/firstcompile-ai/TermuxUltra/releases/latest\"\n" +
            "CUR_VER=\"$(cat \"$HOME/.ultra_version\" 2>/dev/null || echo '0.0.0')\"\n" +
            "echo \"Checking for Termux Ultra updates...\"\n" +
            "RESP=\"$(curl -fsSL -H 'Accept: application/vnd.github+json' \"$API_URL\")\" || {\n" +
            "  echo \"Err: Failed to reach GitHub Releases API.\"\n" +
            "  exit 1\n" +
            "}\n" +
            "TAG=\"$(printf '%s' \"$RESP\" | grep -oE '\"tag_name\"[[:space:]]*:[[:space:]]*\"[^\"]+\"' | head -n 1 | sed 's/.*\"\\([^\"]*\\)\"$/\\1/')\"\n" +
            "APK_URL=\"$(printf '%s' \"$RESP\" | grep -oE '\"browser_download_url\"[[:space:]]*:[[:space:]]*\"[^\"]*release-signed\\.apk\"' | head -n 1 | sed 's/.*\"\\([^\"]*\\)\"$/\\1/')\"\n" +
            "if [ -z \"$APK_URL\" ]; then\n" +
            "  APK_URL=\"$(printf '%s' \"$RESP\" | grep -oE '\"browser_download_url\"[[:space:]]*:[[:space:]]*\"[^\"]*\\.apk\"' | head -n 1 | sed 's/.*\"\\([^\"]*\\)\"$/\\1/')\"\n" +
            "fi\n" +
            "SIZE=\"$(printf '%s' \"$RESP\" | grep -B 6 'release-signed\\.apk' | grep -oE '\"size\"[[:space:]]*:[[:space:]]*[0-9]+' | tail -n 1 | grep -oE '[0-9]+')\"\n" +
            "if [ -z \"$TAG\" ]; then\n" +
            "  echo \"Err: Could not parse latest release info.\"\n" +
            "  exit 1\n" +
            "fi\n" +
            "LATEST=\"${TAG#v}\"\n" +
            "echo \"Installed: v$CUR_VER\"\n" +
            "echo \"Latest:    $TAG\"\n" +
            "if [ \"$LATEST\" = \"$CUR_VER\" ]; then\n" +
            "  echo \"Termux Ultra is already the newest version (v$CUR_VER).\"\n" +
            "  exit 0\n" +
            "fi\n" +
            "if [ -z \"$APK_URL\" ]; then\n" +
            "  echo \"Err: No APK asset found in $TAG.\"\n" +
            "  exit 1\n" +
            "fi\n" +
            "if [ -n \"$SIZE\" ] && [ \"$SIZE\" -gt 0 ] 2>/dev/null; then\n" +
            "  MB=\"$((SIZE / 1048576))\"\n" +
            "  echo \"After this operation, ${MB} MB APK will be downloaded.\"\n" +
            "fi\n" +
            "printf \"Do you want to continue? [Y/n] \"\n" +
            "read -r ANS\n" +
            "case \"$ANS\" in\n" +
            "  ''|y|Y|yes|YES) ;;\n" +
            "  *) echo \"Abort.\"; exit 0 ;;\n" +
            "esac\n" +
            "OUT_DIR=\"/storage/emulated/0/Termux Ultra\"\n" +
            "if [ ! -d \"$OUT_DIR\" ]; then mkdir -p \"$OUT_DIR\" 2>/dev/null || OUT_DIR=\"$HOME/downloads\"; fi\n" +
            "mkdir -p \"$OUT_DIR\"\n" +
            "OUT_APK=\"$OUT_DIR/TermuxUltra-$TAG-release-signed.apk\"\n" +
            "echo \"Get:1 $APK_URL\"\n" +
            "curl -fL --progress-bar \"$APK_URL\" -o \"$OUT_APK\"\n" +
            "echo \"Saved to: $OUT_APK\"\n" +
            "if command -v termux-open >/dev/null 2>&1; then\n" +
            "  termux-open \"$OUT_APK\" || true\n" +
            "else\n" +
            "  echo \"Open your File Manager and tap the APK to install.\"\n" +
            "fi\n";

        try {
            try (FileOutputStream fos = new FileOutputStream(scriptFile)) {
                fos.write(cli.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            //noinspection OctalInteger
            Os.chmod(scriptFile.getAbsolutePath(), 0700);
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to install ultra-update CLI: " + e.getMessage());
        }
    }

    private static void installDefaultTermuxPropertiesIfMissing(Context activity) {
        try {
            File termuxDir = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".termux");
            File propFile = new File(termuxDir, "termux.properties");
            File xdgPropFile = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".config/termux/termux.properties");
            if (xdgPropFile.exists()) return;

            String defaults =
                "# Termux Ultra default configuration (v3)\n" +
                "# Edit freely — your changes are preserved across updates.\n\n" +
                "extra-keys = [ \\\n" +
                "  [\"ESC\",\"ATTACH\",\"DRAWER\",{\"key\":\"/\",\"popup\":\"\\\\\\\\\"},{\"key\":\"-\",\"popup\":\"_\"},{\"key\":\"UP\",\"popup\":\"PGUP\"},{\"key\":\"END\",\"popup\":\"HOME\"}], \\\n" +
                "  [\"KEYBOARD\",\"TAB\",\"CTRL\",\"ALT\",\"LEFT\",{\"key\":\"DOWN\",\"popup\":\"PGDN\"},\"RIGHT\"] \\\n" +
                "]\n\n" +
                "use-black-ui = true\n" +
                "bell-character = ignore\n" +
                "terminal-cursor-blink-rate = 600\n" +
                "enforce-char-based-input = true\n";

            if (propFile.exists()) {
                // Only auto-upgrade untouched auto-generated defaults (v1/v2); preserve any user edits
                byte[] bytes = new byte[(int) Math.min(propFile.length(), 4096)];
                try (java.io.FileInputStream fis = new java.io.FileInputStream(propFile)) {
                    int n = fis.read(bytes);
                    if (n <= 0) return;
                    String existing = new String(bytes, 0, n, java.nio.charset.StandardCharsets.UTF_8);
                    boolean isOldDefault = existing.startsWith("# Termux Ultra default configuration\n")
                        || existing.startsWith("# Termux Ultra default configuration (v2)\n");
                    if (!isOldDefault || existing.contains("ATTACH")) {
                        return;
                    }
                }
            }

            if (!termuxDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                termuxDir.mkdirs();
            }

            try (FileOutputStream fos = new FileOutputStream(propFile)) {
                fos.write(defaults.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            // Immediately reload properties & Extra Keys view so DRAWER/KEYBOARD show on first launch
            TermuxActivity.updateTermuxActivityStyling(activity, false);
            Logger.logInfo(LOG_TAG, "Wrote default " + propFile.getAbsolutePath());
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to create default termux.properties: " + e.getMessage());
        }
    }

    private static void installNetworkProfileIfNeeded() {
        if ("com.termux".equals(TermuxConstants.TERMUX_PACKAGE_NAME)) return;
        try {
            File profileD = new File(TermuxConstants.TERMUX_ETC_PREFIX_DIR_PATH, "profile.d");
            if (!profileD.exists() && !profileD.mkdirs()) return;

            File netProfile = new File(profileD, "ultra-net.sh");
            String content =
                "# Termux Ultra Go/TLS networking defaults\n" +
                ": \"${GODEBUG:=netdns=go}\"\n" +
                "export GODEBUG\n" +
                "if [ -r \"${PREFIX:-/data/data/com.termux/files/usr}/etc/tls/cert.pem\" ]; then\n" +
                "  export SSL_CERT_FILE=\"${SSL_CERT_FILE:-${PREFIX:-/data/data/com.termux/files/usr}/etc/tls/cert.pem}\"\n" +
                "  export CURL_CA_BUNDLE=\"${CURL_CA_BUNDLE:-$SSL_CERT_FILE}\"\n" +
                "  export REQUESTS_CA_BUNDLE=\"${REQUESTS_CA_BUNDLE:-$SSL_CERT_FILE}\"\n" +
                "  export NODE_EXTRA_CA_CERTS=\"${NODE_EXTRA_CA_CERTS:-$SSL_CERT_FILE}\"\n" +
                "fi\n";
            try (FileOutputStream fos = new FileOutputStream(netProfile)) {
                fos.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            //noinspection OctalInteger
            Os.chmod(netProfile.getAbsolutePath(), 0644);
        } catch (Exception e) {
            Logger.logWarn(LOG_TAG, "Failed to write ultra-net.sh: " + e.getMessage());
        }
    }

    private static void installUltraProotIfNeeded(Context context) {
        if ("com.termux".equals(TermuxConstants.TERMUX_PACKAGE_NAME)) return;
        File baseDir = new File(TermuxConstants.TERMUX_FILES_DIR_PATH);
        File prootDir = new File(baseDir, "ultra-proot");
        File ultraLogin = new File(prootDir, "bin/ultra-login");
        File prootBin = new File(prootDir, "bin/proot");
        File versionMarker = new File(prootDir, ".version_v10");

        if (versionMarker.isFile() && prootBin.canExecute() && ultraLogin.canExecute()) {
            return;
        }

        try {
            byte[] buffer = new byte[8192];
            try (ZipInputStream zis = new ZipInputStream(context.getAssets().open("ultra-proot-aarch64.zip"))) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    if (entry.isDirectory()) continue;
                    File outFile = new File(prootDir, entry.getName());
                    File parent = outFile.getParentFile();
                    if (parent != null && !parent.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        parent.mkdirs();
                    }
                    try (FileOutputStream fos = new FileOutputStream(outFile)) {
                        int n;
                        while ((n = zis.read(buffer)) != -1) {
                            fos.write(buffer, 0, n);
                        }
                    }
                    //noinspection OctalInteger
                    Os.chmod(outFile.getAbsolutePath(), 0700);
                }
            }

            File binDir = new File(prootDir, "bin");
            if (!binDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                binDir.mkdirs();
            }

            // Create shims dir (prepended to PATH inside ultra-login so pkg upgrade never overwrites)
            File shimsDir = new File(prootDir, "shims");
            if (!shimsDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                shimsDir.mkdirs();
            }

            String pkgName = TermuxConstants.TERMUX_PACKAGE_NAME;
            String realAppDir = TermuxConstants.TERMUX_INTERNAL_PRIVATE_APP_DATA_DIR_PATH;
            String realBase = TermuxConstants.TERMUX_FILES_DIR_PATH;
            String realPrefix = TermuxConstants.TERMUX_PREFIX_DIR_PATH;
            String realHome = TermuxConstants.TERMUX_HOME_DIR_PATH;

            // Symlink files/apps/com.termux -> files/apps/<pkgName> so termux-am-socket hits Termux Ultra's live TermuxAmSocketServer
            try {
                File appsDir = new File(realBase, "apps");
                File pkgAppDir = new File(appsDir, pkgName);
                File aliasDir = new File(appsDir, "com.termux");
                if (pkgAppDir.exists() && !aliasDir.exists()) {
                    Os.symlink(pkgAppDir.getAbsolutePath(), aliasDir.getAbsolutePath());
                }
            } catch (Exception e) {
                Logger.logWarn(LOG_TAG, "Could not create am socket alias symlink: " + e.getMessage());
            }

            // Write am shim that rewrites com.termux actions/package -> com.termuxultra.free and routes via TermuxAmSocketServer
            File amShim = new File(shimsDir, "am");
            String amShimScript =
                "#!/data/data/com.termux/files/usr/bin/bash\n" +
                "PKG=\"" + pkgName + "\"\n" +
                "ARGS=()\n" +
                "for arg in \"$@\"; do\n" +
                "  if [ \"$arg\" = \"com.termux\" ]; then\n" +
                "    ARGS+=(\"$PKG\")\n" +
                "  else\n" +
                "    arg=\"${arg/#com.termux\\//$PKG/}\"\n" +
                "    arg=\"${arg//com.termux.app./$PKG.app.}\"\n" +
                "    arg=\"${arg//com.termux.service_/$PKG.service_}\"\n" +
                "    arg=\"${arg//com.termux.execute./$PKG.execute.}\"\n" +
                "    arg=\"${arg//com.termux.permission./$PKG.permission.}\"\n" +
                "    ARGS+=(\"$arg\")\n" +
                "  fi\n" +
                "done\n" +
                "if [ -x /data/data/com.termux/files/usr/bin/termux-am ] && [ \"${TERMUX_APP__AM_SOCKET_SERVER_ENABLED-}\" != \"false\" ]; then\n" +
                "  exec /data/data/com.termux/files/usr/bin/termux-am \"${ARGS[@]}\"\n" +
                "fi\n" +
                "exec /data/data/com.termux/files/usr/bin/am \"${ARGS[@]}\"\n";
            try (FileOutputStream fos = new FileOutputStream(amShim)) {
                fos.write(amShimScript.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            //noinspection OctalInteger
            Os.chmod(amShim.getAbsolutePath(), 0700);

            // Write xdg-open shim so agy, gh auth, npm, python webbrowser open browser links reliably
            File xdgShim = new File(shimsDir, "xdg-open");
            String xdgShimScript =
                "#!/data/data/com.termux/files/usr/bin/sh\n" +
                "if [ $# -ge 1 ]; then\n" +
                "  case \"$1\" in\n" +
                "    http://*|https://*)\n" +
                "      exec /data/data/com.termux/files/usr/bin/termux-open-url \"$@\"\n" +
                "      ;;\n" +
                "  esac\n" +
                "fi\n" +
                "exec /data/data/com.termux/files/usr/bin/termux-open \"$@\"\n";
            try (FileOutputStream fos = new FileOutputStream(xdgShim)) {
                fos.write(xdgShimScript.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            //noinspection OctalInteger
            Os.chmod(xdgShim.getAbsolutePath(), 0700);

            // Write ultra-netcheck diagnostic CLI helper
            File netcheckShim = new File(shimsDir, "ultra-netcheck");
            String netcheckScript =
                "#!/data/data/com.termux/files/usr/bin/bash\n" +
                "HOST=\"${1:-daily-cloudcode-pa.googleapis.com}\"\n" +
                "URL=\"https://$HOST\"\n" +
                "echo \"=== Termux Ultra Network Diagnostics ===\"\n" +
                "echo \"--- /etc/resolv.conf ---\"\n" +
                "cat /etc/resolv.conf 2>&1 || echo \"MISSING\"\n" +
                "echo \"--- TLS CA Bundle ---\"\n" +
                "echo \"SSL_CERT_FILE=${SSL_CERT_FILE:-unset}\"\n" +
                "ls -lh \"${SSL_CERT_FILE:-/data/data/com.termux/files/usr/etc/tls/cert.pem}\" 2>&1 || true\n" +
                "echo \"--- Go / Proxy Env ---\"\n" +
                "echo \"GODEBUG=${GODEBUG:-unset}\"\n" +
                "env | grep -iE '^(HTTP_PROXY|HTTPS_PROXY|ALL_PROXY|http_proxy|https_proxy|all_proxy)=' || echo \"No proxy vars set (clean)\"\n" +
                "echo \"--- HTTPS Reachability ($URL) ---\"\n" +
                "curl -4 -sSI --max-time 6 -o /dev/null -w \"IPv4: HTTP=%{http_code} dns=%{time_namelookup}s connect=%{time_connect}s tls=%{time_appconnect}s total=%{time_total}s\\n\" \"$URL\" || echo \"IPv4: FAILED\"\n" +
                "curl -6 -sSI --max-time 6 -o /dev/null -w \"IPv6: HTTP=%{http_code} dns=%{time_namelookup}s connect=%{time_connect}s tls=%{time_appconnect}s total=%{time_total}s\\n\" \"$URL\" || echo \"IPv6: FAILED\"\n" +
                "curl --http1.1 -sSI --max-time 6 -o /dev/null -w \"HTTP/1.1: HTTP=%{http_code} total=%{time_total}s\\n\" \"$URL\" || echo \"HTTP/1.1: FAILED\"\n" +
                "curl --http2 -sSI --max-time 6 -o /dev/null -w \"HTTP/2:   HTTP=%{http_code} total=%{time_total}s\\n\" \"$URL\" || echo \"HTTP/2: FAILED (try: export GODEBUG=netdns=go,http2client=0)\"\n";
            try (FileOutputStream fos = new FileOutputStream(netcheckShim)) {
                fos.write(netcheckScript.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            //noinspection OctalInteger
            Os.chmod(netcheckShim.getAbsolutePath(), 0700);

            // Write agy shim that automatically bypasses any tiny 20KB wrapper binary and
            // enforces Settings -> Permissions (~/.termux/agent-mode & settings.json)
            File agyShim = new File(shimsDir, "agy");
            String agyShimScript =
                "#!/data/data/com.termux/files/usr/bin/bash\n" +
                "REAL_AGY=\"\"\n" +
                "WRAPPER_AGY=\"\"\n" +
                "CACHE_FILE=\"" + prootDir.getAbsolutePath() + "/.real_agy_path\"\n" +
                "pick_if_real() {\n" +
                "  local cand=\"$1\"\n" +
                "  if [ -f \"$cand\" ] && [ -x \"$cand\" ]; then\n" +
                "    local sz\n" +
                "    sz=$(wc -c < \"$cand\" 2>/dev/null || echo 0)\n" +
                "    if [ \"$sz\" -gt 10485760 ]; then\n" +
                "      REAL_AGY=\"$cand\"\n" +
                "      return 0\n" +
                "    elif [ -z \"$WRAPPER_AGY\" ]; then\n" +
                "      WRAPPER_AGY=\"$cand\"\n" +
                "    fi\n" +
                "  fi\n" +
                "  return 1\n" +
                "}\n" +
                "if [ -r \"$CACHE_FILE\" ]; then\n" +
                "  CACHED=$(head -n1 \"$CACHE_FILE\" 2>/dev/null | tr -d '\\r\\n')\n" +
                "  [ -n \"$CACHED\" ] && pick_if_real \"$CACHED\" || true\n" +
                "fi\n" +
                "if [ -z \"$REAL_AGY\" ]; then\n" +
                "  pick_if_real \"$HOME/.local/bin/agy\" || \\\n" +
                "  pick_if_real \"$PREFIX/bin/agy\" || \\\n" +
                "  pick_if_real \"$HOME/.gemini/antigravity-cli/bin/agy\" || \\\n" +
                "  pick_if_real \"$PREFIX/libexec/agy/agy\" || \\\n" +
                "  pick_if_real \"$PREFIX/lib/agy/agy\" || \\\n" +
                "  pick_if_real \"$PREFIX/share/agy/agy\" || \\\n" +
                "  pick_if_real \"$PREFIX/opt/agy/agy\" || true\n" +
                "fi\n" +
                "# Extract real >10MB binary path straight out of tiny wrapper ELF if still missing\n" +
                "if [ -z \"$REAL_AGY\" ] && [ -n \"$WRAPPER_AGY\" ]; then\n" +
                "  for p in $(grep -a -oE '/data/[A-Za-z0-9_./-]+' \"$WRAPPER_AGY\" 2>/dev/null | sort -u); do\n" +
                "    if pick_if_real \"$p\"; then\n" +
                "      printf '%s\\n' \"$p\" > \"$CACHE_FILE\" 2>/dev/null || true\n" +
                "      break\n" +
                "    fi\n" +
                "  done\n" +
                "fi\n" +
                "if [ -z \"$REAL_AGY\" ]; then\n" +
                "  FOUND=$(find \"$HOME\" \"$PREFIX/lib\" \"$PREFIX/libexec\" \"$PREFIX/share\" \"$PREFIX/opt\" -maxdepth 4 -type f -size +10M -iname '*agy*' 2>/dev/null | head -n1)\n" +
                "  if [ -n \"$FOUND\" ] && pick_if_real \"$FOUND\"; then\n" +
                "    printf '%s\\n' \"$FOUND\" > \"$CACHE_FILE\" 2>/dev/null || true\n" +
                "  fi\n" +
                "fi\n" +
                "if [ -z \"$REAL_AGY\" ] && [ -n \"$WRAPPER_AGY\" ]; then\n" +
                "  REAL_AGY=\"$WRAPPER_AGY\"\n" +
                "fi\n" +
                "if [ -z \"$REAL_AGY\" ]; then\n" +
                "  echo \"agy: command not found\" >&2\n" +
                "  exit 127\n" +
                "fi\n" +
                "MODE_FILE=\"$HOME/.termux/agent-mode\"\n" +
                "MODE=\"ask\"\n" +
                "if [ -r \"$MODE_FILE\" ]; then\n" +
                "  MODE=\"$(head -n1 \"$MODE_FILE\" 2>/dev/null | tr -d ' \\r\\n\\t' | tr '[:upper:]' '[:lower:]')\"\n" +
                "fi\n" +
                "HAS_OVERRIDE=0\n" +
                "for arg in \"$@\"; do\n" +
                "  case \"$arg\" in\n" +
                "    --mode|--mode=*|--dangerously-skip-permissions|--settings|--settings=*|--help|-h|--version|-v)\n" +
                "      HAS_OVERRIDE=1 ;;\n" +
                "  esac\n" +
                "done\n" +
                "if [ $# -ge 1 ]; then\n" +
                "  case \"$1\" in\n" +
                "    acp|agent|agents|agentview|changelog|conversations|help|install|login|logout|mcp|mic-serve|models|plugin|plugins|remote-control|server|update|usage)\n" +
                "      HAS_OVERRIDE=1 ;;\n" +
                "  esac\n" +
                "fi\n" +
                "if [ \"$HAS_OVERRIDE\" -eq 0 ]; then\n" +
                "  case \"$MODE\" in\n" +
                "    auto-edit) exec \"$REAL_AGY\" --mode accept-edits --settings '{\"agentMode\":\"accept-edits\",\"toolPermission\":\"request-review\",\"artifactReviewPolicy\":\"asks-for-review\",\"allowNonWorkspaceAccess\":false,\"enableTerminalSandbox\":false}' \"$@\" ;;\n" +
                "    full-access) exec \"$REAL_AGY\" --dangerously-skip-permissions --settings '{\"agentMode\":\"accept-edits\",\"toolPermission\":\"always-proceed\",\"artifactReviewPolicy\":\"always-proceed\",\"allowNonWorkspaceAccess\":true,\"enableTerminalSandbox\":false}' \"$@\" ;;\n" +
                "    *) exec \"$REAL_AGY\" --settings '{\"agentMode\":\"\",\"toolPermission\":\"strict\",\"artifactReviewPolicy\":\"asks-for-review\",\"allowNonWorkspaceAccess\":false,\"enableTerminalSandbox\":false}' \"$@\" ;;\n" +
                "  esac\n" +
                "fi\n" +
                "exec \"$REAL_AGY\" \"$@\"\n";
            try (FileOutputStream fos = new FileOutputStream(agyShim)) {
                fos.write(agyShimScript.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            //noinspection OctalInteger
            Os.chmod(agyShim.getAbsolutePath(), 0700);

            // Also install profile.d wrapper so bash shells where ~/.local/bin precedes shims still honor agent-mode
            File profileD = new File(realPrefix, "etc/profile.d");
            if (profileD.isDirectory() || profileD.mkdirs()) {
                File agentModeProfile = new File(profileD, "ultra-agent-mode.sh");
                String profileScript =
                    "# Termux Ultra AI agent permission mode wrapper (Settings -> Permissions)\n" +
                    "unalias agy 2>/dev/null || true\n" +
                    "agy() {\n" +
                    "  local shim=\"" + prootDir.getAbsolutePath() + "/shims/agy\"\n" +
                    "  if [ -x \"$shim\" ]; then\n" +
                    "    \"$shim\" \"$@\"\n" +
                    "  else\n" +
                    "    command agy \"$@\"\n" +
                    "  fi\n" +
                    "}\n";
                try (FileOutputStream fos = new FileOutputStream(agentModeProfile)) {
                    fos.write(profileScript.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
                try {
                    //noinspection OctalInteger
                    Os.chmod(agentModeProfile.getAbsolutePath(), 0644);
                } catch (Exception ignored) {}
            }

            String script =
                "#!/system/bin/sh\n" +
                "REAL_APP_DIR=\"" + realAppDir + "\"\n" +
                "REAL_BASE=\"" + realBase + "\"\n" +
                "REAL_PREFIX=\"" + realPrefix + "\"\n" +
                "REAL_HOME=\"" + realHome + "\"\n" +
                "PROOT_DIR=\"" + prootDir.getAbsolutePath() + "\"\n" +
                "if [ -x \"$PROOT_DIR/bin/proot\" ] && [ -d \"$REAL_PREFIX/bin\" ] && [ -z \"${TERMUX_ULTRA_PROOT-}\" ]; then\n" +
                "  mkdir -p \"$REAL_PREFIX/tmp\" \"$REAL_HOME\" \"$REAL_PREFIX/etc\" 2>/dev/null\n" +
                "  if [ ! -s \"$REAL_PREFIX/etc/resolv.conf\" ]; then\n" +
                "    printf 'options timeout:2 attempts:2\\nnameserver 8.8.8.8\\nnameserver 1.1.1.1\\nnameserver 8.8.4.4\\n' > \"$REAL_PREFIX/etc/resolv.conf\"\n" +
                "    chmod 644 \"$REAL_PREFIX/etc/resolv.conf\" 2>/dev/null || true\n" +
                "  fi\n" +
                "  if [ ! -s \"$REAL_PREFIX/etc/hosts\" ]; then\n" +
                "    printf '127.0.0.1 localhost\\n::1 ip6-localhost\\n' > \"$REAL_PREFIX/etc/hosts\"\n" +
                "    chmod 644 \"$REAL_PREFIX/etc/hosts\" 2>/dev/null || true\n" +
                "  fi\n" +
                "  if [ -d \"$REAL_BASE/apps/" + pkgName + "\" ] && [ ! -e \"$REAL_BASE/apps/com.termux\" ]; then\n" +
                "    ln -s \"$REAL_BASE/apps/" + pkgName + "\" \"$REAL_BASE/apps/com.termux\" 2>/dev/null || true\n" +
                "  fi\n" +
                "  unset LD_PRELOAD\n" +
                "  exec /system/bin/env \\\n" +
                "    LD_LIBRARY_PATH=\"$PROOT_DIR/lib\" \\\n" +
                "    PROOT_TMP_DIR=\"$REAL_PREFIX/tmp\" \\\n" +
                "    PROOT_LOADER=\"$PROOT_DIR/libexec/proot/loader\" \\\n" +
                "    PROOT_LOADER_32=\"$PROOT_DIR/libexec/proot/loader32\" \\\n" +
                "    PROOT_NO_SECCOMP=1 \\\n" +
                "    \"$PROOT_DIR/bin/proot\" \\\n" +
                "      -b \"$REAL_APP_DIR:/data/data/com.termux\" \\\n" +
                "      -b \"$REAL_PREFIX/etc/resolv.conf:/etc/resolv.conf\" \\\n" +
                "      -b \"$REAL_PREFIX/etc/hosts:/etc/hosts\" \\\n" +
                "      -w \"/data/data/com.termux/files/home\" \\\n" +
                "      /system/bin/env \\\n" +
                "        -u LD_LIBRARY_PATH -u LD_PRELOAD -u PROOT_TMP_DIR -u PROOT_LOADER -u PROOT_LOADER_32 -u PROOT_NO_SECCOMP -u APT_CONFIG \\\n" +
                "        -u HTTP_PROXY -u HTTPS_PROXY -u ALL_PROXY -u http_proxy -u https_proxy -u all_proxy \\\n" +
                "        HOME=\"/data/data/com.termux/files/home\" \\\n" +
                "        PREFIX=\"/data/data/com.termux/files/usr\" \\\n" +
                "        TMPDIR=\"/data/data/com.termux/files/usr/tmp\" \\\n" +
                "        PATH=\"$PROOT_DIR/shims:/data/data/com.termux/files/usr/bin\" \\\n" +
                "        BROWSER=\"$PROOT_DIR/shims/xdg-open\" \\\n" +
                "        GODEBUG=\"${GODEBUG:-netdns=go}\" \\\n" +
                "        SSL_CERT_FILE=\"/data/data/com.termux/files/usr/etc/tls/cert.pem\" \\\n" +
                "        CURL_CA_BUNDLE=\"/data/data/com.termux/files/usr/etc/tls/cert.pem\" \\\n" +
                "        REQUESTS_CA_BUNDLE=\"/data/data/com.termux/files/usr/etc/tls/cert.pem\" \\\n" +
                "        NODE_EXTRA_CA_CERTS=\"/data/data/com.termux/files/usr/etc/tls/cert.pem\" \\\n" +
                "        TERMUX_VERSION=\"0.118.0\" \\\n" +
                "        TERMUX_MAIN_PACKAGE_FORMAT=\"debian\" \\\n" +
                "        TERMUX_APP_PACKAGE_MANAGER=\"apt\" \\\n" +
                "        TERMUX_ULTRA_PROOT=1 \\\n" +
                "        /data/data/com.termux/files/usr/bin/login \"$@\"\n" +
                "fi\n" +
                "exec /system/bin/sh \"$@\"\n";

            try (FileOutputStream fos = new FileOutputStream(ultraLogin)) {
                fos.write(script.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            //noinspection OctalInteger
            Os.chmod(ultraLogin.getAbsolutePath(), 0700);
            // Safely disable conflicting `alias agy='agy --dangerously-skip-permissions'` in ~/.bashrc
            com.termux.app.fragments.settings.TermuxPermissionsPreferencesFragment.disableConflictingAgyAlias();
            // Pre-resolve & cache the real (>10MB) agy binary path
            com.termux.app.fragments.settings.TermuxPermissionsPreferencesFragment.resolveAndCacheRealAgyBinary();

            //noinspection ResultOfMethodCallIgnored
            versionMarker.createNewFile();
            Logger.logInfo(LOG_TAG, "Installed ultra-proot launcher at " + ultraLogin.getAbsolutePath());
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to install ultra-proot: " + e.getMessage());
        }
    }

    private static Error ensureDirectoryExists(File directory) {
        return FileUtils.createDirectoryFile(directory.getAbsolutePath());
    }

    public static byte[] loadZipBytes() {
        // Only load the shared library when necessary to save memory usage.
        System.loadLibrary("termux-bootstrap");
        return getZip();
    }

    public static native byte[] getZip();

}
