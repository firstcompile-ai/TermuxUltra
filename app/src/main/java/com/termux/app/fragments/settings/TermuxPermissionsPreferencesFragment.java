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

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Real AI Agent permission mode selector.
 * Writes directly to ~/.gemini/antigravity-cli/settings.json (preserving all existing
 * keys like trustedWorkspaces, model, etc.) AND ~/.termux/agent-mode (for ultra-proot/shims/agy).
 */
@Keep
public class TermuxPermissionsPreferencesFragment extends PreferenceFragmentCompat {

    private static final String LOG_TAG = "TermuxPermissionsPrefs";

    public static final String MODE_ASK = "ask";
    public static final String MODE_AUTO_EDIT = "auto-edit";
    public static final String MODE_FULL_ACCESS = "full-access";

    private ListPreference mModePref;
    private Preference mPreviewPref;

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        Context context = getContext();
        if (context == null) return;

        setPreferencesFromResource(R.xml.termux_permissions_preferences, rootKey);

        mModePref = findPreference("agent_permission_mode");
        mPreviewPref = findPreference("agent_permission_preview");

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
        updateUiForMode(normalized);
        if (okJson) {
            Toast.makeText(context,
                modeLabel(normalized) + " saved to agy settings.json (restart agy or use Shift+Tab inside running session)",
                Toast.LENGTH_LONG).show();
        } else if (okMode) {
            Toast.makeText(context,
                "Saved agent-mode, but failed writing settings.json",
                Toast.LENGTH_LONG).show();
        } else {
            Toast.makeText(context, "Could not save permission mode", Toast.LENGTH_LONG).show();
        }
    }

    private void updateUiForMode(@NonNull String mode) {
        String normalized = normalizeMode(mode);
        if (mModePref != null) {
            switch (normalized) {
                case MODE_AUTO_EDIT:
                    mModePref.setSummary("Auto Edit — auto-approves workspace edits; asks before commands");
                    break;
                case MODE_FULL_ACCESS:
                    mModePref.setSummary("Full Access (Caution) — skips all permission prompts");
                    break;
                default:
                    mModePref.setSummary("Ask — prompts before editing files or running commands");
                    break;
            }
        }
        if (mPreviewPref != null) {
            switch (normalized) {
                case MODE_AUTO_EDIT:
                    mPreviewPref.setSummary("agentMode=\"accept-edits\" · toolPermission=\"request-review\"");
                    break;
                case MODE_FULL_ACCESS:
                    mPreviewPref.setSummary("toolPermission=\"always-proceed\" · allowNonWorkspaceAccess=true");
                    break;
                default:
                    mPreviewPref.setSummary("agentMode=\"\" · toolPermission=\"request-review\"");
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
        // Prefer actual agy settings.json so UI always reflects real agy config
        File jsonFile = getAgySettingsFile();
        if (jsonFile.isFile()) {
            try {
                String content = readWholeFile(jsonFile);
                if (!content.trim().isEmpty()) {
                    JSONObject obj = new JSONObject(content);
                    String toolPerm = obj.optString("toolPermission", "request-review");
                    String agentMode = obj.optString("agentMode", "");
                    if ("always-proceed".equalsIgnoreCase(toolPerm)) {
                        return MODE_FULL_ACCESS;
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

            // Update only permission/execution keys; keep trustedWorkspaces, model, etc. untouched
            if (MODE_FULL_ACCESS.equals(mode)) {
                obj.put("agentMode", "accept-edits");
                obj.put("toolPermission", "always-proceed");
                obj.put("artifactReviewPolicy", "always-proceed");
                obj.put("allowNonWorkspaceAccess", true);
            } else if (MODE_AUTO_EDIT.equals(mode)) {
                obj.put("agentMode", "accept-edits");
                obj.put("toolPermission", "request-review");
                obj.put("artifactReviewPolicy", "asks-for-review");
                obj.put("allowNonWorkspaceAccess", false);
            } else {
                obj.put("agentMode", "");
                obj.put("toolPermission", "request-review");
                obj.put("artifactReviewPolicy", "asks-for-review");
                obj.put("allowNonWorkspaceAccess", false);
            }

            writeAtomic(file, obj.toString(2) + "\n", 0600);
            return true;
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed writing agy settings.json: " + e.getMessage());
            return false;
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
