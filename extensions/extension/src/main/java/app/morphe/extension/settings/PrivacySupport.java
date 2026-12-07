package app.morphe.extension.settings;

public final class PrivacySupport {
    private PrivacySupport() {}

    public static boolean shouldDisableComscore() {
        return Settings.DISABLE_COMSCORE.get();
    }

    public static void beforeCrashReport() {
        boolean disable = Settings.DISABLE_BUGSNAG.get();
        try {
            Class<?> clazz = Class.forName("com.google.firebase.crashlytics.FirebaseCrashlytics");
            Object instance = clazz.getMethod("getInstance").invoke(null);
            clazz.getMethod("setCrashlyticsCollectionEnabled", boolean.class)
                    .invoke(instance, !disable);
            if (disable) {
                try {
                    clazz.getMethod("deleteUnsentReports").invoke(instance);
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    public static boolean shouldDisableCrashReporting() {
        return Settings.DISABLE_BUGSNAG.get();
    }
}
