package com.termux.app.fragments.settings;

import android.app.AlertDialog;
import android.content.Context;
import android.os.Bundle;
import android.system.Os;
import android.widget.Toast;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;

import com.termux.R;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Real AI Agent permission mode selector.
 * Writes official agy ~/.gemini/antigravity-cli/settings.json keys (preserving all
 * existing keys like trustedWorkspaces, model, custom rules) AND ~/.termux/agent-mode
 * (read by ultra-proot/shims/agy so --settings flags always match on startup).
 */
@Keep
public class TermuxPermissionsPreferencesFragment extends PreferenceFragmentCompat {

    private static final String LOG_TAG = "TermuxPermissionsPrefs";

    public static final String MODE_ASK = "ask";
    public static final String MODE_AUTO_EDIT = "auto-edit";
    public static final String MODE_FULL_ACCESS = "full-access";

    private static final List<String> AUTO_EDIT_ASK_GUARDS = Arrays.asList(
        "command(rm)",
        "command(rmdir)"
    );

    private ListPreference mModePref;
    private Preference mPreviewPref;
    private Preference mBinaryPref;

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        Context context = getContext();
        if (context == null) return;

        setPreferencesFromResource(R.xml.termux_permissions_preferences, rootKey);

        mModePref = findPreference("agent_permission_mode");
        mPreviewPref = findPreference("agent_permission_preview");
        mBinaryPref = findPreference("agent_binary_status");

        updateDetectedBinarySummary();

