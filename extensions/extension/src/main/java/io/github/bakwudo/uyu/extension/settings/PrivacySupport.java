package io.github.bakwudo.uyu.extension.settings;

/**
 * Compatibility facade delegating to {@link app.morphe.extension.settings.PrivacySupport}.
 */
public final class PrivacySupport {
    private PrivacySupport() {}

    public static boolean shouldDisableComscore() {
        return app.morphe.extension.settings.PrivacySupport.shouldDisableComscore();
    }

    public static void beforeCrashReport() {
        app.morphe.extension.settings.PrivacySupport.beforeCrashReport();
    }

    public static boolean shouldDisableCrashReporting() {
        return app.morphe.extension.settings.PrivacySupport.shouldDisableCrashReporting();
    }
}
