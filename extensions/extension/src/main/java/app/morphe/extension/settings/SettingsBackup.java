package app.morphe.extension.settings;

import android.app.Activity;
import android.app.Fragment;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.TypedValue;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import app.morphe.extension.Utils;
import io.github.bakwudo.uyu.extension.settings.KizuSettings;

/**
 * Kizu: 設定のエクスポート / インポート。
 * uyu_settings の中身を型つきの JSON ファイルに保存し、読み込んで戻す。
 */
public final class SettingsBackup {
    public static final int REQUEST_EXPORT = 0x7580;
    public static final int REQUEST_IMPORT = 0x7581;

    private static final String FORMAT = "kizu-settings";
    private static final int VERSION = 1;
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final Set<String> SECRET_KEYS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("kizu_tv_token", "kizu_tv_device_id", "watchlog_api_key")));

    private static volatile Map<String, SettingSpec> knownSettingsCache;

    private static final class SettingSpec {
        final String type;
        final int min;
        final int max;

        SettingSpec(String type, int min, int max) {
            this.type = type;
            this.min = min;
            this.max = max;
        }
    }

    private SettingsBackup() {
    }

    public static void startExport(Fragment fragment) {
        try {
            String name = "kizu-settings-"
                    + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT).format(new Date()) + ".json";
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/json");
            intent.putExtra(Intent.EXTRA_TITLE, name);
            fragment.startActivityForResult(intent, REQUEST_EXPORT);
        } catch (Exception ex) {
            Utils.logError("Settings export: picker failed", ex);
            toast(fragment.getActivity(), SettingsUi.tr(fragment.getActivity(),
                    "ファイル保存画面を開けませんでした", "Could not open file saver"));
        }
    }

    public static void startImport(Fragment fragment) {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES,
                    new String[]{"application/json", "text/plain", "application/octet-stream"});
            fragment.startActivityForResult(intent, REQUEST_IMPORT);
        } catch (Exception ex) {
            Utils.logError("Settings import: picker failed", ex);
            toast(fragment.getActivity(), SettingsUi.tr(fragment.getActivity(),
                    "ファイル選択画面を開けませんでした", "Could not open file picker"));
        }
    }

    /** @return true if the request code belonged to this class. */
    public static boolean onActivityResult(Activity activity, int requestCode, int resultCode, Intent data) {
        if (requestCode != REQUEST_EXPORT && requestCode != REQUEST_IMPORT) return false;
        if (activity == null || resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
            return true;
        }
        Uri uri = data.getData();
        if (requestCode == REQUEST_EXPORT) {
            export(activity, uri);
        } else {
            confirmImport(activity, uri);
        }
        return true;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(Setting.PREFERENCES_NAME, Context.MODE_PRIVATE);
    }

    private static void export(Activity activity, Uri uri) {
        try {
            JSONObject values = new JSONObject();
            for (Map.Entry<String, ?> e : prefs(activity).getAll().entrySet()) {
                String key = e.getKey();
                if (key == null || SECRET_KEYS.contains(key)) continue;
                Object v = e.getValue();
                if (v == null) continue;
                JSONObject item = new JSONObject();
                if (v instanceof Boolean) {
                    item.put("t", "b");
                    item.put("v", v);
                } else if (v instanceof Integer) {
                    item.put("t", "i");
                    item.put("v", v);
                } else if (v instanceof Long) {
                    item.put("t", "l");
                    item.put("v", v);
                } else if (v instanceof Float) {
                    item.put("t", "f");
                    item.put("v", ((Float) v).doubleValue());
                } else if (v instanceof String) {
                    item.put("t", "s");
                    item.put("v", v);
                } else if (v instanceof Set) {
                    JSONArray arr = new JSONArray();
                    for (Object o : (Set<?>) v) arr.put(String.valueOf(o));
                    item.put("t", "ss");
                    item.put("v", arr);
                } else {
                    continue;
                }
                values.put(e.getKey(), item);
            }
            JSONObject root = new JSONObject();
            root.put("format", FORMAT);
            root.put("version", VERSION);
            root.put("exportedAt", System.currentTimeMillis());
            root.put("values", values);

            byte[] bytes = root.toString(2).getBytes(StandardCharsets.UTF_8);
            try (OutputStream out = activity.getContentResolver().openOutputStream(uri, "wt")) {
                if (out == null) throw new IllegalStateException("no output stream");
                out.write(bytes);
            }
            toast(activity, SettingsUi.tr(activity,
                    "設定をエクスポートしました（" + values.length() + "件）",
                    "Exported settings (" + values.length() + " items)"));
        } catch (Exception ex) {
            Utils.logError("Settings export failed", ex);
            toast(activity, SettingsUi.tr(activity,
                    "エクスポートに失敗しました", "Failed to export settings"));
        }
    }

    private static void confirmImport(Activity activity, Uri uri) {
        JSONObject values;
        try {
            values = readValues(activity, uri);
        } catch (Exception ex) {
            Utils.logError("Settings import: read failed", ex);
            toast(activity, SettingsUi.tr(activity,
                    "設定ファイルを読み込めませんでした", "Could not read settings file"));
            return;
        }
        final JSONObject finalValues = values;
        TextView msg = new TextView(activity);
        msg.setText(SettingsUi.tr(activity,
                values.length() + "件の設定を読み込みます。今の設定は上書きされます。",
                "Import " + values.length() + " settings? Current settings will be overwritten."));
        msg.setTextColor(SettingsUi.secondaryTextColor(activity));
        msg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        TwitchUi.showThemedDialog(
                activity,
                SettingsUi.tr(activity, "設定をインポート", "Import settings"),
                msg,
                SettingsUi.tr(activity, "インポート", "Import"),
                () -> apply(activity, finalValues),
                null,
                null,
                activity.getString(android.R.string.cancel));
    }

    private static JSONObject readValues(Context context, Uri uri) throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (InputStream in = context.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IllegalStateException("no input stream");
            byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) > 0) {
                buffer.write(chunk, 0, n);
                if (buffer.size() > MAX_BYTES) throw new IllegalStateException("file too large");
            }
        }
        JSONObject root = new JSONObject(new String(buffer.toByteArray(), StandardCharsets.UTF_8));
        if (!FORMAT.equals(root.optString("format"))) throw new IllegalStateException("not a kizu settings file");
        Object rawVersion = root.opt("version");
        if (!(rawVersion instanceof Number)
                || ((Number) rawVersion).intValue() != VERSION
                || ((Number) rawVersion).doubleValue() != VERSION) {
            throw new IllegalStateException("unsupported settings version: " + rawVersion);
        }
        JSONObject values = root.optJSONObject("values");
        if (values == null) throw new IllegalStateException("no values");
        return sanitizeValues(values);
    }

    private static JSONObject sanitizeValues(JSONObject rawValues) throws Exception {
        Map<String, SettingSpec> known = knownSettings();
        JSONObject sanitized = new JSONObject();
        Iterator<String> keys = rawValues.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (key == null || key.isEmpty() || SECRET_KEYS.contains(key)) continue;
            JSONObject item = rawValues.optJSONObject(key);
            if (item == null || !item.has("v") || item.isNull("v")) continue;
            String t = item.optString("t", "");
            Object val = item.opt("v");
            SettingSpec spec = known.get(key);
            JSONObject clean = new JSONObject();
            if (spec != null) {
                if (!spec.type.equals(t)) continue;
                if ("b".equals(t)) {
                    if (!(val instanceof Boolean)) continue;
                    clean.put("t", "b");
                    clean.put("v", val);
                } else if ("i".equals(t)) {
                    Integer iv = toExactInt(val);
                    if (iv == null || iv < spec.min || iv > spec.max) continue;
                    clean.put("t", "i");
                    clean.put("v", iv);
                } else if ("s".equals(t)) {
                    if (!(val instanceof String)) continue;
                    clean.put("t", "s");
                    clean.put("v", val);
                } else {
                    continue;
                }
            } else {
                switch (t) {
                    case "b":
                        if (!(val instanceof Boolean)) continue;
                        clean.put("t", "b");
                        clean.put("v", val);
                        break;
                    case "i": {
                        Integer iv = toExactInt(val);
                        if (iv == null) continue;
                        clean.put("t", "i");
                        clean.put("v", iv);
                        break;
                    }
                    case "l": {
                        Long lv = toExactLong(val);
                        if (lv == null) continue;
                        clean.put("t", "l");
                        clean.put("v", lv);
                        break;
                    }
                    case "f":
                        if (!(val instanceof Number) || !Double.isFinite(((Number) val).doubleValue())) {
                            continue;
                        }
                        clean.put("t", "f");
                        clean.put("v", ((Number) val).doubleValue());
                        break;
                    case "s":
                        if (!(val instanceof String)) continue;
                        clean.put("t", "s");
                        clean.put("v", val);
                        break;
                    case "ss": {
                        if (!(val instanceof JSONArray)) continue;
                        JSONArray arr = (JSONArray) val;
                        JSONArray copy = new JSONArray();
                        boolean valid = true;
                        for (int i = 0; i < arr.length(); i++) {
                            Object elem = arr.opt(i);
                            if (!(elem instanceof String)) {
                                valid = false;
                                break;
                            }
                            copy.put(elem);
                        }
                        if (!valid) continue;
                        clean.put("t", "ss");
                        clean.put("v", copy);
                        break;
                    }
                    default:
                        continue;
                }
            }
            sanitized.put(key, clean);
        }
        return sanitized;
    }

    private static Integer toExactInt(Object val) {
        if (val instanceof Integer) return (Integer) val;
        if (val instanceof Long) {
            long l = (Long) val;
            return (l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) ? (int) l : null;
        }
        if (val instanceof Number) {
            double d = ((Number) val).doubleValue();
            if (!Double.isFinite(d) || d != Math.rint(d)
                    || d < Integer.MIN_VALUE || d > Integer.MAX_VALUE) {
                return null;
            }
            return (int) d;
        }
        return null;
    }

    private static Long toExactLong(Object val) {
        if (val instanceof Long) return (Long) val;
        if (val instanceof Integer) return ((Integer) val).longValue();
        if (val instanceof Number) {
            double d = ((Number) val).doubleValue();
            if (!Double.isFinite(d) || d != Math.rint(d)
                    || d < Long.MIN_VALUE || d > Long.MAX_VALUE) {
                return null;
            }
            return (long) d;
        }
        return null;
    }

    private static Map<String, SettingSpec> knownSettings() {
        Map<String, SettingSpec> cached = knownSettingsCache;
        if (cached != null) return cached;
        Map<String, SettingSpec> map = new HashMap<>();
        collectSettings(map, Settings.class);
        collectSettings(map, io.github.bakwudo.uyu.extension.settings.Settings.class);
        collectSettings(map, KizuSettings.class);
        Map<String, SettingSpec> unmodifiable = Collections.unmodifiableMap(map);
        knownSettingsCache = unmodifiable;
        return unmodifiable;
    }

    private static void collectSettings(Map<String, SettingSpec> out, Class<?> holder) {
        for (Field f : holder.getFields()) {
            if (!Modifier.isStatic(f.getModifiers())) continue;
            try {
                Object obj = f.get(null);
                if (obj instanceof BooleanSetting) {
                    out.put(((BooleanSetting) obj).key, new SettingSpec("b", 0, 0));
                } else if (obj instanceof IntSetting) {
                    IntSetting s = (IntSetting) obj;
                    out.put(s.key, new SettingSpec("i", s.min, s.max));
                } else if (obj instanceof StringSetting) {
                    out.put(((StringSetting) obj).key, new SettingSpec("s", 0, 0));
                } else if (obj instanceof io.github.bakwudo.uyu.extension.settings.BooleanSetting) {
                    out.put(((io.github.bakwudo.uyu.extension.settings.BooleanSetting) obj).key,
                            new SettingSpec("b", 0, 0));
                } else if (obj instanceof io.github.bakwudo.uyu.extension.settings.IntSetting) {
                    io.github.bakwudo.uyu.extension.settings.IntSetting s =
                            (io.github.bakwudo.uyu.extension.settings.IntSetting) obj;
                    out.put(s.key, new SettingSpec("i", s.min, s.max));
                } else if (obj instanceof io.github.bakwudo.uyu.extension.settings.StringSetting) {
                    out.put(((io.github.bakwudo.uyu.extension.settings.StringSetting) obj).key,
                            new SettingSpec("s", 0, 0));
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static void apply(Activity activity, JSONObject values) {
        try {
            SharedPreferences sp = prefs(activity);
            Map<String, ?> existing = sp.getAll();
            Map<String, Object> preservedSecrets = new HashMap<>();
            for (String secretKey : SECRET_KEYS) {
                Object secretVal = existing.get(secretKey);
                if (secretVal != null) {
                    preservedSecrets.put(secretKey, secretVal);
                }
            }
            SharedPreferences.Editor editor = sp.edit();
            editor.clear();
            int count = 0;
            Iterator<String> keys = values.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if (key == null || SECRET_KEYS.contains(key)) continue;
                JSONObject item = values.optJSONObject(key);
                if (item == null) continue;
                String t = item.optString("t");
                switch (t) {
                    case "b":
                        editor.putBoolean(key, item.getBoolean("v"));
                        break;
                    case "i":
                        editor.putInt(key, item.getInt("v"));
                        break;
                    case "l":
                        editor.putLong(key, item.getLong("v"));
                        break;
                    case "f":
                        editor.putFloat(key, (float) item.getDouble("v"));
                        break;
                    case "s":
                        editor.putString(key, item.getString("v"));
                        break;
                    case "ss": {
                        JSONArray arr = item.getJSONArray("v");
                        Set<String> set = new HashSet<>();
                        for (int i = 0; i < arr.length(); i++) set.add(arr.getString(i));
                        editor.putStringSet(key, set);
                        break;
                    }
                    default:
                        continue;
                }
                count++;
            }
            for (Map.Entry<String, Object> secret : preservedSecrets.entrySet()) {
                putRawPrefValue(editor, secret.getKey(), secret.getValue());
            }
            editor.apply();
            try { SettingsUi.invalidateThemeCache(); } catch (Throwable ignored) {}
            try { app.morphe.extension.player.NetworkQualityManager.onSettingsChanged(); } catch (Throwable ignored) {}
            try { PrivacySupport.beforeCrashReport(); } catch (Throwable ignored) {}
            refreshVisiblePreferenceScreen(activity);
            toast(activity, SettingsUi.tr(activity,
                    "設定をインポートしました（" + count + "件）",
                    "Imported settings (" + count + " items)"));
        } catch (Exception ex) {
            Utils.logError("Settings import: apply failed", ex);
            toast(activity, SettingsUi.tr(activity,
                    "インポートに失敗しました", "Failed to import settings"));
        }
    }

    @SuppressWarnings("deprecation")
    private static void refreshVisiblePreferenceScreen(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        try {
            android.app.FragmentManager fm = activity.getFragmentManager();
            int containerId = activity.getResources().getIdentifier(
                    "fragment_container", "id", activity.getPackageName());
            Fragment active = containerId != 0 ? fm.findFragmentById(containerId) : null;
            if (active instanceof UyuSettingsFragment || active instanceof KizuExtraSettingsFragment) {
                fm.beginTransaction().detach(active).attach(active).commitAllowingStateLoss();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void putRawPrefValue(SharedPreferences.Editor editor, String key, Object val) {
        if (val instanceof Boolean) {
            editor.putBoolean(key, (Boolean) val);
        } else if (val instanceof Integer) {
            editor.putInt(key, (Integer) val);
        } else if (val instanceof Long) {
            editor.putLong(key, (Long) val);
        } else if (val instanceof Float) {
            editor.putFloat(key, (Float) val);
        } else if (val instanceof String) {
            editor.putString(key, (String) val);
        } else if (val instanceof Set) {
            Set<String> copy = new HashSet<>();
            for (Object o : (Set<?>) val) {
                if (o != null) copy.add(String.valueOf(o));
            }
            editor.putStringSet(key, copy);
        }
    }

    private static void toast(Context context, String message) {
        if (context == null) return;
        Toast.makeText(context, message, Toast.LENGTH_LONG).show();
    }
}
