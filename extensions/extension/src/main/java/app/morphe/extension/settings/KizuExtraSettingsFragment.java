package app.morphe.extension.settings;

import android.app.Activity;
import android.app.FragmentManager;
import android.os.Bundle;
import android.preference.Preference;
import android.preference.PreferenceFragment;
import android.preference.PreferenceScreen;
import android.preference.SwitchPreference;
import android.text.InputType;
import android.util.Log;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Toast;
import android.view.View;
import android.widget.TextView;

import java.util.Locale;

import io.github.bakwudo.uyu.extension.settings.KizuSettings;

/** Kizu設定の一覧に「追加機能」を出し、自分で追加した機能のオン・オフ画面を開く */
@SuppressWarnings("deprecation")
public class KizuExtraSettingsFragment extends PreferenceFragment {
    private static final String TAG = "KizuExtraSettings";
    private static final String FRAGMENT_TAG = "kizu_extra_settings";
    private static String titleText(android.content.Context context) {
        return SettingsUi.tr(context, "追加機能", "Extra Features");
    }

    private CharSequence previousTitle;

    public KizuExtraSettingsFragment() {}

    static void addLink(PreferenceFragment owner, PreferenceScreen screen) {
        try {
            android.content.Context ctx = screen.getContext();
            Preference link = TwitchUi.createSectionPreference(ctx);
            link.setTitle(titleText(ctx));
            link.setSummary(SettingsUi.tr(ctx,
                    "自分で追加した機能のオン・オフ",
                    "Toggle additional Kizu features and tuning"));
            link.setOnPreferenceClickListener(clicked -> {
                Activity activity = owner.getActivity();
                if (activity != null) show(activity);
                return true;
            });
            screen.addPreference(link);
        } catch (Throwable t) {
            Log.e(TAG, "add link failed", t);
        }
    }