        String currentMode = readSavedMode();
        if (mModePref != null) {
            mModePref.setValue(currentMode);
            updateUiForMode(currentMode);

            mModePref.setOnPreferenceChangeListener((preference, newValue) -> {
                String selected = newValue == null ? MODE_ASK : newValue.toString();
                if (MODE_FULL_ACCESS.equals(selected)) {
                    showFullAccessConfirmDialog(context);
                    return false;
                }
                applyMode(context, selected);
                return true;
            });
        }
    }

    private void showFullAccessConfirmDialog(@NonNull Context context) {
        new AlertDialog.Builder(context)
            .setTitle("Enable Full Access?")
            .setMessage("Full Access sets toolPermission=\"always-proceed\", artifactReviewPolicy=\"always-proceed\", allowNonWorkspaceAccess=true, and passes --dangerously-skip-permissions to agy.\n\nAll file edits and commands will run WITHOUT asking. Use only when you trust the workspace.")
            .setPositiveButton("Enable Full Access", (dialog, which) -> {
                applyMode(context, MODE_FULL_ACCESS);
                if (mModePref != null) {
                    mModePref.setValue(MODE_FULL_ACCESS);
                }
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void applyMode(@NonNull Context context, @NonNull String mode) {
        String normalized = normalizeMode(mode);
        boolean okMode = writeAgentModeFile(normalized);
        boolean okJson = writeAgySettingsJson(normalized);
        boolean cleanedAlias = disableConflictingAgyAlias();
        updateUiForMode(normalized);
        if (okJson) {
            String extra = cleanedAlias ? " (disabled conflicting alias agy in ~/.bashrc)" : "";
            Toast.makeText(context,
                modeLabel(normalized) + " saved" + extra + " — open a new shell & restart agy",
                Toast.LENGTH_LONG).show();
        } else if (okMode) {
            Toast.makeText(context,
                "Saved agent-mode, but failed writing settings.json",
                Toast.LENGTH_LONG).show();
        } else {
            Toast.makeText(context, "Could not save permission mode", Toast.LENGTH_LONG).show();
        }
    }

    /**
     * Safely comments out `alias agy='agy --dangerously-skip-permissions'` (or any alias agy=
     * forcing --dangerously-skip-permissions) inside Termux Ultra's ~/.bashrc so Settings ->
     * Permissions actually takes effect. Keeps a .bashrc.bak backup and never touches other aliases.
     */
    public static boolean disableConflictingAgyAlias() {
        File bashrc = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".bashrc");
        if (!bashrc.isFile()) return false;
        try {
            String original = readWholeFile(bashrc);
            String[] lines = original.split("\n", -1);
            boolean changed = false;
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i];
                String trimmed = line.trim();
                if (!trimmed.startsWith("#") &&
                    trimmed.startsWith("alias agy=") &&
                    trimmed.contains("--dangerously-skip-permissions")) {
                    out.append("# [disabled by Termux Ultra Permissions] ").append(line);
                    changed = true;
                } else {
                    out.append(line);
                }
                if (i < lines.length - 1) out.append('\n');
            }
            if (!changed) return false;

            File bak = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".bashrc.bak");
            if (!bak.exists()) {
                writeAtomic(bak, original, 0600);
            }
            writeAtomic(bashrc, out.toString(), 0600);
            return true;
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed cleaning conflicting agy alias: " + e.getMessage());
            return false;
        }
    }

    private void updateDetectedBinarySummary() {
        if (mBinaryPref == null) return;
        File home = new File(TermuxConstants.TERMUX_HOME_DIR_PATH);
        File prefix = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH);
        File localBin = new File(home, ".local/bin/agy");
        File usrBin = new File(prefix, "bin/agy");

        File chosen = null;
        if (localBin.isFile() && localBin.canExecute()) {
            chosen = localBin;
        } else if (usrBin.isFile() && usrBin.canExecute()) {
            chosen = usrBin;
        }

        if (chosen == null) {
            mBinaryPref.setSummary("Not found in ~/.local/bin/agy or $PREFIX/bin/agy");
            return;
        }

        long bytes = chosen.length();
        String sizeStr = bytes >= 1024 * 1024
            ? (bytes / (1024 * 1024)) + " MB (real binary)"
            : (bytes / 1024) + " KB (wrapper detected — may override flags!)";
        mBinaryPref.setSummary(chosen.getAbsolutePath() + " · " + sizeStr);
    }

    private void updateUiForMode(@NonNull String mode) {
        String normalized = normalizeMode(mode);
        if (mModePref != null) {
            switch (normalized) {
                case MODE_AUTO_EDIT:
                    mModePref.setSummary("Auto Edit — auto-approves edits; asks before commands & rm/rmdir");
                    break;
                case MODE_FULL_ACCESS:
                    mModePref.setSummary("Full Access (Caution) — skips all permission prompts");
                    break;
                default:
                    mModePref.setSummary("Ask — strict mode; asks before EVERY tool action & command");
                    break;
            }
        }
        if (mPreviewPref != null) {
            switch (normalized) {
                case MODE_AUTO_EDIT:
                    mPreviewPref.setSummary("agentMode=\"accept-edits\" · toolPermission=\"request-review\" + ask(rm/rmdir)");
                    break;
                case MODE_FULL_ACCESS:
                    mPreviewPref.setSummary("toolPermission=\"always-proceed\" · allowNonWorkspaceAccess=true");
                    break;
                default:
                    mPreviewPref.setSummary("agentMode=\"\" · toolPermission=\"strict\" (overrides auto mode)");
                    break;
            }
        }
    }

    private static String modeLabel(@NonNull String mode) {
        switch (mode) {
            case MODE_AUTO_EDIT: return "Auto Edit";
            case MODE_FULL_ACCESS: return "Full Access";
            default: return "Ask";
        }
    }

    private static String normalizeMode(@NonNull String raw) {
        String trimmed = raw.trim().toLowerCase(Locale.US);
        if (MODE_AUTO_EDIT.equals(trimmed) || "accept-edits".equals(trimmed)) return MODE_AUTO_EDIT;
        if (MODE_FULL_ACCESS.equals(trimmed) || "always-proceed".equals(trimmed)) return MODE_FULL_ACCESS;
        return MODE_ASK;
    }

    public static File getAgentModeFile() {
        return new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".termux/agent-mode");
    }

    public static File getAgySettingsFile() {
        return new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".gemini/antigravity-cli/settings.json");
    }

    public static String readSavedMode() {
        File jsonFile = getAgySettingsFile();
        if (jsonFile.isFile()) {
            try {
                String content = readWholeFile(jsonFile);
                if (!content.trim().isEmpty()) {
                    JSONObject obj = new JSONObject(content);
                    String toolPerm = obj.optString("toolPermission", "strict");
                    String agentMode = obj.optString("agentMode", "");
                    if ("always-proceed".equalsIgnoreCase(toolPerm)) {
                        return MODE_FULL_ACCESS;
                    }
                    if ("strict".equalsIgnoreCase(toolPerm)) {
                        return MODE_ASK;
                    }
                    if ("accept-edits".equalsIgnoreCase(agentMode)) {
                        return MODE_AUTO_EDIT;
                    }
                    return MODE_ASK;
                }
            } catch (Exception e) {
                Logger.logError(LOG_TAG, "Failed reading agy settings.json: " + e.getMessage());
            }
        }

        File file = getAgentModeFile();
        if (!file.isFile()) return MODE_ASK;
        try {
            String line = readWholeFile(file);
            return line.trim().isEmpty() ? MODE_ASK : normalizeMode(line);
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed reading agent-mode: " + e.getMessage());
            return MODE_ASK;
        }
    }

    private static boolean writeAgySettingsJson(@NonNull String mode) {
        File file = getAgySettingsFile();
        File parent = file.getParentFile();
        try {
            if (parent != null && !parent.exists()) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }

            JSONObject obj;
            if (file.isFile()) {
                String existing = readWholeFile(file).trim();
                obj = existing.isEmpty() ? new JSONObject() : new JSONObject(existing);
            } else {
                obj = new JSONObject();
            }

            // Preserve all unrelated keys (trustedWorkspaces, model, custom allow/deny rules)
            obj.put("enableTerminalSandbox", false);

            if (MODE_FULL_ACCESS.equals(mode)) {
                obj.put("agentMode", "accept-edits");
                obj.put("toolPermission", "always-proceed");
                obj.put("artifactReviewPolicy", "always-proceed");
                obj.put("allowNonWorkspaceAccess", true);
                updateAskGuards(obj, false);
            } else if (MODE_AUTO_EDIT.equals(mode)) {
                obj.put("agentMode", "accept-edits");
                obj.put("toolPermission", "request-review");
                obj.put("artifactReviewPolicy", "asks-for-review");
                obj.put("allowNonWorkspaceAccess", false);
                updateAskGuards(obj, true);
            } else {
                // Strict overrides auto mode AND allow rules — prompts before every tool action
                obj.put("agentMode", "");
                obj.put("toolPermission", "strict");
                obj.put("artifactReviewPolicy", "asks-for-review");
                obj.put("allowNonWorkspaceAccess", false);
                updateAskGuards(obj, false);
            }

            writeAtomic(file, obj.toString(2) + "\n", 0600);
            return true;
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed writing agy settings.json: " + e.getMessage());
            return false;
        }
    }

    private static void updateAskGuards(@NonNull JSONObject root, boolean addRmGuards) throws Exception {
        JSONObject perms = root.optJSONObject("permissions");
        if (perms == null) {
            if (!addRmGuards) return;
            perms = new JSONObject();
        }

        JSONArray oldAsk = perms.optJSONArray("ask");
        JSONArray newAsk = new JSONArray();
        if (oldAsk != null) {
            for (int i = 0; i < oldAsk.length(); i++) {
                String entry = oldAsk.optString(i, "");
                if (!entry.isEmpty() && !AUTO_EDIT_ASK_GUARDS.contains(entry)) {
                    newAsk.put(entry);
                }
            }
        }
        if (addRmGuards) {
            for (String guard : AUTO_EDIT_ASK_GUARDS) {
                newAsk.put(guard);
            }
        }

        if (newAsk.length() > 0) {
            perms.put("ask", newAsk);
        } else {
            perms.remove("ask");
        }

        if (perms.length() > 0) {
            root.put("permissions", perms);
        } else {
            root.remove("permissions");
        }
    }

    private static boolean writeAgentModeFile(@NonNull String mode) {
        File file = getAgentModeFile();
        File parent = file.getParentFile();
        try {
            if (parent != null && !parent.exists()) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            writeAtomic(file, normalizeMode(mode) + "\n", 0644);
            return true;
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed writing agent-mode: " + e.getMessage());
            return false;
        }
    }

    private static String readWholeFile(@NonNull File file) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    private static void writeAtomic(@NonNull File target, @NonNull String content, int mode) throws Exception {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
            fos.getFD().sync();
        }
        try {
            Os.chmod(tmp.getAbsolutePath(), mode);
        } catch (Exception ignored) {}
        if (!tmp.renameTo(target)) {
            try (FileOutputStream fos = new FileOutputStream(target)) {
                fos.write(content.getBytes(StandardCharsets.UTF_8));
                fos.getFD().sync();
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            try {
                Os.chmod(target.getAbsolutePath(), mode);
            } catch (Exception ignored) {}
        }
    }
}
