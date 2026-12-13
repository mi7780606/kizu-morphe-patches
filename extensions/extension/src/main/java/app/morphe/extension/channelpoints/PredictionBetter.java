package app.morphe.extension.channelpoints;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import app.morphe.extension.KizuRuntime;
import app.morphe.extension.Utils;
import io.github.bakwudo.uyu.extension.settings.KizuSettings;
import io.github.bakwudo.uyu.extension.settings.Setting;

/** 視聴中チャンネルの予想（賭け）に、設定した番号・ポイントで自動参加する */
public final class PredictionBetter {
    private static final String TAG = "KizuPrediction";
    private static final long POLL_MS = 10_000L;
    private static final String GQL_URL = "https://gql.twitch.tv/gql";
    private static final String CLIENT_ID = "kd1unb4b3q4t58fwlpcbzcbnm76a8fp";

    private static final String DONE_PREFS = "kizu_prediction_cache";
    private static final String DONE_KEY = "done_event_ids";
    private static final int DONE_LIMIT = 200;

    private static final String EVENTS_QUERY =
            "query CommunityPointsPredictionQuery($id: ID!) { user(id: $id) { channel {"
            + " self { communityPoints { balance } recentPredictions { event { id } } }"
            + " activePredictionEvents { id status createdAt predictionWindowSeconds title"
            + " outcomes { id title } } } } }";

    private static final String BET_MUTATION =
            "mutation MakeCommunityPointsPredictionMutation($input: MakePredictionInput!) {"
            + " makePrediction(input: $input) { error { code maxPointsPerEvent userPointsSpent }"
            + " prediction { id points outcome { id } } } }";

