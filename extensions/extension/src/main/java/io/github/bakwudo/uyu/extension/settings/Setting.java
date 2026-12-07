package io.github.bakwudo.uyu.extension.settings;

import android.content.SharedPreferences;

/**
 * Compatibility facade delegating to {@link app.morphe.extension.settings.Setting}.
 */
public abstract class Setting<T> extends app.morphe.extension.settings.Setting<T> {
    public static final String PREFERENCES_NAME = app.morphe.extension.settings.Setting.PREFERENCES_NAME;

    protected Setting(String key, T defaultValue) {
        super(key, defaultValue);
    }

    public static void addChangeListener(SharedPreferences.OnSharedPreferenceChangeListener listener) {
        app.morphe.extension.settings.Setting.addChangeListener(listener);
    }

    public static void removeChangeListener(SharedPreferences.OnSharedPreferenceChangeListener listener) {
        app.morphe.extension.settings.Setting.removeChangeListener(listener);
    }

    public static SharedPreferences preferences() {
        return app.morphe.extension.settings.Setting.preferences();
    }
}
