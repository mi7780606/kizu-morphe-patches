package io.github.bakwudo.uyu.extension.settings;

/**
 * Compatibility wrapper sharing canonical state and cache with {@link app.morphe.extension.settings.IntSetting}.
 */
public final class IntSetting extends app.morphe.extension.settings.IntSetting {
    private final app.morphe.extension.settings.IntSetting delegate;

    public IntSetting(String key, int defaultValue, int min, int max) {
        super(key, defaultValue, min, max);
        this.delegate = null;
    }

    public IntSetting(String key, int defaultValue) {
        this(key, defaultValue, Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    IntSetting(app.morphe.extension.settings.IntSetting delegate) {
        super(delegate.key, delegate.defaultValue, delegate.min, delegate.max, false);
        this.delegate = delegate;
    }

    @Override
    public Integer get() {
        return delegate != null ? delegate.get() : super.get();
    }

    @Override
    public void save(Integer value) {
        if (delegate != null) {
            delegate.save(value);
        } else {
            super.save(value);
        }
    }
}
