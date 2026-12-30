package app.morphe.extension.settings;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.preference.Preference;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;

/**
 * An ARGB color setting. The row shows a swatch of the color. The dialog offers live preview,
 * preset colors, and a hex field.
 */
@SuppressWarnings("deprecation")
public final class ColorPreference extends Preference {
    /** Niconico's comment colors. Picking one keeps the alpha of the current value. */
    private static final int[] PRESETS = {
            0xFFFFFF, // white
            0xFF0000, // red
            0xFF8080, // pink
            0xFFC000, // orange
            0xFFFF00, // yellow
            0x00FF00, // green
            0x00FFFF, // cyan
            0x0000FF, // blue
            0xC000FF, // purple
            0x000000, // black
    };

    private static final Object SWATCH_TAG = new Object();

    private final IntSetting setting;
    private int value;

    public ColorPreference(Context context, IntSetting setting) {
        super(context);
        this.setting = setting;
        setKey(setting.key);
        setPersistent(true);
        setDefaultValue(setting.defaultValue);
    }

    @Override
    protected void onSetInitialValue(boolean restorePersistedValue, Object defaultValue) {
        value = setting.get();
        setSummary(format(value));
    }

    @Override
    protected View onCreateView(ViewGroup parent) {
        View row = super.onCreateView(parent);
        ViewGroup widgetFrame = row.findViewById(android.R.id.widget_frame);
        if (widgetFrame != null) {
            widgetFrame.removeAllViews();
            View swatch = new View(getContext());
            swatch.setTag(SWATCH_TAG);
            int size = SettingsUi.dp(getContext(), 32);
            widgetFrame.addView(swatch, new ViewGroup.LayoutParams(size, size));
            widgetFrame.setVisibility(View.VISIBLE);
        }
        return row;
    }

    @Override
    protected void onBindView(View view) {
        super.onBindView(view);
        value = setting.get();
        View swatch = view.findViewWithTag(SWATCH_TAG);
        if (swatch != null) swatch.setBackground(swatchDrawable(getContext(), value));
    }

