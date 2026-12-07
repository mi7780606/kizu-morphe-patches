package app.morphe.extension.twitch.chat;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

import io.github.bakwudo.uyu.extension.settings.KizuSettings;

@SuppressWarnings({"rawtypes", "unchecked"})
public final class ChatPacer {
    private static final String TAG = "KizuChatPacer";

    private static final int HISTORY_BATCH = 30;
    private static final long MAX_DELAY_MS = 1000;
    private static final long MIN_SPACING_MS = 16;
    private static final long OVERLOAD_HOLD_MS = 3000;
    private static final int OVERLOAD_QUEUE = 80;
    private static final long LATE_MS = 200;
    private static final int LATE_LIMIT = 3;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Map<Object, State> STATES = new WeakHashMap<>();
    private static final Map<Class<?>, Method> METHODS = new HashMap<>();
    private static boolean bypass;
    private static boolean broken;

    private ChatPacer() {}

    private static final class Item {
        final Object obj; long due;
        Item(Object obj, long due) { this.obj = obj; this.due = due; }
    }

    private static final class State {
        final WeakReference<Object> adapter;
        final ArrayDeque<Item> queue = new ArrayDeque<>();
        final Runnable tick;
        long lastBatchAt; float avgGapMs = 500f; long lastDue;
        float rate; long windowStart; int windowCount;
        boolean overload; long overloadUntil; int lateCount;
        boolean scheduled; long scheduledAt;

        State(Object a) {
            adapter = new WeakReference<>(a);
            final State self = this;
            tick = new Runnable() { @Override public void run() { onTick(self); } };
        }
    }

    /** 混雑時にまとめて流す間隔 */
    private static final long BUSY_CHUNK_MS = 200;
    /** 激流・過負荷時にまとめて流す間隔と1バッチあたりの最大保持件数（古い溢れ分を捨ててUIスレッドを守る） */
    private static final long FLOOD_CHUNK_MS = 250;
    private static final int FLOOD_MAX_BATCH = 20;

    public static boolean intercept(Object adapter, List list) {
        if (bypass || broken || adapter == null || list == null || list.isEmpty()) return false;
        if (Looper.myLooper() != Looper.getMainLooper()) return false;

        long now = SystemClock.uptimeMillis();
        State s;
        int level;
        boolean smoothEnabled = true;
        try {
            smoothEnabled = KizuSettings.SMOOTH_CHAT.get();
        } catch (Throwable ignored) {}

        try {
            s = STATES.get(adapter);
            if (s == null) { s = new State(adapter); STATES.put(adapter, s); }
            if (list.size() < HISTORY_BATCH) ChatFlow.recordFromUi(list.size());
            level = ChatFlow.level();

            // なめらかチャットOFFかつ通常〜混雑時は従来通りそのままTwitchへ渡す（激流・過負荷時のみUI保護ガードを作動）
            if (!smoothEnabled && level < ChatFlow.FLOOD && !s.overload) {
                if (!s.queue.isEmpty()) flush(s);
                ChatSmoothScroll.setSuspended(false);
                return false;
            }

            applyLevel(s, level, now);
            // 入室直後の過去ログ一括読み込みは激流・過負荷時も含めて即時スルーし、古いキューを破棄する
            if (list.size() >= HISTORY_BATCH) {
                MAIN.removeCallbacks(s.tick);
                s.scheduled = false;
                s.queue.clear();
                s.lastDue = 0;
                return false;
            }
            if (level == ChatFlow.NORMAL && !s.overload) learnGap(s, now);
        } catch (Throwable t) { fail("intercept failed", t); return false; }

        try {
            if (level >= ChatFlow.FLOOD || s.overload) {
                enqueueFlood(s, list, now);
            } else if (level == ChatFlow.BUSY) {
                enqueueChunk(s, list, now);
                if (s.queue.size() > OVERLOAD_QUEUE) {
                    enterOverload(s, now);
                    trimQueueToLatest(s, FLOOD_MAX_BATCH, now);
                }
            } else {
                enqueue(s, list, now);
                if (s.queue.size() > OVERLOAD_QUEUE) {
                    enterOverload(s, now);
                    trimQueueToLatest(s, FLOOD_MAX_BATCH, now);
                }
            }
            ensureTick(s, now);
        } catch (Throwable t) { fail("enqueue failed", t); flush(s); }
        return true;
    }

    /** 流速メーターの段階に合わせる。混雑以上ではスクロール効果を止める */
    private static void applyLevel(State s, int level, long now) {
        if (level >= ChatFlow.BUSY || s.overload) {
            ChatSmoothScroll.setSuspended(true);
        } else {
            ChatSmoothScroll.setSuspended(false);
        }
        if (s.overload && now >= s.overloadUntil && level < ChatFlow.FLOOD) {
            s.overload = false; s.lateCount = 0;
            if (level < ChatFlow.BUSY) ChatSmoothScroll.setSuspended(false);
            Log.i(TAG, "overload off");
        }
    }

