package app.morphe.extension.twitch.chat;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.SystemClock;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.SpannedString;
import android.text.style.LineBackgroundSpan;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import app.morphe.extension.KizuRuntime;
import io.github.bakwudo.uyu.extension.settings.Settings;

/**
 * Detects Twitch's own local-user MentionToken and highlights the complete chat line.
 * Caches reflection paths per concrete class to avoid per-message graph walks and toString() allocations.
 */
public final class MentionSupport {
    private static final Object LOCK = new Object();
    /**
     * Stores ONLY the primitive identity hash of a mentioning message (never the model object itself!),
     * breaking the WeakHashMap value->ClickableSpan->ChatPresenter->RecyclerView->TextView leak cycle.
     */
    private static final int MAX_SOUND_PLAYED_IDS = 256;
    private static final Map<TextView, Integer> MENTION_IDS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Integer, Boolean> SOUND_PLAYED_IDS =
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Integer, Boolean> eldest) {
                    return size() > MAX_SOUND_PLAYED_IDS;
                }
            };
    private static volatile long lastSoundAtMs = Long.MIN_VALUE;

    private static final Field[] EMPTY_PATH = new Field[0];
    private static final Field NO_BOOLEAN_FIELD;
    private static final ConcurrentHashMap<Class<?>, Field[]> LIVE_MESSAGE_PATHS =
            new ConcurrentHashMap<>();
    private static final java.util.Set<Class<?>> LIVE_MESSAGE_CLASSES =
            ConcurrentHashMap.newKeySet();
    private static final java.util.Set<Class<?>> NO_LIVE_MESSAGE_MODELS =
            ConcurrentHashMap.newKeySet();
    private static final ConcurrentHashMap<Class<?>, Field> TOKEN_LIST_FIELDS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Class<?>, TokenKind> TOKEN_KINDS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Class<?>, Field> MENTION_LOCAL_USER_FIELDS =
            new ConcurrentHashMap<>();

    static {
        Field sentinel = null;
        try {
            sentinel = MentionSupport.class.getDeclaredField("lastSoundAtMs");
        } catch (NoSuchFieldException ignored) {}
        NO_BOOLEAN_FIELD = sentinel;
    }

    private enum TokenKind {
        MENTION,
        OTHER
    }

    public static final int DEFAULT_HIGHLIGHT_COLOR = 0x4D9146FF;

    private static final String LIVE_MESSAGE_PREFIX = "LiveChatMessage(";
    private static final String MENTION_PREFIX = "MentionToken(";
    private static final String[] TOKEN_PREFIXES = {
            MENTION_PREFIX,
            "TextToken(",
            "EmoteToken(",
            "UrlToken(",
            "BitsToken(",
            "CensoredTextToken("
    };

    private static final class MarkerSpan {}
    private static final class MentionBar implements LineBackgroundSpan {
        private final int color;

        MentionBar(int color) {
            this.color = color;
        }

        @Override
        public void drawBackground(
                Canvas canvas,
                Paint paint,
                int left,
                int right,
                int top,
                int baseline,
                int bottom,
                CharSequence text,
                int start,
                int end,
                int lineNumber
        ) {
            int previous = paint.getColor();
            paint.setColor(color);
            canvas.drawRect(left, top, right, bottom, paint);
            paint.setColor(previous);
        }
    }

    private MentionSupport() {}

    public static void bind(Object messageModel, TextView textView) {
        if (textView == null) return;
        boolean highlightEnabled = Settings.CHAT_MENTION_HIGHLIGHT.get();
        boolean soundEnabled = Settings.CHAT_MENTION_SOUND.get();
        boolean isMention = (highlightEnabled || soundEnabled)
                && messageModel != null
                && mentionsLocalUser(messageModel);
        synchronized (LOCK) {
            if (isMention) {
                MENTION_IDS.put(textView, System.identityHashCode(messageModel));
            } else {
                MENTION_IDS.remove(textView);
            }
        }
    }

    public static void forget(TextView textView) {
        if (textView == null) return;
        synchronized (LOCK) {
            MENTION_IDS.remove(textView);
        }
    }

    public static void clearAll() {
        synchronized (LOCK) {
            MENTION_IDS.clear();
            SOUND_PLAYED_IDS.clear();
        }
    }

    public static void apply(TextView textView) {
        if (textView == null) return;
        try {
            Integer mentionId;
            synchronized (LOCK) {
                mentionId = MENTION_IDS.get(textView);
            }

            CharSequence current = textView.getText();
            if (current == null || current.length() == 0) return;

            boolean highlightEnabled = Settings.CHAT_MENTION_HIGHLIGHT.get();
            boolean soundEnabled = Settings.CHAT_MENTION_SOUND.get();
            boolean mention = mentionId != null && (highlightEnabled || soundEnabled);

            Spanned spanned = current instanceof Spanned ? (Spanned) current : null;
            MentionBar[] oldBars = spanned == null
                    ? new MentionBar[0]
                    : spanned.getSpans(0, spanned.length(), MentionBar.class);
            MarkerSpan[] oldMarkers = spanned == null
                    ? new MarkerSpan[0]
                    : spanned.getSpans(0, spanned.length(), MarkerSpan.class);

            if (!mention && oldBars.length == 0 && oldMarkers.length == 0) return;

            SpannableStringBuilder out = new SpannableStringBuilder(current);
            for (MentionBar span : oldBars) {
                out.removeSpan(span);
            }
            for (MarkerSpan span : oldMarkers) {
                out.removeSpan(span);
            }

            if (mention && highlightEnabled && out.length() > 0) {
                out.setSpan(
                        new MentionBar(Settings.CHAT_MENTION_HIGHLIGHT_COLOR.get()),
                        0,
                        out.length(),
                        Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                );
                out.setSpan(
                        new MarkerSpan(),
                        0,
                        out.length(),
                        Spannable.SPAN_INCLUSIVE_INCLUSIVE
                );
            }

            textView.setText(new SpannedString(out), TextView.BufferType.SPANNABLE);

            if (mention && soundEnabled) {
                maybePlayMentionSound(textView, mentionId);
            }
        } catch (Throwable ignored) {}
    }

    private static void maybePlayMentionSound(TextView textView, Integer mentionId) {
        if (textView == null || mentionId == null) return;

        long now = SystemClock.uptimeMillis();
        int cooldown = Settings.CHAT_MENTION_SOUND_COOLDOWN_MS.get();
        synchronized (LOCK) {
            if (SOUND_PLAYED_IDS.containsKey(mentionId)) return;
            SOUND_PLAYED_IDS.put(mentionId, Boolean.TRUE);
            if (lastSoundAtMs != Long.MIN_VALUE && now - lastSoundAtMs < cooldown) {
                return;
            }
            lastSoundAtMs = now;
        }

        try {
            KizuRuntime.ioExecutor().execute(() -> {
                ToneGenerator generator = null;
                try {
                    generator = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 75);
                    generator.startTone(ToneGenerator.TONE_PROP_BEEP2, 140);
                    final ToneGenerator toRelease = generator;
                    KizuRuntime.scheduler().schedule(() -> {
                        try { toRelease.release(); } catch (Throwable ignored) {}
                    }, 220L, TimeUnit.MILLISECONDS);
                    generator = null;
                } catch (Throwable ignored) {
                    if (generator != null) {
                        try { generator.release(); } catch (Throwable ignored2) {}
                    }
                }
            });
        } catch (Throwable ignored) {}
    }

    private static boolean mentionsLocalUser(Object model) {
        if (model == null) return false;
        Object liveMessage = resolveLiveMessage(model);
        if (liveMessage == null) return false;

        List<?> tokens = resolveTokenList(liveMessage);
        if (tokens == null) {
            String messageText = safeString(liveMessage);
            return messageText.contains(MENTION_PREFIX) && messageText.contains("isLocalUser=true");
        }

        for (int i = 0, n = tokens.size(); i < n; i++) {
            Object token = tokens.get(i);
            if (token == null) continue;
            Class<?> tokenClass = token.getClass();
            TokenKind kind = TOKEN_KINDS.get(tokenClass);
            if (kind == TokenKind.OTHER) continue;

            if (kind == null) {
                String value = safeString(token);
                kind = value.startsWith(MENTION_PREFIX) ? TokenKind.MENTION : TokenKind.OTHER;
                TOKEN_KINDS.putIfAbsent(tokenClass, kind);
                if (kind != TokenKind.MENTION) continue;
                boolean expected = value.contains("isLocalUser=true");
                cacheLocalUserField(tokenClass, token, expected, value);
                if (expected) return true;
                continue;
            }

            Field localUserField = MENTION_LOCAL_USER_FIELDS.get(tokenClass);
            if (localUserField != null && localUserField != NO_BOOLEAN_FIELD) {
                try {
                    if (Boolean.TRUE.equals(localUserField.get(token))) {
                        return true;
                    }
                    continue;
                } catch (Throwable ignored) {}
            }
            String value = safeString(token);
            boolean expected = value.contains("isLocalUser=true");
            if (localUserField == null) {
                cacheLocalUserField(tokenClass, token, expected, value);
            }
            if (expected) {
                return true;
            }
        }
        return false;
    }

    private static void cacheLocalUserField(Class<?> tokenClass, Object token, boolean expected, String rawStr) {
        if (!rawStr.contains("isLocalUser=")) {
            if (NO_BOOLEAN_FIELD != null) MENTION_LOCAL_USER_FIELDS.putIfAbsent(tokenClass, NO_BOOLEAN_FIELD);
            return;
        }
        Field candidate = null;
        int boolCount = 0;
        for (Class<?> cur = tokenClass; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            try {
                for (Field f : cur.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    if (f.getType() == boolean.class || f.getType() == Boolean.class) {
                        f.setAccessible(true);
                        boolCount++;
                        if ("isLocalUser".equals(f.getName())) {
                            MENTION_LOCAL_USER_FIELDS.putIfAbsent(tokenClass, f);
                            return;
                        }
                        Object val = f.get(token);
                        if (val instanceof Boolean b && b == expected) {
                            candidate = f;
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (boolCount == 1 && candidate != null) {
            MENTION_LOCAL_USER_FIELDS.putIfAbsent(tokenClass, candidate);
        }
    }

    private static Object resolveLiveMessage(Object model) {
        Class<?> modelClass = model.getClass();
        if (NO_LIVE_MESSAGE_MODELS.contains(modelClass)) return null;
        Field[] cachedPath = LIVE_MESSAGE_PATHS.get(modelClass);
        if (cachedPath != null) {
            if (cachedPath.length == 0) return model;
            Object cur = model;
            try {
                for (Field f : cachedPath) {
                    if (cur == null) return null;
                    cur = f.get(cur);
                }
                if (cur != null && LIVE_MESSAGE_CLASSES.contains(cur.getClass())) {
                    return cur;
                }
            } catch (Throwable ignored) {}
        }

        ArrayList<Field> path = new ArrayList<>(3);
        Object found = findLiveMessage(model, 3, new IdentityHashMap<>(), path);
        if (found != null) {
            LIVE_MESSAGE_CLASSES.add(found.getClass());
            LIVE_MESSAGE_PATHS.putIfAbsent(modelClass, path.toArray(new Field[0]));
        } else {
            NO_LIVE_MESSAGE_MODELS.add(modelClass);
        }
        return found;
    }

    private static Object findLiveMessage(
            Object root, int depth, Map<Object, Boolean> seen, List<Field> path) {
        if (root == null || seen.put(root, Boolean.TRUE) != null) return null;

        String rootText = safeString(root);
        if (rootText.startsWith(LIVE_MESSAGE_PREFIX)) return root;
        if (depth <= 0) return null;

        Class<?> type = root.getClass();
        for (Class<?> current = type; current != null && current != Object.class;
             current = current.getSuperclass()) {
            Field[] fields;
            try {
                fields = current.getDeclaredFields();
            } catch (Throwable ignored) {
                continue;
            }

            for (Field field : fields) {
                boolean pushed = false;
                try {
                    if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) {
                        continue;
                    }
                    if (List.class.isAssignableFrom(field.getType())
                            || Map.class.isAssignableFrom(field.getType())
                            || field.getType().isArray()) {
                        continue;
                    }
                    field.setAccessible(true);
                    Object value = field.get(root);
                    if (value == null) continue;

                    path.add(field);
                    pushed = true;
                    if (safeString(value).startsWith(LIVE_MESSAGE_PREFIX)) {
                        return value;
                    }
                    Object nested = findLiveMessage(value, depth - 1, seen, path);
                    if (nested != null) return nested;
                    path.remove(path.size() - 1);
                } catch (Throwable ignored) {
                    if (pushed && !path.isEmpty()) path.remove(path.size() - 1);
                }
            }
        }
        return null;
    }

    private static List<?> resolveTokenList(Object message) {
        Class<?> type = message.getClass();
        Field cached = TOKEN_LIST_FIELDS.get(type);
        if (cached != null) {
            try {
                Object val = cached.get(message);
                return val instanceof List<?> list ? list : null;
            } catch (Throwable ignored) {}
        }

        for (Class<?> current = type; current != null && current != Object.class;
             current = current.getSuperclass()) {
            Field[] fields;
            try {
                fields = current.getDeclaredFields();
            } catch (Throwable ignored) {
                continue;
            }

            for (Field field : fields) {
                try {
                    if (Modifier.isStatic(field.getModifiers())
                            || !List.class.isAssignableFrom(field.getType())) {
                        continue;
                    }
                    field.setAccessible(true);
                    Object value = field.get(message);
                    if (!(value instanceof List<?> list)) continue;
                    int checked = 0;
                    for (Object token : list) {
                        if (token == null) continue;
                        String tokenText = safeString(token);
                        if (startsWithKnownToken(tokenText)) {
                            TOKEN_LIST_FIELDS.putIfAbsent(type, field);
                            return list;
                        }
                        if (++checked >= 3) break;
                    }
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private static boolean startsWithKnownToken(String value) {
        for (String prefix : TOKEN_PREFIXES) {
            if (value.startsWith(prefix)) return true;
        }
        return false;
    }

    private static String safeString(Object value) {
        try {
            return value == null ? "" : String.valueOf(value);
        } catch (Throwable ignored) {
            return "";
        }
    }
}