    private static final Set<String> DONE = Collections.synchronizedSet(Collections.newSetFromMap(
            new LinkedHashMap<String, Boolean>() {
                @Override protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) {
                    return size() > DONE_LIMIT;
                }
            }));
    private static volatile boolean doneCacheLoaded;

    private static Context appContext;
    private static ScheduledFuture<?> pollFuture;
    private static final AtomicBoolean tickInFlight = new AtomicBoolean(false);
    private static boolean listenerRegistered;
    private static final SharedPreferences.OnSharedPreferenceChangeListener PREF_LISTENER =
            (prefs, key) -> {
                if (key == null || KizuSettings.PREDICTION_AUTO.key.equals(key)) {
                    syncSchedule();
                }
            };

    private PredictionBetter() {}

    public static synchronized void start(Context context) {
        if (context == null) return;
        appContext = context.getApplicationContext();
        if (!listenerRegistered) {
            listenerRegistered = true;
            Setting.addChangeListener(PREF_LISTENER);
        }
        syncSchedule();
    }

    private static synchronized void syncSchedule() {
        if (appContext == null) return;
        boolean enabled = false;
        try {
            enabled = KizuSettings.PREDICTION_AUTO.get();
        } catch (Throwable ignored) {}

        if (!enabled) {
            if (pollFuture != null) {
                pollFuture.cancel(false);
                pollFuture = null;
            }
            return;
        }
        if (pollFuture != null) return;
        final Context app = appContext;
        pollFuture = KizuRuntime.scheduler().scheduleWithFixedDelay(() -> {
            try {
                if (!KizuSettings.PREDICTION_AUTO.get() || !Utils.isAppInForeground()) return;
            } catch (Throwable ignored) {
                return;
            }
            if (!tickInFlight.compareAndSet(false, true)) return;
            try {
                KizuRuntime.ioExecutor().execute(() -> {
                    try {
                        if (KizuSettings.PREDICTION_AUTO.get() && Utils.isAppInForeground()) {
                            tick(app);
                        }
                    } catch (Throwable e) {
                        Log.e(TAG, "tick failed", e);
                    } finally {
                        tickInFlight.set(false);
                    }
                });
            } catch (Throwable e) {
                tickInFlight.set(false);
            }
        }, 0L, POLL_MS, TimeUnit.MILLISECONDS);
    }

    private static void tick(Context context) throws Exception {
        String channelId = ChannelPoints.currentChannelId();
        if (channelId == null) return;
        String token = KizuRuntime.readAuthToken(context);
        if (token.isEmpty()) return;

        JSONObject req = new JSONObject()
                .put("operationName", "CommunityPointsPredictionQuery")
                .put("variables", new JSONObject().put("id", channelId))
                .put("query", EVENTS_QUERY);
        JSONObject res = parse(post(token, req.toString()));
        if (res == null) return;
        JSONObject data = res.optJSONObject("data");
        JSONObject user = data == null ? null : data.optJSONObject("user");
        JSONObject channel = user == null ? null : user.optJSONObject("channel");
        if (channel == null) return;

        Set<String> alreadyBet = new HashSet<>();
        int balance = -1;
        JSONObject self = channel.optJSONObject("self");
        if (self != null) {
            JSONObject cp = self.optJSONObject("communityPoints");
            if (cp != null) balance = cp.optInt("balance", -1);
        }
        JSONArray recent = self == null ? null : self.optJSONArray("recentPredictions");
        if (recent != null) {
            for (int i = 0; i < recent.length(); i++) {
                JSONObject p = recent.optJSONObject(i);
                JSONObject pEvent = p == null ? null : p.optJSONObject("event");
                String eid = pEvent == null ? "" : pEvent.optString("id", "");
                if (!eid.isEmpty() && !"null".equals(eid)) {
                    alreadyBet.add(eid);
                    markDone(context, eid);
                }
            }
        }

        JSONArray events = channel.optJSONArray("activePredictionEvents");
        if (events == null) return;

        for (int i = 0; i < events.length(); i++) {
            JSONObject ev = events.optJSONObject(i);
            if (ev == null) continue;
            String eventId = ev.optString("id", "");
            if (eventId.isEmpty() || "null".equals(eventId)) continue;
            if (alreadyBet.contains(eventId) || isDone(context, eventId)) continue;
            if (!"ACTIVE".equalsIgnoreCase(ev.optString("status", ""))) continue;
            JSONArray outcomes = ev.optJSONArray("outcomes");
            if (outcomes == null || outcomes.length() == 0) continue;

            int index = Math.max(1, KizuSettings.PREDICTION_OUTCOME.get());
            if (index > outcomes.length()) index = outcomes.length();
            JSONObject outcome = outcomes.optJSONObject(index - 1);
            if (outcome == null) continue;
            if (balance == 0) continue;
            int points = Math.min(250_000, Math.max(1, KizuSettings.PREDICTION_POINTS.get()));
            if (balance > 0 && points > balance) {
                points = balance;
            }
            bet(context, token, eventId, outcome.optString("id", ""), points, true);
        }
    }

    private static void bet(Context context, String token, String eventId, String outcomeId,
                            int points, boolean allowMaxRetry) throws Exception {
        if (outcomeId.isEmpty() || points < 1) return;
        String tvToken = KizuSettings.TV_TOKEN.get().trim();
        if (!tvToken.isEmpty()) {
            String[] tvRes = TvBet.autoBetWithTvToken(eventId, outcomeId, points);
            if ("ok".equals(tvRes[0]) || "done".equals(tvRes[0])) {
                markDone(context, eventId);
                Log.i(TAG, "tv auto-bet finished: " + tvRes[0] + " (" + tvRes[1] + ") event=" + eventId);
                return;
            }
            if ("retry".equals(tvRes[0])) {
                return;
            }
            // Fall through to mobile attempt only if TV token became invalid/empty.
        }

        String txId = UUID.nameUUIDFromBytes(
                ("kizu-pred:" + eventId + ":" + points).getBytes(StandardCharsets.UTF_8)).toString();
        JSONObject input = new JSONObject()
                .put("eventID", eventId)
                .put("outcomeID", outcomeId)
                .put("points", points)
                .put("transactionID", txId);
        JSONObject req = new JSONObject()
                .put("operationName", "MakeCommunityPointsPredictionMutation")
                .put("variables", new JSONObject().put("input", input))
                .put("query", BET_MUTATION);
        JSONObject res = parse(post(token, req.toString()));
        if (res == null) return;
        JSONArray gqlErrors = res.optJSONArray("errors");
        if (gqlErrors != null && gqlErrors.length() > 0) {
            Log.i(TAG, "bet gql errors event=" + eventId + " count=" + gqlErrors.length());
            markDone(context, eventId);
            return;
        }
        JSONObject data = res.optJSONObject("data");
        JSONObject mp = data == null ? null : data.optJSONObject("makePrediction");
        if (mp == null) return;
        JSONObject err = mp.optJSONObject("error");
        if (err != null) {
            String code = err.optString("code", "");
            int max = err.optInt("maxPointsPerEvent", 0);
            int spent = err.optInt("userPointsSpent", 0);
            if (allowMaxRetry && max > 0 && points > max - spent && max - spent > 0
                    && !"DUPLICATE_PREDICTION".equals(code)) {
                Log.i(TAG, "retry with max " + (max - spent));
                bet(context, token, eventId, outcomeId, max - spent, false);
                return;
            }
            Log.i(TAG, "bet error " + code + " event=" + eventId);
            markDone(context, eventId);
            return;
        }
        markDone(context, eventId);
        Log.i(TAG, "bet ok event=" + eventId + " points=" + points);
    }

    private static boolean isDone(Context context, String eventId) {
        ensureDoneCacheLoaded(context);
        return DONE.contains(eventId);
    }

    private static void markDone(Context context, String eventId) {
        if (eventId == null || eventId.isEmpty()) return;
        ensureDoneCacheLoaded(context);
        boolean added;
        JSONArray snapshot = null;
        synchronized (DONE) {
            added = DONE.add(eventId);
            if (added && context != null) {
                snapshot = new JSONArray();
                for (String id : DONE) snapshot.put(id);
            }
        }
        if (snapshot != null && context != null) {
            try {
                context.getSharedPreferences(DONE_PREFS, Context.MODE_PRIVATE)
                        .edit()
                        .putString(DONE_KEY, snapshot.toString())
                        .apply();
            } catch (Throwable ignored) {}
        }
    }

    private static void ensureDoneCacheLoaded(Context context) {
        if (doneCacheLoaded || context == null) return;
        synchronized (DONE) {
            if (doneCacheLoaded) return;
            doneCacheLoaded = true;
            try {
                String raw = context.getSharedPreferences(DONE_PREFS, Context.MODE_PRIVATE)
                        .getString(DONE_KEY, "");
                if (raw != null && !raw.isEmpty()) {
                    JSONArray arr = new JSONArray(raw);
                    List<String> ids = new ArrayList<>(arr.length());
                    for (int i = 0; i < arr.length(); i++) {
                        String id = arr.optString(i, "");
                        if (!id.isEmpty() && !"null".equals(id)) ids.add(id);
                    }
                    for (String id : ids) DONE.add(id);
                }
            } catch (Throwable ignored) {}
        }
    }

    private static String post(String token, String body) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(GQL_URL).openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(7000);
            c.setReadTimeout(10000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Client-ID", CLIENT_ID);
            c.setRequestProperty("Authorization", "OAuth " + token);
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(b.length);
            c.getOutputStream().write(b);
            if (c.getResponseCode() / 100 != 2) {
                drainQuietly(c.getErrorStream());
                return null;
            }
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n, total = 0;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > 512 * 1024) return null;
                    out.write(buf, 0, n);
                }
                return out.toString("UTF-8");
            }
        } catch (Throwable e) {
            Log.i(TAG, "request failed: " + e);
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static void drainQuietly(InputStream stream) {
        if (stream == null) return;
        try (InputStream s = stream) {
            byte[] buf = new byte[1024];
            int total = 0;
            int n;
            while (total < 8192 && (n = s.read(buf)) != -1) total += n;
        } catch (Throwable ignored) {}
    }

    private static JSONObject parse(String s) {
        if (s == null) return null;
        try {
            return new JSONObject(s);
        } catch (Throwable e) {
            return null;
        }
    }
}
