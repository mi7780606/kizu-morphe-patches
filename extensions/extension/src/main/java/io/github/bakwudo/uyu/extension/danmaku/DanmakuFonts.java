package io.github.bakwudo.uyu.extension.danmaku;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Typeface;
import android.graphics.fonts.Font;
import android.graphics.fonts.SystemFonts;
import android.net.Uri;
import android.os.Build;
import android.os.LocaleList;
import android.provider.OpenableColumns;
import android.util.LruCache;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.github.bakwudo.uyu.extension.Utils;

/**
 * Fonts for danmaku comments. A font setting is one of:
 * <ul>
 *     <li>empty: the system default font</li>
 *     <li>a family name such as {@code serif}</li>
 *     <li>{@code file:<path>#<collection index>}: a system font file, or a file imported by
 *     the user</li>
 * </ul>
 * No font is bundled with uyu.
 */
public final class DanmakuFonts {
    private static final String FILE_PREFIX = "file:";
    private static final String IMPORT_DIR = "uyu_fonts";
    private static final long MAX_IMPORT_BYTES = 25L * 1024 * 1024;
    private static final int MAX_TABLE_COUNT = 256;
    private static final int MAX_AXIS_COUNT = 64;

    private static final String[][] FAMILIES = {
            {"", "システム標準", "System default"},
            {"sans-serif", "ゴシック体（Sans serif）", "Sans serif"},
            {"serif", "明朝体（Serif）", "Serif"},
            {"monospace", "等幅（Monospace）", "Monospace"},
    };

    public static final class Choice {
        public final String value;
        public final String label;

        Choice(String value, String label) {
            this.value = value;
            this.label = label;
        }
    }

    private DanmakuFonts() {
    }

    /** Typefaces by setting and weight. Settings change often while a slider is dragged. */
    private static final LruCache<String, Typeface> typefaces = new LruCache<>(32);
    private static final Map<String, Boolean> weightAxisCache = new ConcurrentHashMap<>();
    private static volatile List<Choice> systemChoicesCache;

    /**
     * @return A typeface for the font setting at the given weight (100 to 900). A font without
     * that weight is drawn in its closest weight, or with synthetic bold.
     */
    public static synchronized Typeface typeface(String value, int weight) {
        String key = weight + ":" + value;
        Typeface typeface = typefaces.get(key);
        if (typeface == null) {
            typeface = createTypeface(value, weight);
            typefaces.put(key, typeface);
        }
        return typeface;
    }