    private static void show(Activity activity) {
        try {
            FragmentManager fm = activity.getFragmentManager();
            if (fm.findFragmentByTag(FRAGMENT_TAG) != null) return;
            int container = activity.getResources().getIdentifier(
                    "fragment_container", "id", activity.getPackageName());
            if (container == 0 || activity.findViewById(container) == null) {
                Log.i(TAG, "fragment_container not found");
                return;
            }
            fm.beginTransaction()
                    .add(container, new KizuExtraSettingsFragment(), FRAGMENT_TAG)
                    .addToBackStack(FRAGMENT_TAG)
                    .commit();
        } catch (Throwable t) {
            Log.e(TAG, "show failed", t);
        }
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            getPreferenceManager().setSharedPreferencesName(Setting.PREFERENCES_NAME);
            PreferenceScreen screen = getPreferenceManager().createPreferenceScreen(getActivity());
            setPreferenceScreen(screen);

            boolean ja = SettingsUi.isJapanese(getActivity());
            addSwitch(screen, KizuSettings.SMOOTH_CHAT.key, KizuSettings.SMOOTH_CHAT.defaultValue,
                    ja ? "コメントを1件ずつ流す" : "Smooth chat pacing",
                    ja ? "まとめて届いたコメントを1件ずつ表示します。オフでTwitch本来の表示に戻ります。"
                            : "Displays batched chat messages one by one. Turn off for Twitch's default behavior.");
            addSwitch(screen, KizuSettings.SMOOTH_SCROLL.key, KizuSettings.SMOOTH_SCROLL.defaultValue,
                    ja ? "スクロールを滑らかにする" : "Smooth chat scroll",
                    ja ? "新しいコメントが来たときのチャット欄の跳ねを滑らかにします。"
                            : "Smooths out chat list jumps when new messages arrive.");
            addSwitch(screen, KizuSettings.CHAT_HISTORY.key, KizuSettings.CHAT_HISTORY.defaultValue,
                    ja ? "名前タップで過去コメント" : "User message history on tap",
                    ja ? "名前をタップするとその人の過去コメント（新しい順・検索可）を表示します。画面に出なかったコメントも記録します。オフでTwitch本来のユーザーカードが開きます。"
                            : "Tap a username to view their recent messages (newest first, searchable). Turn off to open Twitch's default user card.");
            addSwitch(screen, KizuSettings.HIDE_HYPE_TRAIN.key, KizuSettings.HIDE_HYPE_TRAIN.defaultValue,
                    ja ? "ハイプトレインを非表示" : "Hide Hype Train",
                    ja ? "ハイプトレインのカードを作らせずに消します。オフにしたときは、次のハイプトレインから表示されます。"
                            : "Hides Hype Train cards. When turned off, takes effect on the next Hype Train.");
            addSwitch(screen, KizuSettings.HIDE_CLAIM_POPUP.key, KizuSettings.HIDE_CLAIM_POPUP.defaultValue,
                    ja ? "ポイント獲得の通知を非表示" : "Hide Channel Points claim toast",
                    ja ? "チャンネルポイント自動獲得時のメッセージを出しません。自動獲得は続きます。"
                            : "Hides the popup when Channel Points are auto-claimed. Auto-claim stays active.");
            addSwitch(screen, KizuSettings.AUDIO_ONLY_BUTTON.key, KizuSettings.AUDIO_ONLY_BUTTON.defaultValue,
                    ja ? "バックグラウンド再生（音声のみ）ボタン" : "Background audio-only button",
                    ja ? "プレイヤー右上に音声のみ（バックグラウンド再生）切替ボタンを表示します。チャット設定・弾幕の設定はオプション（歯車）メニュー内に配置されます。"
                            : "Shows an audio-only background playback button at the top-right of the player.");
            addSwitch(screen, KizuSettings.MULTI_STREAM_BUTTON.key, KizuSettings.MULTI_STREAM_BUTTON.defaultValue,
                    ja ? "マルチ視聴ボタン" : "Multi-Stream button",
                    ja ? "プレイヤー右上に複数配信の同時視聴（サブ小窓 / 最大4枠マルチビュー）ボタンを表示します。"
                            : "Shows a Multi-Stream (in-app PiP / up to 4-slot multiview) button at the top-right of the player.");
            addSwitch(screen, KizuSettings.MULTI_STREAM_AUDIO_LOCK.key, KizuSettings.MULTI_STREAM_AUDIO_LOCK.defaultValue,
                    ja ? "マルチ視聴の音声チャンネルを固定" : "Lock Multi-Stream audio channel",
                    ja ? "オンにすると、マルチビューで別枠をタップしても固定した配信の音声を維持します。マルチビュー画面内の「音声」ボタンからも切り替えられます。"
                            : "Keeps audio on the locked slot even when tapping another stream in Multi-Stream.");
            addMultiStream(screen);

            addSwitch(screen, KizuSettings.HIDE_CHAT_MENU_BUTTON.key, KizuSettings.HIDE_CHAT_MENU_BUTTON.defaultValue,
                    ja ? "チャット欄の三点リーダーを非表示" : "Hide chat overflow menu button",
                    ja ? "チャット入力欄の右にあるチャット設定ボタン（︙）を隠します。"
                            : "Hides the three-dots chat settings button next to the chat input box.");
            addSwitch(screen, KizuSettings.RECOMMENDED_CHANNELS.key, KizuSettings.RECOMMENDED_CHANNELS.defaultValue,
                    ja ? "あなたにおすすめのチャンネル" : "Recommended live channels",
                    ja ? "フォロー中で「ライブ」を選んだとき、一番上におすすめの配信を4件表示します。"
                            : "Shows 4 recommended live streams at the top of the Following > Live tab.");
            addNgWords(screen);
            addNumber(screen,
                    ja ? "弾幕で長文を流さない" : "Danmaku max comment length",
                    ja ? "この文字数より長いコメントは弾幕に流しません（チャット欄には残ります）。スタンプは1個1文字、0で制限なし（0〜200）"
                            : "Skip comments longer than this limit in Danmaku (still shown in chat). Emotes count as 1 char; 0 = unlimited (0-200).",
                    KizuSettings.DANMAKU_MAX_LENGTH.key, KizuSettings.DANMAKU_MAX_LENGTH.defaultValue, 0, 200,
                    v -> v == 0
                            ? (ja ? "制限なし（長文もすべて流す）" : "Unlimited")
                            : (ja ? (v + " 文字まで表示（それより長いコメントは非表示）") : ("Up to " + v + " chars")));
            addNumber(screen,
                    ja ? "混雑とみなす流速" : "Busy chat threshold",
                    ja ? "毎秒このコメント数以上で、スクロール効果を止めて弾幕を半分程度に間引きます（5〜500）"
                            : "Messages/sec threshold to disable smooth scroll and thin Danmaku by half (5-500).",
                    KizuSettings.FLOW_BUSY_RATE.key, KizuSettings.FLOW_BUSY_RATE.defaultValue, 5, 500,
                    v -> ja ? ("毎秒 " + v + " 件以上") : (v + " msgs/sec+"));
            addNumber(screen,
                    ja ? "激流とみなす流速" : "Flood chat threshold",
                    ja ? "毎秒このコメント数以上で、1件ずつ流すのを止めて弾幕を1秒10件までにします（10〜1000）"
                            : "Messages/sec threshold to disable pacing and cap Danmaku at 10/sec (10-1000).",
                    KizuSettings.FLOW_FLOOD_RATE.key, KizuSettings.FLOW_FLOOD_RATE.defaultValue, 10, 1000,
                    v -> ja ? ("毎秒 " + v + " 件以上") : (v + " msgs/sec+"));
            addCrashLog(screen);
            addManualBet(screen);
            addSwitch(screen, KizuSettings.PREDICTION_AUTO.key, KizuSettings.PREDICTION_AUTO.defaultValue,
                    ja ? "予想に自動で参加" : "Auto-join Predictions",
                    ja ? "予想が始まったら、指定の番号とポイントで自動で賭けます。チャンネルポイント画面の「予想」ボタンからも設定できます。"
                            : "Automatically bets on Predictions using the configured outcome and points.");
            addNumber(screen,
                    ja ? "賭ける番号" : "Prediction outcome index",
                    ja ? "1が一番上の選択肢（1〜10）" : "1 is the first option (1-10).",
                    KizuSettings.PREDICTION_OUTCOME.key, KizuSettings.PREDICTION_OUTCOME.defaultValue, 1, 10,
                    v -> ja ? (v + " 番目の選択肢") : ("Option #" + v));
            addNumber(screen,
                    ja ? "賭けるポイント" : "Prediction bet points",
                    ja ? "1回の予想で賭けるポイント（1〜250,000）" : "Points to wager per prediction (1-250,000).",
                    KizuSettings.PREDICTION_POINTS.key, KizuSettings.PREDICTION_POINTS.defaultValue, 1, 250000,
                    v -> String.format(Locale.US, "%,d pt", v));
            Preference note = new Preference(SettingsUi.preferenceContext(screen.getContext()));
            note.setSummary(ja ? "切り替えはすぐに反映されます。" : "Changes take effect immediately.");
            note.setSelectable(false);
            screen.addPreference(note);
        } catch (Throwable t) {
            Log.e(TAG, "build failed", t);
        }
    }

    private void addMultiStream(PreferenceScreen screen) {
        android.content.Context ctx = screen.getContext();
        Preference p = new Preference(SettingsUi.preferenceContext(ctx));
        p.setTitle(SettingsUi.tr(ctx, "マルチ視聴（同時視聴）を開く", "Open Multi-Stream"));
        p.setSummary(SettingsUi.tr(ctx,
                "最大4つの配信を同時に視聴できるマルチビュー画面を開きます。",
                "Watch up to 4 streams simultaneously in Multi-Stream view."));
        p.setOnPreferenceClickListener(clicked -> {
            android.app.Activity a = getActivity();
            if (a != null) app.morphe.extension.multistream.MultiStreamManager.openMultiViewDirect(a);
            return true;
        });
        screen.addPreference(p);
    }

    private void addManualBet(PreferenceScreen screen) {
        android.content.Context ctx = screen.getContext();
        Preference p = new Preference(SettingsUi.preferenceContext(ctx));
        p.setTitle(SettingsUi.tr(ctx, "予想に手動で賭ける", "Manual Prediction Bet"));
        p.setSummary(SettingsUi.tr(ctx,
                "配信を見ている間に開くと、今の予想に賭けられます。初回はKizu用ログイン（コードを twitch.tv/activate で入力）が出ます。",
                "Open while watching a stream to bet on the active Prediction. First use prompts device login via twitch.tv/activate."));
        p.setOnPreferenceClickListener(clicked -> {
            android.app.Activity a = getActivity();
            if (a != null) app.morphe.extension.channelpoints.TvBet.open(a);
            return true;
        });
        screen.addPreference(p);
    }

    private void addNgWords(PreferenceScreen screen) {
        android.content.Context ctx = screen.getContext();
        Preference p = new Preference(SettingsUi.preferenceContext(ctx));
        p.setTitle(SettingsUi.tr(ctx, "NGワード", "Blocked Words (Exact Match)"));
        p.setSummary(ngSummary(ctx));
        p.setOnPreferenceClickListener(clicked -> {
            Activity a = getActivity();
            if (a == null) return true;
            EditText text = TwitchUi.createPillInput(a, SettingsUi.tr(a,
                    "1行に1つ。本文と完全一致したコメントだけ消えます",
                    "One per line. Hides messages matching the full text"));
            text.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            text.setSingleLine(false);
            text.setMinLines(4);
            text.setText(KizuSettings.NG_WORDS.get());
            FrameLayout box = new FrameLayout(a);
            box.setPadding(0, SettingsUi.dp(a, 4), 0, 0);
            box.addView(text);
            TwitchUi.showThemedDialog(
                    a,
                    SettingsUi.tr(a, "NGワード", "Blocked Words"),
                    box,
                    a.getString(android.R.string.ok),
                    () -> {
                        KizuSettings.NG_WORDS.save(text.getText().toString());
                        p.setSummary(ngSummary(a));
                    },
                    null,
                    null,
                    a.getString(android.R.string.cancel));
            return true;
        });
        screen.addPreference(p);
    }

    private void addCrashLog(PreferenceScreen screen) {
        android.content.Context ctx = screen.getContext();
        Preference p = new Preference(SettingsUi.preferenceContext(ctx));
        p.setTitle(SettingsUi.tr(ctx, "最後に落ちたときの記録", "Last Crash Log"));
        app.morphe.extension.CrashLog.ensureFile(ctx);
        String log = app.morphe.extension.CrashLog.read();
        p.setSummary(log.isEmpty()
                ? SettingsUi.tr(ctx, "記録なし", "No crash log")
                : SettingsUi.tr(ctx, "記録あり（タップで表示・コピー）", "Available (tap to view or copy)"));
        p.setOnPreferenceClickListener(clicked -> {
            Activity a = getActivity();
            if (a == null) return true;
            String text = app.morphe.extension.CrashLog.read();
            TextView tv = new TextView(a);
            tv.setText(text.isEmpty() ? SettingsUi.tr(a, "記録はありません", "No crash log recorded") : text);
            tv.setTextIsSelectable(true);
            tv.setTextColor(text.isEmpty() ? SettingsUi.secondaryTextColor(a) : SettingsUi.primaryTextColor(a));
            tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11);
            tv.setTypeface(android.graphics.Typeface.MONOSPACE);
            int pad = SettingsUi.dp(a, 12);
            tv.setPadding(pad, pad, pad, pad);
            int maxHeight = Math.round(a.getResources().getDisplayMetrics().heightPixels * 0.52f);
            ScrollView sv = new ScrollView(a) {
                @Override
                protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                    int bounded = View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST);
                    super.onMeasure(widthMeasureSpec, bounded);
                }
            };
            sv.setBackground(TwitchUi.roundedRect(
                    SettingsUi.inputBackgroundColor(a),
                    SettingsUi.dp(a, 8),
                    Math.max(1, SettingsUi.dp(a, 0.75f)),
                    SettingsUi.borderColor(a)));
            sv.addView(tv);
            TwitchUi.showThemedDialog(
                    a,
                    SettingsUi.tr(a, "最後に落ちたときの記録", "Last Crash Log"),
                    sv,
                    text.isEmpty() ? null : SettingsUi.tr(a, "コピー", "Copy"),
                    text.isEmpty() ? null : () -> {
                        try {
                            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                                    a.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                            if (cm != null) {
                                cm.setPrimaryClip(android.content.ClipData.newPlainText("Kizu crash log", text));
                                Toast.makeText(a, SettingsUi.tr(a, "コピーしました", "Copied"), Toast.LENGTH_SHORT).show();
                            }
                        } catch (Throwable t) { Log.e(TAG, "copy failed", t); }
                    },
                    text.isEmpty() ? null : SettingsUi.tr(a, "消去", "Clear"),
                    text.isEmpty() ? null : () -> {
                        app.morphe.extension.CrashLog.clear();
                        p.setSummary(SettingsUi.tr(a, "記録なし", "No crash log"));
                    },
                    SettingsUi.tr(a, "閉じる", "Close"));
            return true;
        });
        screen.addPreference(p);
    }

    private static String ngSummary(android.content.Context ctx) {
        String raw = KizuSettings.NG_WORDS.get();
        int count = 0;
        if (raw != null) for (String s : raw.split("\n")) if (!s.trim().isEmpty()) count++;
        return count == 0
                ? SettingsUi.tr(ctx, "未設定（本文と完全一致したコメントだけ非表示）", "Not set (exact-match filtering)")
                : SettingsUi.tr(ctx, count + "件登録中（完全一致のみ非表示）", count + " entries (exact match)");
    }

    private static int readIntSafely(android.content.SharedPreferences sp, String key, int def, int min, int max) {
        if (sp == null) return def;
        try {
            int val = sp.getInt(key, def);
            return val < min || val > max ? def : val;
        } catch (ClassCastException ex) {
            return def;
        }
    }

    private interface IntSummaryFormatter {
        String format(int value);
    }

    private void addNumber(PreferenceScreen screen, String title, String description, String key,
            int def, int min, int max, IntSummaryFormatter summaryFormatter) {
        Preference p = new Preference(SettingsUi.preferenceContext(screen.getContext()));
        p.setTitle(title);
        android.content.SharedPreferences sp = getPreferenceManager().getSharedPreferences();
        int initial = readIntSafely(sp, key, def, min, max);
        p.setSummary(summaryFormatter != null ? summaryFormatter.format(initial) : String.valueOf(initial));
        p.setOnPreferenceClickListener(clicked -> {
            Activity a = getActivity();
            if (a == null) return true;
            LinearLayout box = new LinearLayout(a);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(0, SettingsUi.dp(a, 2), 0, 0);
            if (description != null && !description.isEmpty()) {
                TextView descTv = new TextView(a);
                descTv.setText(description);
                descTv.setTextColor(SettingsUi.secondaryTextColor(a));
                descTv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f);
                descTv.setLineSpacing(SettingsUi.dp(a, 2), 1f);
                descTv.setPadding(0, 0, 0, SettingsUi.dp(a, 10));
                box.addView(descTv);
            }
            EditText text = TwitchUi.createPillInput(a, SettingsUi.tr(a, min + " 〜 " + max, min + " - " + max));
            text.setInputType(InputType.TYPE_CLASS_NUMBER);
            text.setSingleLine(true);
            text.setText(String.valueOf(readIntSafely(sp, key, def, min, max)));
            text.setSelection(text.length());
            box.addView(text);
            TwitchUi.showThemedDialog(
                    a,
                    title,
                    box,
                    a.getString(android.R.string.ok),
                    () -> {
                        int v;
                        try { v = Integer.parseInt(text.getText().toString().trim()); } catch (Throwable t) { v = def; }
                        v = Math.max(min, Math.min(max, v));
                        sp.edit().putInt(key, v).apply();
                        p.setSummary(summaryFormatter != null ? summaryFormatter.format(v) : String.valueOf(v));
                    },
                    SettingsUi.tr(a, "デフォルト", "Default"),
                    () -> {
                        sp.edit().putInt(key, def).apply();
                        p.setSummary(summaryFormatter != null ? summaryFormatter.format(def) : String.valueOf(def));
                    },
                    a.getString(android.R.string.cancel));
            return true;
        });
        screen.addPreference(p);
    }

    private void addSwitch(PreferenceScreen screen, String key, boolean defaultValue,
            String title, String summary) {
        SwitchPreference p = new SwitchPreference(SettingsUi.preferenceContext(screen.getContext()));
        p.setKey(key);
        p.setDefaultValue(defaultValue);
        p.setTitle(title);
        p.setSummary(summary);
        screen.addPreference(p);
    }

    @Override
    public void onViewCreated(View view, Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        try { SettingsUi.applySettingsView(view); } catch (Throwable t) { Log.e(TAG, "appearance failed", t); }
        view.setClickable(true);
    }

    @Override
    public void onResume() {
        super.onResume();
        try {
            View v = getView();
            if (v != null) SettingsUi.applySettingsView(v);
            Activity activity = getActivity();
            TextView title = activity == null ? null : SettingsPatch.findToolbarTitle(activity);
            if (title == null) return;
            if (previousTitle == null) previousTitle = title.getText();
            title.setText(titleText(activity));
        } catch (Throwable t) { Log.e(TAG, "resume failed", t); }
    }

    @Override
    public void onDestroyView() {
        try {
            Activity activity = getActivity();
            TextView title = activity == null ? null : SettingsPatch.findToolbarTitle(activity);
            if (title != null && previousTitle != null) title.setText(previousTitle);
        } catch (Throwable t) { Log.e(TAG, "restore title failed", t); } finally { super.onDestroyView(); }
    }
}