    /** 混雑時: 次の 0.2 秒の区切りでまとめて流す */
    private static void enqueueChunk(State s, List list, long now) {
        long due = s.queue.isEmpty() ? now + BUSY_CHUNK_MS : Math.max(now, s.lastDue);
        for (int i = 0; i < list.size(); i++) s.queue.addLast(new Item(list.get(i), due));
        s.lastDue = due;
    }

    /** 激流・過負荷時: 0.25秒単位で最新 FLOOD_MAX_BATCH 件だけを残し、溢れた中間ログを間引いてUIスレッドの詰まりとOOMを防ぐ */
    private static void enqueueFlood(State s, List list, long now) {
        long due = s.queue.isEmpty() ? now + FLOOD_CHUNK_MS : Math.max(now, s.lastDue);
        int size = list.size();
        int start = Math.max(0, size - FLOOD_MAX_BATCH);
        for (int i = start; i < size; i++) {
            s.queue.addLast(new Item(list.get(i), due));
        }
        trimQueueToLatest(s, FLOOD_MAX_BATCH, now);
        s.lastDue = s.queue.isEmpty() ? now : s.queue.peekLast().due;
    }

    private static void trimQueueToLatest(State s, int maxItems, long now) {
        boolean trimmed = false;
        while (s.queue.size() > maxItems) {
            s.queue.pollFirst();
            trimmed = true;
        }
        if (trimmed && !s.queue.isEmpty()) {
            for (Item it : s.queue) {
                if (it.due > now) it.due = now;
            }
            s.lastDue = now;
            if (s.scheduled && s.scheduledAt > now) {
                MAIN.removeCallbacks(s.tick);
                s.scheduled = false;
            }
        }
    }

    private static void enterOverload(State s, long now) {
        if (!s.overload) Log.i(TAG, "overload on (queue=" + s.queue.size() + ")");
        s.overload = true; s.overloadUntil = now + OVERLOAD_HOLD_MS;
        ChatSmoothScroll.setSuspended(true);
    }

    private static void learnGap(State s, long now) {
        if (s.lastBatchAt != 0) {
            long gap = now - s.lastBatchAt;
            if (gap < 3000) { float g = Math.max(50f, Math.min(2000f, gap)); s.avgGapMs = s.avgGapMs * 0.7f + g * 0.3f; }
        }
        s.lastBatchAt = now;
    }

    private static void enqueue(State s, List list, long now) {
        int n = list.size();
        long spacing = Math.max(MIN_SPACING_MS, (long) (s.avgGapMs / n));
        boolean immediate = s.queue.isEmpty() && s.lastDue <= now;
        long base = immediate ? now : Math.max(now, s.lastDue + spacing);
        long limit = now + MAX_DELAY_MS;
        long due = base;
        for (int i = 0; i < n; i++) {
            due = Math.min(base + spacing * i, limit);
            s.queue.addLast(new Item(list.get(i), due));
        }
        s.lastDue = due;
    }

    private static void onTick(State s) {
        s.scheduled = false;
        long now = SystemClock.uptimeMillis();
        try {
            if (now - s.scheduledAt > LATE_MS) {
                if (++s.lateCount >= LATE_LIMIT) {
                    enterOverload(s, now);
                    trimQueueToLatest(s, FLOOD_MAX_BATCH, now);
                }
            } else if (s.lateCount > 0) {
                s.lateCount--;
            }
            ArrayList out = new ArrayList();
            while (!s.queue.isEmpty() && s.queue.peekFirst().due <= now) out.add(s.queue.pollFirst().obj);
            if (out.size() > FLOOD_MAX_BATCH && (s.overload || ChatFlow.level() >= ChatFlow.FLOOD)) {
                out = new ArrayList(out.subList(out.size() - FLOOD_MAX_BATCH, out.size()));
            }
            if (!out.isEmpty()) deliver(s, out);
            ensureTick(s, now);
        } catch (Throwable t) { fail("tick failed", t); flush(s); }
    }

    private static void ensureTick(State s, long now) {
        if (s.scheduled || s.queue.isEmpty()) return;
        long delay = Math.max(0L, s.queue.peekFirst().due - now);
        s.scheduled = true; s.scheduledAt = now + delay;
        MAIN.postDelayed(s.tick, delay);
    }

    private static void flush(State s) {
        MAIN.removeCallbacks(s.tick); s.scheduled = false;
        if (s.queue.isEmpty()) return;
        ArrayList out = new ArrayList(s.queue.size());
        for (Item it : s.queue) out.add(it.obj);
        s.queue.clear(); s.lastDue = 0;
        deliver(s, out);
    }

    private static void deliver(State s, ArrayList out) {
        Object a = s.adapter.get();
        if (a == null) { s.queue.clear(); return; }
        try {
            Method m = METHODS.get(a.getClass());
            if (m == null) { m = a.getClass().getMethod("w", List.class); METHODS.put(a.getClass(), m); }
            bypass = true;
            try { m.invoke(a, out); } finally { bypass = false; }
            ChatSmoothScroll.markDelivered();
        } catch (Throwable t) { fail("deliver failed", t); s.queue.clear(); }
    }

    private static void fail(String msg, Throwable t) { broken = true; Log.e(TAG, msg, t); }
}