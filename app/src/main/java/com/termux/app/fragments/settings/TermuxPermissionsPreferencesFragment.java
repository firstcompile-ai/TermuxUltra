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

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * Real AI Agent permission mode selector stored at ~/.termux/agent-mode and
 * consumed automatically by ultra-proot/shims/agy and etc/profile.d/ultra-agent-mode.sh.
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
                    return false; // Wait for explicit confirmation
                }
                applyMode(context, selected);
                return true;
            });
        }
    }

    private void showFullAccessConfirmDialog(@NonNull Context context) {
        new AlertDialog.Builder(context)
            .setTitle("Enable Full Access?")
            .setMessage("Full Access passes --dangerously-skip-permissions to agy and automatically approves ALL file edits and shell commands without asking.\n\nUse only when you trust the workspace and task.")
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
        boolean saved = writeSavedMode(normalized);
        updateUiForMode(normalized);
        if (saved) {
            Toast.makeText(context, "Mode set: " + modeLabel(normalized) + " (next agy launch)", Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(context, "Could not write ~/.termux/agent-mode", Toast.LENGTH_LONG).show();
        }
    }

    private void updateUiForMode(@NonNull String mode) {
        String normalized = normalizeMode(mode);
        if (mModePref != null) {
            switch (normalized) {
                case MODE_AUTO_EDIT:
                    mModePref.setSummary("Auto Edit — auto-approves file edits; asks before commands");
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
                    mPreviewPref.setSummary("agy --mode accept-edits");
                    break;
                case MODE_FULL_ACCESS:
                    mPreviewPref.setSummary("agy --dangerously-skip-permissions");
                    break;
                default:
                    mPreviewPref.setSummary("agy  (asks for approval)");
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
        String trimmed = raw.trim().toLowerCase(java.util.Locale.US);
        if (MODE_AUTO_EDIT.equals(trimmed)) return MODE_AUTO_EDIT;
        if (MODE_FULL_ACCESS.equals(trimmed)) return MODE_FULL_ACCESS;
        return MODE_ASK;
    }

    public static File getAgentModeFile() {
        return new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".termux/agent-mode");
    }

    public static String readSavedMode() {
        File file = getAgentModeFile();
        if (!file.isFile()) return MODE_ASK;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line = br.readLine();
            return line == null ? MODE_ASK : normalizeMode(line);
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed reading agent-mode: " + e.getMessage());
            return MODE_ASK;
        }
    }

    public static boolean writeSavedMode(@NonNull String mode) {
        File file = getAgentModeFile();
        File parent = file.getParentFile();
        try {
            if (parent != null && !parent.exists()) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            try (FileOutputStream fos = new FileOutputStream(file)) {
                fos.write((normalizeMode(mode) + "\n").getBytes(StandardCharsets.UTF_8));
            }
            try {
                //noinspection OctalInteger
                Os.chmod(file.getAbsolutePath(), 0644);
            } catch (Exception ignored) {}
            return true;
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed writing agent-mode: " + e.getMessage());
            return false;
        }
    }
}
