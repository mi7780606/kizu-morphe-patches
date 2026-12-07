package io.github.bakwudo.uyu.extension.settings;

/**
 * Compatibility wrapper sharing canonical state and cache with {@link app.morphe.extension.settings.StringSetting}.
 */
public final class StringSetting extends app.morphe.extension.settings.StringSetting {
    private final app.morphe.extension.settings.StringSetting delegate;

    public StringSetting(String key, String defaultValue) {
        super(key, defaultValue);
        this.delegate = null;
    }

    StringSetting(app.morphe.extension.settings.StringSetting delegate) {
        super(delegate.key, delegate.defaultValue, false);
        this.delegate = delegate;
    }

    @Override
    public String get() {
        return delegate != null ? delegate.get() : super.get();
    }

    @Override
    public void save(String value) {
        if (delegate != null) {
            delegate.save(value);
        } else {
            super.save(value);
        }
    }
}
