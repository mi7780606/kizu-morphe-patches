package io.github.bakwudo.uyu.extension.danmaku;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import io.github.bakwudo.uyu.extension.settings.KizuSettings;

/**
 * Turns received chat messages into danmaku comments without regex allocations or redundant seen-id checks.
 */
final class DanmakuMessages {
    private static final long SELF_DUP_WINDOW_MS = 5000L;

    private static final Map<String, Boolean> seenIds = new LinkedHashMap<>(256, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > 2000;
        }
    };

    /**
     * Tracks recent (sender, normalized body) pairs to deduplicate local-echo + server-confirmed
     * deliveries of the user's own messages whose messageIds differ or are null/empty.
     */
    private static final Map<String, Long> recentSenderMessages = new LinkedHashMap<>(256, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > 512;
        }
    };

    /** Fallback for any local echo that arrives without ChatUserInfo; consumed once on match. */
    private static final Map<String, Long> pendingAnonBodies = new LinkedHashMap<>(32, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > 64;
        }
    };

    private DanmakuMessages() {}

    private static final long DUP_WINDOW_MS = 3000;
    private static final int FLOOD_PER_SECOND = 10;
    private static final Map<String, Long> recentBodies = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > 500;
        }
    };
    private static float floodTokens = FLOOD_PER_SECOND;
    private static long floodRefillAt;

    static synchronized void resetFlowState() {
        recentBodies.clear();
        floodTokens = FLOOD_PER_SECOND;
        floodRefillAt = 0;
        synchronized (seenIds) {
            recentSenderMessages.clear();
            pendingAnonBodies.clear();
        }
    }

    /** Deduplicates messages before thinning so replayed batches and local echoes do not duplicate. */
    static List<?> filterNew(List<?> messages) {
        if (messages == null || messages.isEmpty()) return Collections.emptyList();
        long now = android.os.SystemClock.uptimeMillis();
        List<Object> fresh = null;
        synchronized (seenIds) {
            for (int i = 0, n = messages.size(); i < n; i++) {
                Object message = messages.get(i);
                String id = ChatMessages.messageId(message);
                boolean hasId = id != null && !id.isEmpty();
                boolean dup = hasId && seenIds.put(id, Boolean.TRUE) != null;
                if (!dup && isDuplicateSenderMessageLocked(message, now)) {
                    dup = true;
                }
                if (dup) {
                    if (fresh == null) {
                        fresh = new ArrayList<>(n);
                        for (int j = 0; j < i; j++) fresh.add(messages.get(j));
                    }
                } else if (fresh != null) {
                    fresh.add(message);
                }
            }
        }
        return fresh == null ? messages : fresh;
    }

    private static boolean isDuplicateSenderMessageLocked(Object message, long now) {
        Object info = ChatMessages.messageInfo(message);
        if (info == null) return false;
        String body = dedupBody(info);
        if (body == null) return false;

        Object ui = ChatMessages.userInfo(info);
        String uid = normalizeUserId(ui == null ? null : ChatMessages.userId(ui));
        String login = normalizeLower(ui == null ? null : ChatMessages.userName(ui));
        String display = normalizeLower(ui == null ? null : ChatMessages.displayName(ui));

        if (uid == null && login == null && display == null) {
            Long prevAnon = pendingAnonBodies.get(body);
            if (prevAnon != null && now - prevAnon < SELF_DUP_WINDOW_MS) {
                return true;
            }
            pendingAnonBodies.put(body, now);
            return false;
        }

        String kUid = uid != null ? "u:" + uid + '\0' + body : null;
        String kLogin = login != null ? "l:" + login + '\0' + body : null;
        String kDisp = display != null ? "d:" + display + '\0' + body : null;

        boolean dup = isRecentLocked(kUid, now)
                || isRecentLocked(kLogin, now)
                || isRecentLocked(kDisp, now);
        Long anonAnchor = null;
        if (!dup && !pendingAnonBodies.isEmpty()) {
            Long anonAt = pendingAnonBodies.get(body);
            if (anonAt != null) {
                pendingAnonBodies.remove(body);
                if (now - anonAt < SELF_DUP_WINDOW_MS) {
                    dup = true;
                    anonAnchor = anonAt;
                }
            }
        }
        if (dup) {
            // Backfill stronger sender keys without extending the original timestamp window.
            Long anchor = anonAnchor != null ? anonAnchor : oldestRecentLocked(kUid, kLogin, kDisp, now);
            long recordAt = anchor != null ? anchor : now;
            if (kUid != null && !isRecentLocked(kUid, now)) recentSenderMessages.put(kUid, recordAt);
            if (kLogin != null && !isRecentLocked(kLogin, now)) recentSenderMessages.put(kLogin, recordAt);
            return true;
        }

        if (kUid != null) recentSenderMessages.put(kUid, now);
        if (kLogin != null) recentSenderMessages.put(kLogin, now);
        if (kUid == null && kLogin == null && kDisp != null) {
            recentSenderMessages.put(kDisp, now);
        }
        return false;
    }

    private static boolean isRecentLocked(String key, long now) {
        if (key == null) return false;
        Long at = recentSenderMessages.get(key);
        return at != null && now - at < SELF_DUP_WINDOW_MS;
    }

    private static Long oldestRecentLocked(String k1, String k2, String k3, long now) {
        Long best = null;
        if (k1 != null) {
            Long a = recentSenderMessages.get(k1);
            if (a != null && now - a < SELF_DUP_WINDOW_MS) best = a;
        }
        if (k2 != null) {
            Long a = recentSenderMessages.get(k2);
            if (a != null && now - a < SELF_DUP_WINDOW_MS && (best == null || a < best)) best = a;
        }
        if (k3 != null) {
            Long a = recentSenderMessages.get(k3);
            if (a != null && now - a < SELF_DUP_WINDOW_MS && (best == null || a < best)) best = a;
        }
        return best;
    }

    private static String normalizeUserId(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || "0".equals(trimmed) || "-1".equals(trimmed)) return null;
        return trimmed;
    }

    private static String normalizeLower(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed.toLowerCase(Locale.ROOT);
    }

    private static String dedupBody(Object info) {
        List<?> tokens = ChatMessages.tokens(info);
        if (tokens == null || tokens.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        boolean lastWasSpace = true;
        boolean needSpaceBeforeNext = false;
        for (int i = 0, n = tokens.size(); i < n; i++) {
            Object token = tokens.get(i);
            if (token == null) continue;
            String emoteId = ChatMessages.emoteTokenId(token);
            boolean isEmote = emoteId != null;
            String part;
            if (isEmote) {
                String emoteText = ChatMessages.emoteTokenText(token);
                part = (emoteText != null && !emoteText.isEmpty()) ? emoteText : ("\u0001e:" + emoteId);
            } else {
                part = ChatMessages.textTokenText(token);
                if (part == null) part = ChatMessages.mentionTokenText(token);
                if (part == null) part = ChatMessages.urlTokenUrl(token);
                if (part == null) {
                    String prefix = ChatMessages.bitsTokenPrefix(token);
                    if (prefix != null) part = prefix + ChatMessages.bitsTokenAmount(token);
                }
            }
            if (part == null || part.isEmpty()) continue;
            if (isEmote && !lastWasSpace) {
                sb.append(' ');
                lastWasSpace = true;
            }
            for (int j = 0, len = part.length(); j < len; j++) {
                char c = part.charAt(j);
                if (c == '\u200B' || c == '\u200E' || c == '\u200F' || c == '\uFEFF') continue;
                if (Character.isWhitespace(c)) {
                    if (!lastWasSpace) {
                        sb.append(' ');
                        lastWasSpace = true;
                    }
                    needSpaceBeforeNext = false;
                } else {
                    if (needSpaceBeforeNext && !lastWasSpace) {
                        sb.append(' ');
                    }
                    needSpaceBeforeNext = false;
                    sb.append(Character.toLowerCase(c));
                    lastWasSpace = false;
                }
            }
            if (isEmote) {
                needSpaceBeforeNext = true;
            }
        }
        int len = sb.length();
        while (len > 0 && sb.charAt(len - 1) == ' ') len--;
        if (len == 0) return null;
        return len == sb.length() ? sb.toString() : sb.substring(0, len);
    }

    static synchronized List<?> thin(List<?> messages, int level) {
        if (level <= 0 || messages.isEmpty()) return messages;
        long now = android.os.SystemClock.uptimeMillis();
        List<Object> good = new ArrayList<>(messages.size());
        List<Object> weak = new ArrayList<>();
        for (int i = 0, n = messages.size(); i < n; i++) {
            Object message = messages.get(i);
            String body = plainBody(message);
            if (body == null) continue;
            boolean emoteOnly = body.isEmpty();
            boolean dup = false;
            if (!emoteOnly) {
                Long at = recentBodies.get(body);
                dup = at != null && now - at < DUP_WINDOW_MS;
                recentBodies.put(body, now);
            }
            if (emoteOnly || dup) weak.add(message);
            else good.add(message);
        }

        int budget;
        if (level == 1) {
            budget = Math.max(1, (messages.size() + 1) / 2);
        } else {
            if (floodRefillAt == 0) floodRefillAt = now;
            floodTokens = Math.min(FLOOD_PER_SECOND, floodTokens + (now - floodRefillAt) * FLOOD_PER_SECOND / 1000f);
            floodRefillAt = now;
            budget = (int) floodTokens;
            if (budget <= 0) return Collections.emptyList();
        }

        List<Object> out = new ArrayList<>(Math.min(budget, messages.size()));
        pickEvenly(good, budget, out);
        if (out.size() < budget) pickEvenly(weak, budget - out.size(), out);
        if (level >= 2) floodTokens -= out.size();
        return out;
    }

    private static void pickEvenly(List<Object> from, int count, List<Object> out) {
        int n = from.size();
        if (count <= 0 || n == 0) return;
        if (count >= n) { out.addAll(from); return; }
        float step = n / (float) count;
        for (int i = 0; i < count; i++) out.add(from.get(Math.min(n - 1, (int) (i * step))));
    }

    private static String plainBody(Object message) {
        Object info = ChatMessages.messageInfo(message);
        List<?> tokens = info == null ? null : ChatMessages.tokens(info);
        if (tokens == null) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = 0, n = tokens.size(); i < n; i++) {
            Object token = tokens.get(i);
            if (ChatMessages.emoteTokenId(token) != null) continue;
            String s = ChatMessages.textTokenText(token);
            if (s == null) s = ChatMessages.mentionTokenText(token);
            if (s == null) s = ChatMessages.urlTokenUrl(token);
            if (s != null) sb.append(s);
        }
        return sb.toString().trim();
    }

    static List<DanmakuComment> toComments(List<?> messages) {
        List<DanmakuComment> comments = new ArrayList<>(messages.size());
        int maxLength = 0;
        try { maxLength = KizuSettings.DANMAKU_MAX_LENGTH.get(); }
        catch (Throwable ignored) {}
        for (int i = 0, n = messages.size(); i < n; i++) {
            Object message = messages.get(i);
            Object info = ChatMessages.messageInfo(message);
            List<?> tokens = info == null ? null : ChatMessages.tokens(info);
            DanmakuComment comment = tokens == null ? null : toComment(tokens);
            if (comment == null) continue;
            if (maxLength > 0 && length(comment) > maxLength) continue;
            comments.add(comment);
        }
        return comments;
    }

    private static DanmakuComment toComment(List<?> tokens) {
        List<Object> parts = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        for (int i = 0, n = tokens.size(); i < n; i++) {
            Object token = tokens.get(i);
            String emoteId = ChatMessages.emoteTokenId(token);
            if (emoteId != null) {
                addText(parts, text);
                parts.add(new DanmakuComment.Emote(emoteId));
                continue;
            }

            String tokenText = ChatMessages.textTokenText(token);
            if (tokenText == null) tokenText = ChatMessages.mentionTokenText(token);
            if (tokenText == null) tokenText = ChatMessages.urlTokenUrl(token);
            if (tokenText == null) {
                String prefix = ChatMessages.bitsTokenPrefix(token);
                if (prefix != null) tokenText = prefix + ChatMessages.bitsTokenAmount(token);
            }
            if (tokenText != null) text.append(tokenText);
        }
        addText(parts, text);

        trimEnds(parts);
        return parts.isEmpty() ? null : new DanmakuComment(parts.toArray());
    }

    private static int length(DanmakuComment comment) {
        int n = 0;
        for (Object part : comment.parts) {
            if (part instanceof String str) n += str.codePointCount(0, str.length());
            else n += 1;
        }
        return n;
    }

    private static void addText(List<Object> parts, StringBuilder text) {
        int len = text.length();
        if (len == 0) return;
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c != ' ' && Character.isWhitespace(c)) {
                text.setCharAt(i, ' ');
            }
        }
        parts.add(text.toString());
        text.setLength(0);
    }

    private static void trimEnds(List<Object> parts) {
        if (!parts.isEmpty() && parts.get(0) instanceof String first) {
            int start = 0;
            int len = first.length();
            while (start < len && first.charAt(start) == ' ') start++;
            if (start >= len) parts.remove(0);
            else if (start > 0) parts.set(0, first.substring(start));
        }
        int last = parts.size() - 1;
        if (last >= 0 && parts.get(last) instanceof String end) {
            int limit = end.length();
            while (limit > 0 && end.charAt(limit - 1) == ' ') limit--;
            if (limit == 0) parts.remove(last);
            else if (limit < end.length()) parts.set(last, end.substring(0, limit));
        }
    }
}
