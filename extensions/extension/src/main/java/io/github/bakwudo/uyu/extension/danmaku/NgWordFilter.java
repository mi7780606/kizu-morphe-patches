package io.github.bakwudo.uyu.extension.danmaku;

import android.content.SharedPreferences;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

import io.github.bakwudo.uyu.extension.Utils;
import io.github.bakwudo.uyu.extension.settings.KizuSettings;
import io.github.bakwudo.uyu.extension.settings.Setting;

/** 本文がNGワードと完全一致するコメントを、受信した時点でリストから取り除く */
public final class NgWordFilter {
    private static final String TAG = "KizuNgWord";

    private static volatile boolean initialized;
    private static volatile Set<String> cachedWords = Collections.emptySet();
    private static final SharedPreferences.OnSharedPreferenceChangeListener PREF_LISTENER =
            (prefs, key) -> {
                if (key == null || KizuSettings.NG_WORDS.key.equals(key)) {
                    reload();
                }
            };

    private NgWordFilter() {}

    private static Set<String> words() {
        if (!initialized) {
            synchronized (NgWordFilter.class) {
                if (!initialized) {
                    if (Utils.getContext() == null) {
                        return cachedWords;
                    }
                    try {
                        Setting.addChangeListener(PREF_LISTENER);
                        if (reload()) {
                            initialized = true;
                        }
                    } catch (Throwable ignored) {
                        return cachedWords;
                    }
                }
            }
        }
        return cachedWords;
    }

    private static boolean reload() {
        String raw;
        try {
            raw = KizuSettings.NG_WORDS.get();
        } catch (Throwable t) {
            return false;
        }
        if (raw == null || raw.isEmpty()) {
            cachedWords = Collections.emptySet();
            return true;
        }
        Set<String> set = new HashSet<>();
        for (String line : raw.split("\n")) {
            String w = line.trim();
            if (!w.isEmpty()) set.add(w);
        }
        cachedWords = set.isEmpty() ? Collections.emptySet() : set;
        return true;
    }

    /** テキスト単体がNGワードと完全一致するか判定する（マルチ視聴の弾幕フィルタ用） */
    public static boolean matchesPlainText(String text) {
        if (text == null) return false;
        String trimmed = text.trim();
        if (trimmed.isEmpty()) return false;
        Set<String> ng = words();
        return !ng.isEmpty() && ng.contains(trimmed);
    }

    /** DanmakuPatch.onMessagesReceived の先頭から呼ぶ。読み取り専用リストの場合は新しいリストを返す */
    public static List<?> filter(List<?> messages) {
        if (messages == null || messages.isEmpty()) return messages;
        Set<String> ng = words();
        if (ng.isEmpty()) return messages;
        try {
            Iterator<?> it = messages.iterator();
            while (it.hasNext()) {
                String body = body(it.next());
                if (body != null && ng.contains(body)) it.remove();
            }
            return messages;
        } catch (UnsupportedOperationException e) {
            ArrayList<Object> filtered = new ArrayList<>(messages.size());
            for (Object msg : messages) {
                String body = body(msg);
                if (body == null || !ng.contains(body)) {
                    filtered.add(msg);
                }
            }
            return filtered;
        } catch (Throwable t) {
            Log.e(TAG, "filter failed", t);
            return messages;
        }
    }

    private static String body(Object message) {
        Object info = ChatMessages.messageInfo(message);
        List<?> tokens = info == null ? null : ChatMessages.tokens(info);
        if (tokens == null) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = 0, n = tokens.size(); i < n; i++) {
            Object token = tokens.get(i);
            // Any message containing an emote can never exact-match a plain NG word.
            if (ChatMessages.emoteTokenId(token) != null) return null;
            String s = ChatMessages.textTokenText(token);
            if (s == null) s = ChatMessages.mentionTokenText(token);
            if (s == null) s = ChatMessages.urlTokenUrl(token);
            if (s == null) {
                String prefix = ChatMessages.bitsTokenPrefix(token);
                if (prefix != null) s = prefix + ChatMessages.bitsTokenAmount(token);
            }
            if (s != null) sb.append(s);
        }
        return sb.toString().trim();
    }
}