    @Override
    protected void onClick() {
        Context context = getContext();
        if (!TwitchUi.isActivityAlive(context)) return;

        Dialog dlg = new Dialog(context);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout card = new LinearLayout(context);
        card.setTag(TwitchUi.TAG_KIZU_OWN_DIALOG);
        card.setOrientation(LinearLayout.VERTICAL);
        int pad = SettingsUi.dp(context, 18);
        card.setPadding(pad, SettingsUi.dp(context, 16), pad, SettingsUi.dp(context, 12));
        card.setBackground(TwitchUi.roundedRect(
                SettingsUi.surfaceColor(context),
                SettingsUi.dp(context, 16),
                Math.max(1, SettingsUi.dp(context, 0.75f)),
                SettingsUi.borderColor(context)));

        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView titleTv = new TextView(context);
        CharSequence rawTitle = getTitle();
        titleTv.setText(rawTitle == null ? SettingsUi.tr(context, "色の選択", "Pick color") : rawTitle);
        titleTv.setTextColor(SettingsUi.primaryTextColor(context));
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        View liveSwatch = new View(context);
        int previewSize = SettingsUi.dp(context, 28);
        liveSwatch.setBackground(swatchDrawable(context, value));
        header.addView(liveSwatch, new LinearLayout.LayoutParams(previewSize, previewSize));
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hp.bottomMargin = SettingsUi.dp(context, 12);
        card.addView(header, hp);

        EditText hex = TwitchUi.createPillInput(context,
                SettingsUi.tr(context, "#AARRGGBB または #RRGGBB", "#AARRGGBB or #RRGGBB"));
        hex.setSingleLine(true);
        hex.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        hex.setFilters(new InputFilter[]{new InputFilter.LengthFilter(9)});
        hex.setText(format(value));
        hex.setSelection(hex.length());
        hex.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                Integer parsed = s == null ? null : parse(s.toString());
                if (parsed != null) {
                    liveSwatch.setBackground(swatchDrawable(context, parsed));
                }
            }
        });

        GridLayout presets = new GridLayout(context);
        presets.setColumnCount(5);
        int size = SettingsUi.dp(context, 40);
        int margin = SettingsUi.dp(context, 6);
        for (int rgb : PRESETS) {
            View swatch = new View(context);
            swatch.setBackground(TwitchUi.ripple(context, swatchDrawable(context, 0xFF000000 | rgb), size * 0.5f));
            swatch.setOnClickListener(v -> {
                Integer current = parse(hex.getText().toString());
                int alpha = (current == null ? value : current) & 0xFF000000;
                if (alpha == 0) alpha = 0xFF000000;
                int picked = alpha | rgb;
                hex.setText(format(picked));
                hex.setSelection(hex.length());
                liveSwatch.setBackground(swatchDrawable(context, picked));
            });
            GridLayout.LayoutParams params = new GridLayout.LayoutParams();
            params.width = size;
            params.height = size;
            params.setMargins(margin, margin, margin, margin);
            presets.addView(swatch, params);
        }

        LinearLayout.LayoutParams presetsParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        presetsParams.gravity = Gravity.CENTER_HORIZONTAL;
        presetsParams.bottomMargin = SettingsUi.dp(context, 12);
        card.addView(presets, presetsParams);
        card.addView(hex, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout actions = new LinearLayout(context);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ap.topMargin = SettingsUi.dp(context, 14);

        TextView resetBtn = TwitchUi.createGhostButton(
                context, SettingsUi.tr(context, "デフォルト", "Default"), SettingsUi.secondaryTextColor(context));
        resetBtn.setOnClickListener(v -> {
            setValue(setting.defaultValue);
            dlg.dismiss();
        });
        actions.addView(resetBtn);
        actions.addView(new View(context), new LinearLayout.LayoutParams(0, 0, 1f));

        TextView cancelBtn = TwitchUi.createGhostButton(
                context, context.getString(android.R.string.cancel), SettingsUi.secondaryTextColor(context));
        cancelBtn.setOnClickListener(v -> dlg.dismiss());
        actions.addView(cancelBtn);

        TextView okBtn = TwitchUi.createGhostButton(
                context, context.getString(android.R.string.ok), SettingsUi.accentColor(context));
        okBtn.setOnClickListener(v -> {
            Integer color = parse(hex.getText().toString());
            if (color == null) {
                Toast.makeText(context,
                        SettingsUi.tr(context, "#AARRGGBB または #RRGGBB の形式で入力してください",
                                "Enter a hex color in #AARRGGBB or #RRGGBB format"),
                        Toast.LENGTH_SHORT).show();
                return;
            }
            setValue(color);
            dlg.dismiss();
        });
        actions.addView(okBtn);
        card.addView(actions, ap);

        dlg.setContentView(card);
        Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            DisplayMetrics dm = context.getResources().getDisplayMetrics();
            int maxWidth = Math.min(dm.widthPixels - SettingsUi.dp(context, 32), SettingsUi.dp(context, 400));
            w.setLayout(maxWidth, WindowManager.LayoutParams.WRAP_CONTENT);
        }
        dlg.show();
    }

    private void setValue(int color) {
        if (!callChangeListener(color)) return;
        value = color;
        setting.save(color);
        persistInt(color);
        setSummary(format(color));
        notifyChanged();
    }

    /**
     * @return The color for "#AARRGGBB", "#RRGGBB" (opaque), "#ARGB", or "#RGB", with or without #.
     */
    private static Integer parse(String text) {
        if (text == null) return null;
        String hex = text.trim();
        if (hex.startsWith("#")) hex = hex.substring(1);
        if (hex.length() == 3) {
            char r = hex.charAt(0), g = hex.charAt(1), b = hex.charAt(2);
            hex = "FF" + r + r + g + g + b + b;
        } else if (hex.length() == 4) {
            char a = hex.charAt(0), r = hex.charAt(1), g = hex.charAt(2), b = hex.charAt(3);
            hex = "" + a + a + r + r + g + g + b + b;
        }
        if (hex.length() != 6 && hex.length() != 8) return null;
        try {
            long color = Long.parseLong(hex, 16);
            return hex.length() == 6 ? (int) (0xFF000000L | color) : (int) color;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String format(int color) {
        return String.format(Locale.ROOT, "#%08X", color);
    }

    private static GradientDrawable swatchDrawable(Context context, int color) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.OVAL);
        drawable.setColor(color);
        drawable.setStroke(SettingsUi.dp(context, 1), SettingsUi.isDark(context) ? 0xFF808080 : 0xFF606060);
        return drawable;
    }
}
