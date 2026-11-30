package io.github.bakwudo.uyu.extension.settings;

/** 自分で追加した機能のオン・オフ。値はKizuの設定と同じ場所に保存される。 */
public final class KizuSettings {
    public static final BooleanSetting SMOOTH_CHAT =
            new BooleanSetting("kizu_smooth_chat", true);
    public static final BooleanSetting SMOOTH_SCROLL =
            new BooleanSetting("kizu_smooth_scroll", true);
    public static final BooleanSetting CHAT_HISTORY =
            new BooleanSetting("kizu_chat_history", true);
    public static final BooleanSetting HIDE_HYPE_TRAIN =
            new BooleanSetting("kizu_hide_hype_train", true);
    public static final BooleanSetting HIDE_CLAIM_POPUP =
            new BooleanSetting("kizu_hide_claim_popup", true);
    public static final BooleanSetting DANMAKU_QUICK_SETTINGS =
            new BooleanSetting("kizu_danmaku_quick_settings", true);
    /** 確認用メッセージ。常にオフ（設定画面にも出さない） */
    public static final BooleanSetting DEBUG_MESSAGES =
            new BooleanSetting("kizu_debug_messages_v2", false);

    /** チャット入力欄右の三点リーダー（チャット設定ボタン）を隠す */
    public static final BooleanSetting HIDE_CHAT_MENU_BUTTON =
            new BooleanSetting("kizu_hide_chat_menu_button", true);

    /** NGワード（1行に1つ、本文と完全一致したコメントだけ消す） */
    public static final StringSetting NG_WORDS =
            new StringSetting("kizu_ng_words", "");

    /** 予想（賭け）の自動参加 */
    public static final BooleanSetting PREDICTION_AUTO =
            new BooleanSetting("kizu_prediction_auto", false);
    /** 何番目の選択肢に賭けるか（1が一番上） */
    public static final IntSetting PREDICTION_OUTCOME =
            new IntSetting("kizu_prediction_outcome", 1, 1, 10);
    /** 賭けるポイント */
    public static final IntSetting PREDICTION_POINTS =
            new IntSetting("kizu_prediction_points", 100, 1, 250000);

    /** 手動の賭け用（Android TV版としてログインしたトークン） */
    public static final StringSetting TV_TOKEN =
            new StringSetting("kizu_tv_token", "");
    public static final StringSetting TV_DEVICE_ID =
            new StringSetting("kizu_tv_device_id", "");

    /** フォロー中「ライブ」の一番上におすすめのチャンネルを出す */
    public static final BooleanSetting RECOMMENDED_CHANNELS =
            new BooleanSetting("kizu_recommended_channels", true);

    /** 流速の「混雑」にする目安（毎秒のコメント数） */
    public static final IntSetting FLOW_BUSY_RATE =
            new IntSetting("kizu_flow_busy_rate", 30, 5, 500);
    /** 流速の「激流」にする目安（毎秒のコメント数） */
    public static final IntSetting FLOW_FLOOD_RATE =
            new IntSetting("kizu_flow_flood_rate", 80, 10, 1000);

    /** 弾幕に流す最大文字数（スタンプは1個1文字）。0で制限なし。チャット欄には影響しない */
    public static final IntSetting DANMAKU_MAX_LENGTH =
            new IntSetting("kizu_danmaku_max_length", 30, 0, 200);

    /** プレイヤー右上にバックグラウンド再生（音声のみ）切替ボタンを表示する */
    public static final BooleanSetting AUDIO_ONLY_BUTTON =
            new BooleanSetting("kizu_audio_only_button", true);

    /** プレイヤー右上にマルチ視聴（同時視聴）ボタンを表示する */
    public static final BooleanSetting MULTI_STREAM_BUTTON =
            new BooleanSetting("kizu_multi_stream_button", true);

    /** マルチビュー時に音声チャンネルを固定する（オフでタップした枠に自動追従） */
    public static final BooleanSetting MULTI_STREAM_AUDIO_LOCK =
            new BooleanSetting("kizu_multi_stream_audio_lock", false);

    private KizuSettings() {}
}
