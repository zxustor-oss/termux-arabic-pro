package com.termux.app.fragments.settings;

import android.content.Context;
import android.os.Bundle;
import android.widget.Toast;

import androidx.annotation.Keep;
import androidx.preference.Preference;
import androidx.preference.PreferenceDataStore;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.PreferenceManager;

import com.termux.R;
import com.termux.app.TermuxInstaller;
import com.termux.shared.android.PermissionUtils;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;

@Keep
public class TermuxPreferencesFragment extends PreferenceFragmentCompat {

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        Context context = getContext();
        if (context == null) return;

        PreferenceManager preferenceManager = getPreferenceManager();
        preferenceManager.setPreferenceDataStore(TermuxPreferencesDataStore.getInstance(context));

        setPreferencesFromResource(R.xml.termux_preferences, rootKey);

        configureBatteryOptimizationPreference(context);
        configureToolkitPreference(context);
    }

    @Override
    public void onResume() {
        super.onResume();
        Context context = getContext();
        if (context != null) {
            configureBatteryOptimizationPreference(context);
        }
    }

    private void configureBatteryOptimizationPreference(Context context) {
        Preference batteryPref = findPreference("battery_optimization");
        if (batteryPref == null) return;

        boolean exempted = PermissionUtils.checkIfBatteryOptimizationsDisabled(context);
        batteryPref.setSummary(exempted
            ? R.string.termux_battery_optimization_exempted
            : R.string.termux_battery_optimization_restricted);
        batteryPref.setOnPreferenceClickListener(preference -> {
            PermissionUtils.requestDisableBatteryOptimizations(context);
            return true;
        });
    }

    private void configureToolkitPreference(Context context) {
        Preference toolkitPref = findPreference("reinstall_eng_toolkit");
        if (toolkitPref == null) return;

        toolkitPref.setOnPreferenceClickListener(preference -> {
            TermuxInstaller.installEngToolkitIfNeeded(context.getApplicationContext());
            Toast.makeText(context, R.string.termux_reinstall_toolkit_done, Toast.LENGTH_LONG).show();
            return true;
        });
    }

}

class TermuxPreferencesDataStore extends PreferenceDataStore {

    private final Context mContext;
    private final TermuxAppSharedPreferences mPreferences;

    private static TermuxPreferencesDataStore mInstance;

    private TermuxPreferencesDataStore(Context context) {
        mContext = context;
        mPreferences = TermuxAppSharedPreferences.build(context, true);
    }

    public static synchronized TermuxPreferencesDataStore getInstance(Context context) {
        if (mInstance == null) {
            mInstance = new TermuxPreferencesDataStore(context);
        }
        return mInstance;
    }

    @Override
    public void putBoolean(String key, boolean value) {
        if (mPreferences == null || key == null) return;

        switch (key) {
            case "restore_sessions_on_restart":
                mPreferences.setRestoreSessionsOnRestart(value);
                break;
            case "auto_wakelock_enabled":
                mPreferences.setAutoWakeLockEnabled(value);
                break;
            default:
                break;
        }
    }

    @Override
    public boolean getBoolean(String key, boolean defValue) {
        if (mPreferences == null || key == null) return defValue;

        switch (key) {
            case "restore_sessions_on_restart":
                return mPreferences.shouldRestoreSessionsOnRestart();
            case "auto_wakelock_enabled":
                return mPreferences.isAutoWakeLockEnabled();
            default:
                return defValue;
        }
    }

}
