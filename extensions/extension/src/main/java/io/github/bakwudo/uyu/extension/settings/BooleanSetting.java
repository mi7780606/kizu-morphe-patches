package io.github.bakwudo.uyu.extension.settings;

/**
 * Compatibility wrapper sharing canonical state and cache with {@link app.morphe.extension.settings.BooleanSetting}.
 */
public final class BooleanSetting extends app.morphe.extension.settings.BooleanSetting {
    private final app.morphe.extension.settings.BooleanSetting delegate;

    public BooleanSetting(String key, boolean defaultValue) {
        super(key, defaultValue);
        this.delegate = null;
    }

    BooleanSetting(app.morphe.extension.settings.BooleanSetting delegate) {
        super(delegate.key, delegate.defaultValue, false);
        this.delegate = delegate;
    }

    @Override
    public Boolean get() {
        return delegate != null ? delegate.get() : super.get();
    }

    @Override
    public void save(Boolean value) {
        if (delegate != null) {
            delegate.save(value);
        } else {
            super.save(value);
        }
    }
}