    private static Typeface createTypeface(String value, int weight) {
        Typeface base = null;
        try {
            if (value.startsWith(FILE_PREFIX)) {
                base = fromFile(value, weight);
            } else if (!value.isEmpty()) {
                base = Typeface.create(value, Typeface.NORMAL);
            }
        } catch (Exception ex) {
            Utils.logError("Failed to load danmaku font " + value, ex);
        }
        if (base == null) base = Typeface.DEFAULT;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // Asking for a weight the font does not have makes the text renderer use the
            // closest one, and add synthetic bold when that is 200 or more lighter.
            return Typeface.create(base, weight, false);
        }
        return Typeface.create(base, weight >= 600 ? Typeface.BOLD : Typeface.NORMAL);
    }

    private static Typeface fromFile(String value, int weight) {
        String path = value.substring(FILE_PREFIX.length());
        int collectionIndex = 0;
        int hash = path.lastIndexOf('#');
        if (hash >= 0) {
            try {
                collectionIndex = Integer.parseInt(path.substring(hash + 1));
            } catch (NumberFormatException ignored) {
            }
            path = path.substring(0, hash);
        }

        File file = new File(path);
        if (!file.canRead()) return null;
        Typeface.Builder builder = new Typeface.Builder(file).setTtcIndex(collectionIndex);
        if (hasWeightAxis(file, collectionIndex)) {
            builder.setFontVariationSettings("'wght' " + weight).setWeight(weight);
        }
        return builder.build();
    }

    /**
     * @return true if the font is a variable font with a weight axis. Reads the OpenType
     * table directory and the axes of its 'fvar' table.
     */
    static boolean hasWeightAxis(File file, int collectionIndex) {
        String key = file.getAbsolutePath() + "#" + collectionIndex;
        Boolean cached = weightAxisCache.get(key);
        if (cached != null) return cached;
        boolean result = detectWeightAxis(file, collectionIndex);
        weightAxisCache.put(key, result);
        return result;
    }

    private static boolean detectWeightAxis(File file, int collectionIndex) {
        try (RandomAccessFile font = new RandomAccessFile(file, "r")) {
            long fileLen = font.length();
            if (fileLen < 12) return false;
            long fontOffset = 0;
            if (font.readInt() == 0x74746366 /* ttcf */) {
                if (fileLen < 16) return false;
                font.seek(8);
                int fontCount = font.readInt();
                if (fontCount <= 0 || fontCount > 1024 || collectionIndex < 0 || collectionIndex >= fontCount) {
                    return false;
                }
                long offsetPos = 12L + 4L * collectionIndex;
                if (offsetPos + 4 > fileLen) return false;
                font.seek(offsetPos);
                fontOffset = font.readInt() & 0xFFFFFFFFL;
            }

            if (fontOffset + 12 > fileLen) return false;
            font.seek(fontOffset + 4);
            int tableCount = font.readUnsignedShort();
            if (tableCount <= 0 || tableCount > MAX_TABLE_COUNT) return false;
            for (int i = 0; i < tableCount; i++) {
                long entryPos = fontOffset + 12L + 16L * i;
                if (entryPos + 16 > fileLen) return false;
                font.seek(entryPos);
                int tag = font.readInt();
                font.readInt(); // checksum
                long tableOffset = font.readInt() & 0xFFFFFFFFL;
                if (tag != 0x66766172 /* fvar */) continue;

                if (tableOffset + 12 > fileLen) return false;
                font.seek(tableOffset + 4);
                int axesOffset = font.readUnsignedShort();
                font.readUnsignedShort(); // reserved
                int axisCount = font.readUnsignedShort();
                int axisSize = font.readUnsignedShort();
                if (axisCount <= 0 || axisCount > MAX_AXIS_COUNT || axisSize < 4 || axisSize > 256) {
                    return false;
                }
                for (int axis = 0; axis < axisCount; axis++) {
                    long axisPos = tableOffset + axesOffset + (long) axis * axisSize;
                    if (axisPos + 4 > fileLen) return false;
                    font.seek(axisPos);
                    if (font.readInt() == 0x77676874 /* wght */) return true;
                }
                return false;
            }
        } catch (IOException ex) {
            return false;
        }
        return false;
    }

    /**
     * @return Font families, then imported font files, then system font files. System files
     * are limited to fonts for Latin text and for Chinese, Japanese and Korean, with Japanese
     * fonts first.
     */
    public static List<Choice> choices(Context context) {
        boolean ja = app.morphe.extension.settings.SettingsUi.isJapanese(context);
        List<Choice> choices = new ArrayList<>();
        for (String[] family : FAMILIES) choices.add(new Choice(family[0], ja ? family[1] : family[2]));

        File[] imported = importDir(context).listFiles();
        if (imported != null) {
            List<File> files = new ArrayList<>();
            Collections.addAll(files, imported);
            files.sort((a, b) -> a.getName().compareToIgnoreCase(b.getName()));
            for (File file : files) {
                String fname = file.getName();
                if (!file.isFile() || fname.startsWith(".") || fname.endsWith(".tmp")) continue;
                choices.add(new Choice(FILE_PREFIX + file.getAbsolutePath() + "#0",
                        (ja ? "読み込み済み: " : "Imported: ") + stripExtension(fname)));
            }
        }

        choices.addAll(systemFontChoices());
        return choices;
    }

    private static List<Choice> systemFontChoices() {
        List<Choice> cached = systemChoicesCache;
        if (cached != null) return cached;

        // Setting value to label, in the order found.
        Map<String, String> japanese = new LinkedHashMap<>();
        Map<String, String> others = new LinkedHashMap<>();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            for (Font font : SystemFonts.getAvailableFonts()) {
                File file = font.getFile();
                if (file == null) continue;
                LocaleList locales = font.getLocaleList();
                String language = locales.isEmpty() ? "" : locales.get(0).getLanguage();
                if (!language.isEmpty() && !language.equals("ja")
                        && !language.equals("zh") && !language.equals("ko")) {
                    continue;
                }
                String value = FILE_PREFIX + file.getAbsolutePath() + "#" + font.getTtcIndex();
                String label = stripExtension(file.getName())
                        + (locales.isEmpty() ? "" : " (" + locales.toLanguageTags() + ")");
                (language.equals("ja") ? japanese : others).putIfAbsent(value, label);
            }
        } else {
            File[] files = new File("/system/fonts").listFiles();
            if (files != null) {
                for (File file : files) {
                    String name = file.getName();
                    String lower = name.toLowerCase(Locale.ROOT);
                    if (!lower.endsWith(".ttf") && !lower.endsWith(".otf") && !lower.endsWith(".ttc")) {
                        continue;
                    }
                    String value = FILE_PREFIX + file.getAbsolutePath() + "#0";
                    boolean isJapanese = lower.contains("cjk") || lower.contains("jp");
                    (isJapanese ? japanese : others).putIfAbsent(value, stripExtension(name));
                }
            }
        }

        List<Choice> choices = new ArrayList<>();
        addSorted(choices, japanese);
        addSorted(choices, others);
        List<Choice> result = Collections.unmodifiableList(choices);
        systemChoicesCache = result;
        return result;
    }

    private static void addSorted(List<Choice> choices, Map<String, String> fonts) {
        List<Map.Entry<String, String>> entries = new ArrayList<>(fonts.entrySet());
        entries.sort((a, b) -> a.getValue().compareToIgnoreCase(b.getValue()));
        for (Map.Entry<String, String> entry : entries) {
            choices.add(new Choice(entry.getKey(), entry.getValue()));
        }
    }

    /**
     * @return A short name for the font setting, for the settings screen.
     */
    public static String label(String value) {
        boolean ja = app.morphe.extension.settings.SettingsUi.isJapanese();
        for (String[] family : FAMILIES) {
            if (family[0].equals(value)) return ja ? family[1] : family[2];
        }
        if (value.startsWith(FILE_PREFIX)) {
            String path = value.substring(FILE_PREFIX.length());
            int hash = path.lastIndexOf('#');
            if (hash >= 0) path = path.substring(0, hash);
            return stripExtension(new File(path).getName());
        }
        return value;
    }

    /**
     * Copies a font file picked by the user into the app's own storage.
     *
     * @return The font setting for the copy, or null if Android cannot load the file as a font.
     */
    public static String importFont(Context context, Uri uri) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        String name = displayName(resolver, uri);
        if (name == null || name.trim().isEmpty()) name = "font.ttf";
        name = name.replaceAll("[\\\\/:*?\"<>|]", "_");

        File dir = importDir(context);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create " + dir);
        File target = new File(dir, name);
        File tmp = new File(dir, "." + name + ".tmp");

        try (InputStream in = resolver.openInputStream(uri)) {
            if (in == null) throw new IOException("Cannot open " + uri);
            try (OutputStream out = new FileOutputStream(tmp)) {
                byte[] buffer = new byte[16 * 1024];
                long total = 0;
                int read;
                while ((read = in.read(buffer)) != -1) {
                    total += read;
                    if (total > MAX_IMPORT_BYTES) {
                        throw new IOException("Font file exceeds size limit");
                    }
                    out.write(buffer, 0, read);
                }
            }
        } catch (Throwable ex) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            if (ex instanceof IOException io) throw io;
            if (ex instanceof RuntimeException re) throw re;
            if (ex instanceof Error err) throw err;
            throw new IOException("Failed to import font", ex);
        }

        if (new Typeface.Builder(tmp).build() == null) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return null;
        }

        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            target.delete();
            if (!tmp.renameTo(target)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw new IOException("Cannot replace " + target);
            }
        }

        synchronized (DanmakuFonts.class) {
            // A file imported again under the same name replaces the old one.
            typefaces.evictAll();
            weightAxisCache.remove(target.getAbsolutePath() + "#0");
        }
        return FILE_PREFIX + target.getAbsolutePath() + "#0";
    }

    private static String displayName(ContentResolver resolver, Uri uri) {
        try (Cursor cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) return cursor.getString(0);
        } catch (Exception ex) {
            Utils.logError("Failed to read the font file name", ex);
        }
        return uri.getLastPathSegment();
    }

    private static File importDir(Context context) {
        return new File(context.getFilesDir(), IMPORT_DIR);
    }

    private static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }
}
