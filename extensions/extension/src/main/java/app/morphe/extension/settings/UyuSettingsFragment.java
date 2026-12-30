package app.morphe.extension.settings;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.preference.Preference;
import android.preference.PreferenceFragment;
import android.preference.PreferenceGroup;
import android.preference.PreferenceScreen;
import android.preference.SwitchPreference;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;


import io.github.bakwudo.uyu.extension.Utils;
import io.github.bakwudo.uyu.extension.danmaku.DanmakuPreview;

@SuppressWarnings("deprecation")
public class UyuSettingsFragment extends PreferenceFragment {
    static final String SECTION_GENERAL = "general";
    static final String SECTION_APPEARANCE = "appearance";
    static final String SECTION_DANMAKU = "danmaku";
    static final String SECTION_ADS = "ads";
    static final String SECTION_EMOTES = "emotes";
    static final String SECTION_CHAT = "chat";
    static final String SECTION_PRIVACY = "privacy";
    static final String SECTION_HOME = "home";
    static final String SECTION_PLAYER = "player";
    static final String SECTION_WATCHLOG = "watchlog";
    private static final String ARG_SECTION = "section";
    private static final String[] WEIGHT_NAMES = {
            "極細 (Thin)", "特細 (Extra light)", "細字 (Light)", "標準 (Regular)",
            "中太 (Medium)", "やや太字 (Semi bold)", "太字 (Bold)", "特太 (Extra bold)", "極太 (Black)",
    };
    private static final String[] WEIGHT_NAMES_EN = {
            "Thin", "Extra light", "Light", "Regular",
            "Medium", "Semi bold", "Bold", "Extra bold", "Black",
    };
    private String section;
    private CharSequence previousTitle;
    private FontPreference fontPreference;

    private static final String[] PROXY_NAMES = {
            "オフ（プロキシを使わない）",
            "Luminous EU（ロシア）",
            "Luminous EU2（ウクライナ）",
            "Luminous EU3（ブルガリア）",
            "Luminous Asia（カザフスタン）",
            "PerfProd EU",
            "PerfProd EU2",
            "PerfProd EU3（ロシア）",
            "PerfProd EU4",
            "PerfProd EU5",
            "PerfProd NA（フェニックス）",
            "PerfProd Asia",
            "PerfProd 南米（ニューヨーク）",
    };

    private static final String[] PROXY_NAMES_EN = {
            "Off (no proxy)",
            "Luminous EU (Russia)",
            "Luminous EU2 (Ukraine)",
            "Luminous EU3 (Bulgaria)",
            "Luminous Asia (Kazakhstan)",
            "PerfProd EU",
            "PerfProd EU2",
            "PerfProd EU3 (Russia)",
            "PerfProd EU4",
            "PerfProd EU5",
            "PerfProd NA (Phoenix)",
            "PerfProd Asia",
            "PerfProd SA (New York)",
    };

    private static final String[] PROXY_URLS = {
            "",
            "https://eu.luminous.dev/live/{channel}?allow_source=true&allow_audio_only=true&fast_bread=true",
            "https://eu2.luminous.dev/live/{channel}?allow_source=true&allow_audio_only=true&fast_bread=true",
            "https://eu3.luminous.dev/live/{channel}?allow_source=true&allow_audio_only=true&fast_bread=true",
            "https://as.luminous.dev/live/{channel}?allow_source=true&allow_audio_only=true&fast_bread=true",
            "https://lb-eu.cdn-perfprod.com/live/{channel}?allow_source=true&allow_audio_only=true&fast_bread=true",
            "https://lb-eu2.cdn-perfprod.com/live/{channel}?allow_source=true&allow_audio_only=true&fast_bread=true",
            "https://lb-eu3.cdn-perfprod.com/live/{channel}?allow_source=true&allow_audio_only=true&fast_bread=true",
            "https://lb-eu4.cdn-perfprod.com/live/{channel}?allow_source=true&allow_audio_only=true&fast_bread=true",
            "https://lb-eu5.cdn-perfprod.com/live/{channel}?allow_source=true&allow_audio_only=true&fast_bread=true",
            "https://lb-na.cdn-perfprod.com/live/{channel}?allow_source=true&allow_audio_only=true&fast_bread=true",
            "https://lb-as.cdn-perfprod.com/live/{channel}?allow_source=true&allow_audio_only=true&fast_bread=true",
            "https://lb-sa.cdn-perfprod.com/live/{channel}?allow_source=true&allow_audio_only=true&fast_bread=true",
    };

    static UyuSettingsFragment create(String section) {
        UyuSettingsFragment fragment = new UyuSettingsFragment();
        Bundle arguments = new Bundle();
        arguments.putString(ARG_SECTION, section);
        fragment.setArguments(arguments);
        return fragment;
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            getPreferenceManager().setSharedPreferencesName(Setting.PREFERENCES_NAME);
            Bundle arguments = getArguments();
            section = arguments == null ? null : arguments.getString(ARG_SECTION);
            PreferenceScreen screen = getPreferenceManager().createPreferenceScreen(getActivity());
            setPreferenceScreen(screen);
            if (section == null) addSectionLinks(screen);
            else if (section.equals(SECTION_GENERAL)) addGeneralSettings(screen);
            else if (section.equals(SECTION_APPEARANCE)) addAppearanceSettings(screen);
            else if (section.equals(SECTION_DANMAKU)) addDanmakuSettings(screen);
            else if (section.equals(SECTION_ADS)) addAdsSettings(screen);
            else if (section.equals(SECTION_EMOTES)) addEmoteSettings(screen);
            else if (section.equals(SECTION_CHAT)) addChatSettings(screen);
            else if (section.equals(SECTION_PRIVACY)) addPrivacySettings(screen);
            else if (section.equals(SECTION_HOME)) addHomeSettings(screen);
            else if (section.equals(SECTION_PLAYER)) addPlayerSettings(screen);
            else if (section.equals(SECTION_WATCHLOG)) addWatchLogSettings(screen);
        } catch (Throwable error) {
            Utils.logError("Failed to build Kizu settings screen (section=" + section + ")", error);
            try {
                Activity activity = getActivity();
                if (activity != null) {
                    PreferenceScreen fallback = getPreferenceManager().createPreferenceScreen(activity);
                    Preference diagnostic = new Preference(activity);
                    diagnostic.setTitle(SettingsUi.tr(activity,
                            "Kizu設定を読み込めませんでした", "Could not load Kizu settings"));
                    diagnostic.setSummary(SettingsUi.tr(activity,
                            "エラー内容を記録しました。設定画面を開き直してください。",
                            "The error was logged. Please reopen settings."));
                    diagnostic.setSelectable(false);
                    fallback.addPreference(diagnostic);
                    setPreferenceScreen(fallback);
                }
            } catch (Throwable fallbackError) {
                Utils.logError("Failed to show Kizu settings fallback", fallbackError);
            }
        }
    }

    private void addSectionLinks(PreferenceScreen screen) {
        boolean ja = SettingsUi.isJapanese(screen.getContext());
        KizuExtraSettingsFragment.addLink(this, screen);
        addSectionLink(screen, SECTION_GENERAL,
                ja ? "ホームタブの初期表示、ストーリーズ非表示、チャンネルポイント自動獲得"
                        : "Default startup tab, hide Stories, auto-claim Channel Points");
        if (PatchStatus.hidePromotions()) addSectionLink(screen, SECTION_APPEARANCE,
                ja ? "サブスク・ビッツボタン、ギフトランキング、各種プロモーションの非表示"
                        : "Hide Subscribe/Bits buttons, gift leaderboard, and promotions");
        if (PatchStatus.danmakuComments()) addSectionLink(screen, SECTION_DANMAKU,
                ja ? "配信映像の上にコメントを流す（弾幕表示）設定"
                        : "Scrolling Danmaku comments over the video player");
        if (PatchStatus.blockAds()) addSectionLink(screen, SECTION_ADS,
                ja ? "動画・表示広告のブロック、ストリームプロキシ設定"
                        : "Block video and display ads, stream proxy settings");
        addSectionLink(screen, SECTION_EMOTES,
                ja ? "7TV / BTTV / FFZ などの外部スタンプとアニメーション表示"
                        : "7TV / BTTV / FFZ third-party emotes and animations");
        addSectionLink(screen, SECTION_CHAT,
                ja ? "削除済みメッセージ、時刻表示、メンション強調、横画面チャットの調整"
                        : "Deleted messages, timestamps, mention highlights, landscape chat");
        addSectionLink(screen, SECTION_HOME,
                ja ? "ホーム画面の不要な項目や＋ボタン、ナビゲーションの表示設定"
                        : "Home feed cleanup, hide Create (+) button and navigation clutter");
        addSectionLink(screen, SECTION_PLAYER,
                ja ? "回線別の自動画質切替、リロード・統計ボタン、スワイプ操作、オーバーレイ設定"
                        : "Auto quality per network, reload/stats buttons, swipe gestures, overlays");
        addSectionLink(screen, SECTION_PRIVACY,
                ja ? "解析ツールやクラッシュレポート送信の無効化"
                        : "Disable analytics and crash reporting");
        addSectionLink(screen, SECTION_WATCHLOG,
                ja ? "見たチャンネルと視聴時間をサーバーに記録"
                        : "Record watched channels and duration to your server");
        addBackupLinks(screen);
    }

    // Kizu: 設定のエクスポート / インポート
    private void addBackupLinks(PreferenceScreen screen) {
        boolean ja = SettingsUi.isJapanese(screen.getContext());
        Preference export = new Preference(SettingsUi.preferenceContext(screen.getContext()));
        export.setTitle(ja ? "設定をエクスポート" : "Export settings");
        export.setSummary(ja ? "今の設定をファイルに保存します" : "Save current settings to a JSON file");
        export.setOnPreferenceClickListener(clicked -> {
            SettingsBackup.startExport(this);
            return true;
        });
        screen.addPreference(export);

        Preference imp = new Preference(SettingsUi.preferenceContext(screen.getContext()));
        imp.setTitle(ja ? "設定をインポート" : "Import settings");
        imp.setSummary(ja ? "保存した設定ファイルを読み込みます" : "Restore settings from a saved JSON file");
        imp.setOnPreferenceClickListener(clicked -> {
            SettingsBackup.startImport(this);
            return true;
        });
        screen.addPreference(imp);
    }

    private void addSectionLink(PreferenceScreen screen, String linkedSection, String summary) {
        Preference preference = TwitchUi.createSectionPreference(screen.getContext());
        preference.setTitle(title(screen.getContext(), linkedSection));
        preference.setSummary(summary);
        preference.setOnPreferenceClickListener(clicked -> {
            Activity activity = getActivity();
            if (activity != null) SettingsPatch.showScreen(activity, linkedSection);
            return true;
        });
        screen.addPreference(preference);
    }

    private void addGeneralSettings(PreferenceScreen screen) {
        boolean ja = SettingsUi.isJapanese(screen.getContext());
        addSwitch(screen, Settings.HIDE_STORIES,
                ja ? "ストーリーズを非表示" : "Hide Stories",
                ja ? "ホーム／フォロー中画面の「ストーリーズ」欄を隠します。"
                        : "Hides the Stories shelf from the Home and Following feeds.");
        Preference homeTab = new Preference(SettingsUi.preferenceContext(screen.getContext()));
        homeTab.setTitle(ja ? "起動時のホームタブ" : "Default startup tab");
        homeTab.setSummary(homeTabName(screen.getContext(), Settings.DEFAULT_HOME_TAB.get()));
        homeTab.setOnPreferenceClickListener(clicked -> {
            Activity activity = getActivity();
            if (activity == null) return true;
            boolean actJa = SettingsUi.isJapanese(activity);
            String[] names = actJa
                    ? new String[]{"フォロー中", "ライブ", "クリップ"}
                    : new String[]{"Following", "Live", "Clips"};
            String[] values = {"following", "live", "clips"};
            String current = Settings.DEFAULT_HOME_TAB.get();
            int selected = homeTabIndex(current);
            SettingsUi.dialog(activity)
                    .setTitle(actJa ? "起動時のホームタブ" : "Default startup tab")
                    .setSingleChoiceItems(names, selected, (dialog, which) -> {
                        Settings.DEFAULT_HOME_TAB.save(values[which]);
                        homeTab.setSummary(names[which]);
                        dialog.dismiss();
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
            return true;
        });
        screen.addPreference(homeTab);

        if (PatchStatus.autoClaimChannelPoints()) addSwitch(screen, Settings.AUTO_CLAIM_CHANNEL_POINTS,
                ja ? "チャンネルポイントを自動獲得" : "Auto-claim Channel Points",
                ja ? "視聴中のチャンネルに出るボーナス宝箱を自動で受け取ります。"
                        : "Automatically claims bonus Channel Points chests while watching.");
    }

    private static int homeTabIndex(String value) {
        if ("live".equalsIgnoreCase(value)) return 1;
        if ("clips".equalsIgnoreCase(value)) return 2;
        return 0;
    }

    private static String homeTabName(android.content.Context ctx, String value) {
        boolean ja = SettingsUi.isJapanese(ctx);
        if ("live".equalsIgnoreCase(value)) return ja ? "ライブ" : "Live";
        if ("clips".equalsIgnoreCase(value)) return ja ? "クリップ" : "Clips";
        return ja ? "フォロー中" : "Following";
    }

    private void addAppearanceSettings(PreferenceScreen screen) {
        boolean ja = SettingsUi.isJapanese(screen.getContext());
        addSwitch(screen, Settings.HIDE_STREAM_EXTENSIONS,
                ja ? "配信拡張機能を非表示" : "Hide Stream Extensions",
                ja ? "チャンネルの拡張機能アイコン、パネル、映像上のオーバーレイを隠します。"
                        : "Hides channel extension icons, panels, and video overlays.");
        addSwitch(screen, Settings.HIDE_SUBSCRIBE_BUTTONS,
                ja ? "サブスク・ビッツボタンを非表示" : "Hide Subscribe / Bits buttons",
                ja ? "チャット上部に表示されるサブスク・ギフト・ビッツのボタン列を隠します。"
                        : "Hides the Subscribe, Gift Sub, and Bits buttons above chat.");
        addSwitch(screen, Settings.HIDE_CHAT_BITS_BUTTON,
                ja ? "チャット欄のビッツボタンを非表示" : "Hide chat Bits button",
                ja ? "チャット入力欄のスタンプボタン横にあるビッツアイコンを隠します。"
                        : "Hides the Bits icon next to the emote button in the chat input bar.");
        addSwitch(screen, Settings.HIDE_GIFT_LEADERBOARD,
                ja ? "ギフトランキングを非表示" : "Hide gift leaderboard",
                ja ? "チャット上部に表示されるトップギフター／チアーランキングを隠します。"
                        : "Hides the top gifters / cheer leaderboard above chat.");
        addSwitch(screen, Settings.HIDE_SUBSCRIPTION_PROMOTIONS,
                ja ? "サブスク関連のプロモーションを非表示" : "Hide subscription promotions",
                ja ? "プレイヤー上・チャット上のサブスク割引や SUBtember バナー、Turbo 案内バナーを隠します。"
                        : "Hides SUBtember, subscription promo, and Turbo upsell banners.");
        Preference note = new Preference(SettingsUi.preferenceContext(screen.getContext()));
        note.setSummary(ja ? "再度表示するようにした項目は、次に配信を開いたときから反映されます。"
                : "Re-enabled items take effect the next time you open a stream.");
        note.setSelectable(false);
        screen.addPreference(note);
    }

    private void addDanmakuSettings(PreferenceScreen screen) {
        boolean ja = SettingsUi.isJapanese(screen.getContext());
        addSwitch(screen, Settings.DANMAKU_ENABLED,
                ja ? "弾幕コメントを有効にする" : "Enable Danmaku comments",
                ja ? "ライブ配信の映像上にチャットメッセージを流します。プレイヤー右上のボタンからも切り替えられます。"
                        : "Scrolls live chat messages across the video player. Can also be toggled from the player button.");
        addSwitch(screen, Settings.DANMAKU_PORTRAIT,
                ja ? "縦画面でも表示" : "Show in portrait mode",
                ja ? "スマホを縦向きで視聴しているときも映像上に弾幕を流します。"
                        : "Shows Danmaku comments while watching in portrait orientation.");
        addSwitch(screen, Settings.DANMAKU_MINI_PLAYER,
                ja ? "ミニプレイヤーでも表示" : "Show in mini-player",
                ja ? "画面端の小さなプレイヤーで視聴中も弾幕を流します。"
                        : "Shows Danmaku comments in the floating mini-player.");
        addSwitch(screen, Settings.DANMAKU_PICTURE_IN_PICTURE,
                ja ? "ピクチャー・イン・ピクチャーで表示" : "Show in Picture-in-Picture",
                ja ? "他アプリ上に重ねる小窓再生中でも弾幕を流します。"
                        : "Shows Danmaku comments during system Picture-in-Picture playback.");
        addSwitch(screen, Settings.DANMAKU_HIDE_LANDSCAPE_CHAT,
                ja ? "横画面のチャット欄を無効化" : "Disable landscape chat overlay",
                ja ? "横画面時のチャット切替ボタンを隠し、チャットオーバーレイが出ないようにして映像を広く表示します。"
                        : "Hides the landscape chat toggle and prevents the chat overlay from covering video.");
        addSlider(screen, Settings.DANMAKU_ROWS, 1,
                ja ? "行数（文字サイズ）" : "Rows (text size)",
                value -> ja ? (value + " 行（行数が少ないほど文字が大きくなります）")
                        : (value + " rows (fewer rows = larger text)"));
        addSlider(screen, Settings.DANMAKU_AREA, 5,
                ja ? "表示範囲" : "Display area",
                value -> ja ? ("画面の上から " + value + "%") : ("Top " + value + "% of video"));
        addSlider(screen, Settings.DANMAKU_DURATION, 500,
                ja ? "流れる時間" : "Scroll duration",
                value -> String.format(Locale.ROOT, ja ? "%.1f 秒" : "%.1f s", value / 1000f));
        addSlider(screen, Settings.DANMAKU_MAX_COMMENTS, 10,
                ja ? "同時表示数の上限" : "Max concurrent comments",
                value -> ja ? ("最大 " + value + " 件（空きが出るまで以降のコメントはスキップ）")
                        : ("Up to " + value + " comments (excess skipped until slots free)"));
        fontPreference = new FontPreference(SettingsUi.preferenceContext(getActivity()), this, Settings.DANMAKU_FONT);
        fontPreference.setTitle(ja ? "フォント" : "Font");
        screen.addPreference(fontPreference);
        addSlider(screen, Settings.DANMAKU_FONT_WEIGHT, 100,
                ja ? "フォントの太さ" : "Font weight",
                value -> ja ? (value + "（" + WEIGHT_NAMES[value / 100 - 1] + "）")
                        : (value + " (" + WEIGHT_NAMES_EN[value / 100 - 1] + ")"));
        addColor(screen, Settings.DANMAKU_TEXT_COLOR, ja ? "文字色" : "Text color");
        addColor(screen, Settings.DANMAKU_OUTLINE_COLOR, ja ? "縁取りの色" : "Outline color");
        addSlider(screen, Settings.DANMAKU_OUTLINE_WIDTH, 1,
                ja ? "縁取りの太さ" : "Outline width",
                value -> value == 0
                        ? (ja ? "縁取りなし" : "No outline")
                        : (ja ? ("文字サイズの " + value + "%") : (value + "% of text size")));
        addSlider(screen, Settings.DANMAKU_OPACITY, 5, ja ? "不透明度" : "Opacity", value -> value + "%");
    }

    private void addAdsSettings(PreferenceScreen screen) {
        boolean ja = SettingsUi.isJapanese(screen.getContext());
        addSwitch(screen, Settings.BLOCK_ADS,
                ja ? "広告ブロック" : "Block ads",
                ja ? "ライブ・VOD・画面内の各種広告をブロックします。配信映像自体に埋め込まれる広告中は黒画面・ミュートで待機します。"
                        : "Blocks live, VOD, and display ads. Mutes and covers stitched stream ads.");
        addSwitch(screen, Settings.ADS_BYPASS_OVERLAY_PLAYER,
                ja ? "広告中に別プレイヤーを重ねて視聴" : "Ad-bypass overlay player",
                ja ? "通常再生（非マルチモード）で映像内広告が始まった際、広告回避プレイヤーを自動で重ねて本編を再生し、広告終了後に自動で閉じます。回避できない広告は黒画面・ミュートで待機します。"
                        : "Overlays a separate ad-free stream player during stitched ads and closes it automatically when the ad ends.");
        addSwitch(screen, Settings.ADS_EMBED_PLAYER_TYPE,
                ja ? "埋め込み（embed）プレイヤーとして取得" : "Request stream as embed player",
                ja ? "ミッドロール広告を減らす目的で配信を embed 扱いで取得します。サブスクや Twitch Turbo の広告免除が外れることがあるため、通常はオフを推奨します。"
                        : "Requests streams as Twitch's embed player to reduce midrolls. May bypass Sub/Turbo ad-free status; off recommended.");

        Preference proxySelector = new Preference(SettingsUi.preferenceContext(screen.getContext()));
        proxySelector.setTitle(ja ? "プロキシ選択" : "Stream proxy");
        proxySelector.setSummary(proxyName(screen.getContext(), Settings.ADS_PROXY_URL.get()));

        String emptyProxySummary = ja
                ? "プロキシは無効です。上から選択するかカスタム URL を入力してください。"
                : "Proxy disabled. Choose a preset above or enter a custom URL.";
        Preference proxy = new TextPreference(SettingsUi.preferenceContext(screen.getContext()), Settings.ADS_PROXY_URL,
                "https://example.com/live/{channel}?allow_source=true&allow_audio_only=true&fast_bread=true",
                emptyProxySummary);
        proxy.setTitle(ja ? "プロキシ URL" : "Proxy URL");
        proxy.setOnPreferenceChangeListener((pref, newValue) -> {
            String value = newValue instanceof String ? ((String) newValue).trim() : "";
            proxySelector.setSummary(proxyName(screen.getContext(), value));
            return true;
        });

        proxySelector.setOnPreferenceClickListener(clicked -> {
            Activity activity = getActivity();
            if (activity == null) return true;
            boolean actJa = SettingsUi.isJapanese(activity);
            String[] proxyLabels = actJa ? PROXY_NAMES : PROXY_NAMES_EN;
            String current = Settings.ADS_PROXY_URL.get().trim();
            int selected = proxyIndex(current);
            SettingsUi.dialog(activity)
                    .setTitle(actJa ? "広告ブロック用プロキシ" : "Ad-block stream proxy")
                    .setSingleChoiceItems(proxyLabels, selected, (dialog, which) -> {
                        String url = PROXY_URLS[which];
                        Settings.ADS_PROXY_URL.save(url);
                        proxySelector.setSummary(proxyLabels[which]);
                        proxy.setSummary(url.isEmpty() ? emptyProxySummary : url);
                        dialog.dismiss();
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
            return true;
        });
        screen.addPreference(proxySelector);
        screen.addPreference(proxy);

        Preference note = new Preference(SettingsUi.preferenceContext(screen.getContext()));
        note.setSummary(ja
                ? "任意設定。ライブ配信をプロキシ経由で読み込むと映像内広告を回避できる場合があります。なお、サブスク加入中や Twitch Turbo など元々広告なしの配信は自動的にプロキシを通さず再生します。\n\nURL 内の {channel} はチャンネル名に置き換わります（省略時は末尾に付与）。公開プロキシが不調または接続失敗した場合は通常の Twitch 接続へ自動で切り替わります。"
                : "Optional. Loading live streams via a proxy can bypass stitched ads. Ad-free Sub/Turbo streams automatically bypass the proxy.\n\n{channel} in the URL is replaced with the channel login. Automatically falls back to direct Twitch playback if the proxy fails.");
        note.setSelectable(false);
        screen.addPreference(note);
    }

    private static int proxyIndex(String value) {
        String trimmed = value == null ? "" : value.trim();
        if (trimmed.isEmpty() || "off".equalsIgnoreCase(trimmed)) return 0;
        for (int i = 0; i < PROXY_URLS.length; i++) {
            if (PROXY_URLS[i].equals(trimmed)) return i;
        }
        return -1;
    }

    private static String proxyName(android.content.Context ctx, String value) {
        boolean ja = SettingsUi.isJapanese(ctx);
        int index = proxyIndex(value);
        if (index >= 0) return (ja ? PROXY_NAMES : PROXY_NAMES_EN)[index];
        return ja ? "カスタムプロキシ URL" : "Custom proxy URL";
    }

    private void addEmoteSettings(PreferenceScreen screen) {
        boolean ja = SettingsUi.isJapanese(screen.getContext());
        addSwitch(screen, Settings.EMOTES_THIRD_PARTY,
                ja ? "サードパーティスタンプを表示" : "Third-party emotes",
                ja ? "ライブチャットで 7TV / BTTV / FFZ のスタンプを表示します。"
                        : "Shows 7TV, BTTV, and FFZ emotes in live chat.");
        addSwitch(screen, Settings.EMOTES_ANIMATED,
                ja ? "アニメーションスタンプ" : "Animated emotes",
                ja ? "動くサードパーティスタンプを再生します。オフにすると静止画で表示します。"
                        : "Animates third-party emotes. Turn off to render static frames.");
        addSwitch(screen, Settings.EMOTES_PICKER,
                ja ? "スタンプ選択画面に追加" : "Add to emote picker",
                ja ? "Twitch 標準のスタンプ一覧に 7TV / BTTV / FFZ スタンプを追加します。"
                        : "Adds 7TV, BTTV, and FFZ emotes to Twitch's native emote picker.");
        addSwitch(screen, Settings.EMOTES_AUTOCOMPLETE,
                ja ? "入力時のスタンプ候補表示" : "Emote autocomplete",
                ja ? "チャット入力中に 7TV / BTTV / FFZ スタンプの予測候補を表示します。"
                        : "Shows 7TV, BTTV, and FFZ emote suggestions while typing in chat.");
        addSwitch(screen, Settings.EMOTES_TAP_PREVIEW,
                ja ? "スタンプタップでプレビュー表示" : "Tap emote to preview",
                ja ? "チャット内の 7TV / BTTV / FFZ スタンプをタップしたとき、詳細カードを開きます。"
                        : "Opens a preview card when tapping 7TV, BTTV, or FFZ emotes in chat.");
        addSwitch(screen, Settings.EMOTES_ZERO_WIDTH,
                ja ? "重ねがけ（Zero-width）スタンプを許可" : "Zero-width / overlay emotes",
                ja ? "前のスタンプに重ねて表示するタイプのサードパーティスタンプを有効にします。"
                        : "Enables third-party zero-width emotes that overlay the previous emote.");
    }

    private void addChatSettings(PreferenceScreen screen) {
        boolean ja = SettingsUi.isJapanese(screen.getContext());
        addSwitch(screen, Settings.CHAT_DELETED_MESSAGES,
                ja ? "削除されたメッセージを残す" : "Show deleted messages",
                ja ? "モデレーター等に削除されたチャットを画面上から消さずに残します。"
                        : "Keeps chat messages deleted by moderators visible.");
        Preference deletedMessageStyle = new Preference(SettingsUi.preferenceContext(screen.getContext()));
        deletedMessageStyle.setTitle(ja ? "削除済みメッセージの表示方法" : "Deleted message style");
        deletedMessageStyle.setSummary(deletedMessageStyleName(screen.getContext(), Settings.CHAT_DELETED_MESSAGES_STYLE.get()));
        deletedMessageStyle.setOnPreferenceClickListener(clicked -> {
            Activity activity = getActivity();
            if (activity == null) return true;
            boolean actJa = SettingsUi.isJapanese(activity);
            String[] names = actJa
                    ? new String[]{"モデレーター表示（標準）", "取り消し線", "グレー表示"}
                    : new String[]{"Mod (default)", "Strikethrough", "Grey"};
            String[] values = {"mod", "strikethrough", "grey"};
            int selected = deletedMessageStyleIndex(Settings.CHAT_DELETED_MESSAGES_STYLE.get());
            SettingsUi.dialog(activity)
                    .setTitle(actJa ? "削除済みメッセージの表示方法" : "Deleted message style")
                    .setSingleChoiceItems(names, selected, (dialog, which) -> {
                        Settings.CHAT_DELETED_MESSAGES_STYLE.save(values[which]);
                        deletedMessageStyle.setSummary(names[which]);
                        dialog.dismiss();
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
            return true;
        });
        screen.addPreference(deletedMessageStyle);

        addSwitch(screen, Settings.CHAT_TIMESTAMPS,
                ja ? "タイムスタンプを表示" : "Chat timestamps",
                ja ? "チャットメッセージの先頭に送信時刻を表示します。"
                        : "Shows timestamps before chat messages.");
        addSwitch(screen, Settings.CHAT_MENTION_HIGHLIGHT,
                ja ? "自分へのメンションを強調" : "Mention highlighting",
                ja ? "自分のアカウント名宛てのチャットメッセージを色付きで目立たせます。"
                        : "Highlights chat messages that mention your username.");
        addColor(screen, Settings.CHAT_MENTION_HIGHLIGHT_COLOR,
                ja ? "メンション強調の色" : "Mention highlight color");
        addSwitch(screen, Settings.CHAT_MENTION_SOUND,
                ja ? "メンション時に通知音を鳴らす" : "Mention sound",
                ja ? "自分宛ての新しいメンションが届いたときに短い通知音を再生します。"
                        : "Plays a short notification sound when you are mentioned.");
        addSlider(screen, Settings.CHAT_MENTION_SOUND_COOLDOWN_MS, 1000,
                ja ? "通知音のクールダウン" : "Mention sound cooldown",
                value -> value == 0
                        ? (ja ? "連続再生（待ち時間なし）" : "No cooldown")
                        : (ja ? ((value / 1000) + " 秒間隔") : ((value / 1000) + " s")));
        addSwitch(screen, Settings.LANDSCAPE_CHAT_SIZE_ENABLED,
                ja ? "横画面チャットの幅を変更" : "Custom landscape chat width",
                ja ? "横画面オーバーレイチャットの横幅をカスタム設定に合わせます。"
                        : "Applies a custom width to the landscape chat overlay.");
        addSlider(screen, Settings.LANDSCAPE_CHAT_SIZE, 5,
                ja ? "横画面チャットの幅" : "Landscape chat width",
                value -> ja ? ("画面幅の " + value + "%") : (value + "% of screen width"));
        addSwitch(screen, Settings.LANDSCAPE_CHAT_OPACITY_ENABLED,
                ja ? "横画面チャットの背景透明度を変更" : "Custom landscape chat opacity",
                ja ? "横画面オーバーレイチャットの透明度をカスタム設定に合わせます。"
                        : "Applies a custom background opacity to the landscape chat overlay.");
        addSlider(screen, Settings.LANDSCAPE_CHAT_OPACITY, 5,
                ja ? "横画面チャットの透明度" : "Landscape chat opacity",
                value -> value + "%");
        addSwitch(screen, Settings.HIDE_LANDSCAPE_CHAT_INPUT,
                ja ? "全画面チャットで入力欄を非表示" : "Hide fullscreen chat input bar",
                ja ? "横画面（全画面）でコメント欄を表示している間、コメント入力欄を隠してコメント一覧を広く表示します。"
                        : "Hides the chat input box in fullscreen landscape mode to show more messages.");
    }

    private static int deletedMessageStyleIndex(String value) {
        if ("strikethrough".equalsIgnoreCase(value)) return 1;
        if ("grey".equalsIgnoreCase(value)) return 2;
        return 0;
    }

    private static String deletedMessageStyleName(android.content.Context ctx, String value) {
        boolean ja = SettingsUi.isJapanese(ctx);
        if ("strikethrough".equalsIgnoreCase(value)) return ja ? "取り消し線" : "Strikethrough";
        if ("grey".equalsIgnoreCase(value) || "gray".equalsIgnoreCase(value)) return ja ? "グレー表示" : "Grey";
        return ja ? "モデレーター表示（標準）" : "Mod (default)";
    }

    private void addPlayerSettings(PreferenceScreen screen) {
        boolean ja = SettingsUi.isJapanese(screen.getContext());
        addNetworkQualitySettings(screen);
        addSwitch(screen, Settings.SHOW_VIDEO_STATS_BUTTON,
                ja ? "再生統計ボタンを表示" : "Show Video Stats button",
                ja ? "リロードボタンのすぐ左に Twitch 標準のライブ再生統計パネルを開くボタンを追加します。"
                        : "Adds a button next to Reload to open Twitch's native live video stats panel.");
        addSwitch(screen, Settings.SHOW_REFRESH_BUTTON,
                ja ? "配信リロードボタンを表示" : "Show Reload Stream button",
                ja ? "ミュートボタンのすぐ左に 1 タップで映像を読み込み直すボタンを追加します。"
                        : "Adds a single-tap Reload Stream button next to the mute button.");
        addSwitch(screen, Settings.BRIGHTNESS_GESTURE,
                ja ? "スワイプで画面の明るさ調整" : "Brightness gesture",
                ja ? "横画面で映像左半分を上下にスワイプして画面の明るさを変更します。"
                        : "Swipe vertically on the left half of the landscape player to adjust brightness.");
        addSwitch(screen, Settings.VOLUME_GESTURE,
                ja ? "スワイプで音量調整" : "Volume gesture",
                ja ? "横画面で映像右半分を上下にスワイプしてメディア音量を変更します。"
                        : "Swipe vertically on the right half of the landscape player to adjust volume.");
        addSwitch(screen, Settings.GESTURE_OSD,
                ja ? "スワイプ調整の数値オーバーレイを表示" : "Gesture OSD overlay",
                ja ? "明るさや音量をスワイプ調整している間、ゲージと数値を画面に表示します。"
                        : "Shows a level bar and percentage while adjusting brightness or volume.");
        addSwitch(screen, Settings.DISABLE_LANDSCAPE_SWIPE_TO_PORTRAIT,
                ja ? "横画面からの縦戻りスワイプを防止" : "Disable landscape swipe-to-portrait",
                ja ? "横画面再生中に上下スワイプで縦画面へ戻る動作をブロックします。オフで Twitch 標準の動作に戻ります。"
                        : "Blocks vertical swipe-to-collapse while watching in landscape.");
        addSwitch(screen, Settings.HIDE_PLAYER_CREATE_CLIP_BUTTON,
                ja ? "クリップ作成ボタンを非表示" : "Hide Create Clip button",
                ja ? "プレイヤー上のクリップ作成ボタンを隠します。"
                        : "Hides the Create Clip button on the player overlay.");
        addSwitch(screen, Settings.HIDE_PLAYER_LIVE_SHARE_BUTTON,
                ja ? "共有ボタンを非表示" : "Hide Live Share button",
                ja ? "プレイヤー上の配信共有ボタンを隠します。"
                        : "Hides the Share button on the player overlay.");
        addSwitch(screen, Settings.HIDE_CAST_BUTTON,
                ja ? "キャストボタンを非表示" : "Hide Cast button",
                ja ? "プレイヤー上の Chromecast 接続ボタンを隠します。"
                        : "Hides the Chromecast button on the player overlay.");
    }

    private void addNetworkQualitySettings(PreferenceScreen screen) {
        boolean ja = SettingsUi.isJapanese(screen.getContext());
        SwitchPreference toggle = new SwitchPreference(SettingsUi.preferenceContext(screen.getContext()));
        toggle.setKey(Settings.AUTO_NETWORK_QUALITY.key);
        toggle.setDefaultValue(Settings.AUTO_NETWORK_QUALITY.defaultValue);
        toggle.setTitle(ja ? "回線別の自動画質切替" : "Auto quality per network");
        toggle.setSummary(ja
                ? "Wi-Fi 接続時とモバイル回線時で、通常再生・マルチ視聴の画質を自動検知して切り替えます。"
                : "Automatically switches stream quality between Wi-Fi and mobile data presets.");
        toggle.setOnPreferenceChangeListener((changed, newValue) -> {
            Settings.AUTO_NETWORK_QUALITY.save(Boolean.TRUE.equals(newValue));
            app.morphe.extension.player.NetworkQualityManager.onSettingsChanged();
            return true;
        });
        screen.addPreference(toggle);

        addQualityPresetPreference(screen, Settings.WIFI_QUALITY, ja ? "Wi-Fi 接続時の画質" : "Wi-Fi quality preset");
        addQualityPresetPreference(screen, Settings.MOBILE_QUALITY, ja ? "モバイル回線時の画質" : "Mobile data quality preset");
    }

    private void addQualityPresetPreference(PreferenceScreen screen, StringSetting setting, String title) {
        Preference pref = new Preference(SettingsUi.preferenceContext(screen.getContext()));
        pref.setTitle(title);
        pref.setSummary(app.morphe.extension.player.NetworkQualityManager.labelForPreset(screen.getContext(), setting.get()));
        pref.setOnPreferenceClickListener(clicked -> {
            Activity activity = getActivity();
            if (activity == null) return true;
            String[] values = app.morphe.extension.player.NetworkQualityManager.PRESET_VALUES;
            String[] labels = app.morphe.extension.player.NetworkQualityManager.presetLabels(activity);
            int selected = app.morphe.extension.player.NetworkQualityManager.indexForPreset(setting.get());
            SettingsUi.dialog(activity)
                    .setTitle(title)
                    .setSingleChoiceItems(labels, selected, (dialog, which) -> {
                        if (which >= 0 && which < values.length) {
                            setting.save(values[which]);
                            pref.setSummary(labels[which]);
                            app.morphe.extension.player.NetworkQualityManager.onSettingsChanged();
                        }
                        dialog.dismiss();
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
            return true;
        });
        screen.addPreference(pref);
    }

    private void addHomeSettings(PreferenceScreen screen) {
        boolean ja = SettingsUi.isJapanese(screen.getContext());
        addHomeSwitch(screen, Settings.HIDE_CREATE_BUTTON,
                ja ? "配信開始（＋）ボタンを非表示" : "Hide Create (+) button",
                ja ? "ホーム画面下の真ん中にある配信開始（＋）ボタンを隠します。"
                        : "Hides the center Create (+) button in the bottom navigation bar.");
        addHomeSwitch(screen, Settings.HIDE_TURBO_UPSELL,
                ja ? "広告なし（Turbo）案内を非表示" : "Hide Go Ad-Free / Turbo",
                ja ? "フォロー中画面に出る「広告なし／Turbo」の案内ボタンを隠します。"
                        : "Hides the Go Ad-Free / Turbo upsell from the Following feed.");
        addHomeSwitch(screen, Settings.HIDE_RESUME_WATCHING,
                ja ? "視聴を再開（Continue Watching）を非表示" : "Hide Continue Watching",
                ja ? "フォロー中画面から「視聴を再開」セクションを取り除きます。"
                        : "Removes the Continue Watching section from the Following feed.");
        addHomeSwitch(screen, Settings.HIDE_OFFLINE_CHANNELS,
                ja ? "オフラインチャンネル欄を非表示" : "Hide Offline Channels",
                ja ? "フォロー中画面からオフライン中のフォローチャンネル一覧を取り除きます。"
                        : "Removes the Offline Channels section from the Following feed.");
    }

    private void addHomeSwitch(PreferenceGroup group, BooleanSetting setting, String title, String summary) {
        SwitchPreference preference =
                new SwitchPreference(SettingsUi.preferenceContext(group.getContext()));
        preference.setKey(setting.key);
        preference.setDefaultValue(setting.defaultValue);
        preference.setTitle(title);
        preference.setSummary(summary);
        preference.setOnPreferenceChangeListener((changed, newValue) -> {
            setting.save(Boolean.TRUE.equals(newValue));
            if (setting == Settings.HIDE_RESUME_WATCHING
                    || setting == Settings.HIDE_OFFLINE_CHANNELS) {
                app.morphe.extension.appearance.HidePromotionsPatch
                        .onHomeSectionSettingChanged();
            } else if (setting == Settings.DISABLE_BUGSNAG) {
                PrivacySupport.beforeCrashReport();
            }
            return true;
        });
        group.addPreference(preference);
    }

    private void addPrivacySettings(PreferenceScreen screen) {
        boolean ja = SettingsUi.isJapanese(screen.getContext());
        addSwitch(screen, Settings.DISABLE_COMSCORE,
                ja ? "Comscore 計測を無効化" : "Disable Comscore",
                ja ? "Twitch の Comscore 視聴計測コンポーネントの起動を防ぎます。"
                        : "Prevents Twitch's Comscore measurement component from starting.");
        addSwitch(screen, Settings.DISABLE_BUGSNAG,
                ja ? "クラッシュレポート送信を無効化" : "Disable crash reporting (Bugsnag)",
                ja ? "Twitch の自動クラッシュレポート収集（Bugsnag）を無効にします。"
                        : "Disables Twitch's automatic Bugsnag crash reporting.");
    }

    @Override public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        View list = super.onCreateView(inflater, container, savedInstanceState);
        if (!SECTION_DANMAKU.equals(section)) return list;
        LinearLayout layout = new LinearLayout(getActivity());
        layout.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams previewParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        previewParams.gravity = Gravity.CENTER_HORIZONTAL;
        int margin = SettingsUi.dp(getActivity(), 12f);
        previewParams.setMargins(margin, margin, margin, SettingsUi.dp(getActivity(), 6f));
        layout.addView(new DanmakuPreview(getActivity()), previewParams);
        layout.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return layout;
    }

    @Override public void onViewCreated(View view, Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        try {
            SettingsUi.applySettingsView(view);
        } catch (Throwable error) {
            Utils.logError("Failed to apply Kizu settings appearance", error);
        }
        view.setClickable(true);
    }

    @Override public void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == FontPreference.REQUEST_IMPORT_FONT && fontPreference != null) {
            fontPreference.onActivityResult(resultCode, data);
            return;
        }
        if (SettingsBackup.onActivityResult(getActivity(), requestCode, resultCode, data)) return;
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override public void onResume() {
        super.onResume();
        try {
            View settingsView = getView();
            if (settingsView != null) SettingsUi.applySettingsView(settingsView);
            Activity activity = getActivity();
            TextView title = activity == null ? null : SettingsPatch.findToolbarTitle(activity);
            if (title == null) return;
            if (previousTitle == null) previousTitle = title.getText();
            title.setText(title(activity, section));
        } catch (Throwable error) {
            Utils.logError("Failed to resume Kizu settings screen", error);
        }
    }

    @Override public void onDestroyView() {
        try {
            Activity activity = getActivity();
            TextView title = activity == null ? null : SettingsPatch.findToolbarTitle(activity);
            if (title != null && previousTitle != null) title.setText(previousTitle);
        } catch (Throwable error) {
            Utils.logError("Failed to restore Twitch settings title", error);
        } finally {
            super.onDestroyView();
        }
    }

    private static String title(android.content.Context ctx, String section) {
        if (section == null) return SettingsPatch.TITLE;
        boolean ja = SettingsUi.isJapanese(ctx);
        switch (section) {
            case SECTION_GENERAL: return ja ? "全般" : "General";
            case SECTION_APPEARANCE: return ja ? "外観・表示" : "Appearance";
            case SECTION_DANMAKU: return ja ? "弾幕コメント" : "Danmaku Comments";
            case SECTION_ADS: return ja ? "広告ブロック" : "Ad Blocking";
            case SECTION_EMOTES: return ja ? "スタンプ" : "Emotes";
            case SECTION_CHAT: return ja ? "チャット" : "Chat";
            case SECTION_PRIVACY: return ja ? "プライバシー" : "Privacy";
            case SECTION_HOME: return ja ? "ホーム・ナビゲーション" : "Home & Navigation";
            case SECTION_PLAYER: return ja ? "プレイヤー操作" : "Player Controls";
            case SECTION_WATCHLOG: return ja ? "視聴ログ" : "Watch Log";
            default: return SettingsPatch.TITLE;
        }
    }

    private void addWatchLogSettings(PreferenceScreen screen) {
        boolean ja = SettingsUi.isJapanese(screen.getContext());
        addSwitch(screen, Settings.WATCHLOG_ENABLED,
                ja ? "視聴時間を記録" : "Record watch time",
                ja ? "再生中のチャンネルと時間を1分ごとに視聴ログへ送ります。"
                        : "Sends the watched channel and duration to your watch log server every minute.");
        Preference url = new TextPreference(SettingsUi.preferenceContext(screen.getContext()), Settings.WATCHLOG_SERVER_URL,
                "https://watchlog.example.workers.dev", ja ? "未設定" : "Not set");
        url.setTitle(ja ? "サーバーURL" : "Server URL");
        screen.addPreference(url);
        Preference key = new SecretTextPreference(SettingsUi.preferenceContext(screen.getContext()), Settings.WATCHLOG_API_KEY);
        key.setTitle(ja ? "APIキー" : "API key");
        screen.addPreference(key);
        Preference note = new Preference(SettingsUi.preferenceContext(screen.getContext()));
        note.setSummary(ja
                ? "送るのはチャンネル名・秒数・端末名だけです。通信できないときは最大6時間分まで溜めて再送します。設定のエクスポートにはAPIキーも含まれるので、ファイルの扱いに注意してください。"
                : "Only sends channel name, seconds, and device name. Queues up to 6 hours offline and retries automatically. API keys are excluded from settings exports.");
        note.setSelectable(false);
        screen.addPreference(note);
    }

    private void addSwitch(PreferenceGroup group, BooleanSetting setting, String title, String summary) {
        SwitchPreference preference = new SwitchPreference(SettingsUi.preferenceContext(group.getContext()));
        preference.setKey(setting.key);
        preference.setDefaultValue(setting.defaultValue);
        preference.setTitle(title);
        preference.setSummary(summary);
        group.addPreference(preference);
    }

    private static void addSlider(PreferenceGroup group, IntSetting setting, int step, String title, SliderPreference.Formatter formatter) {
        Preference preference = new SliderPreference(SettingsUi.preferenceContext(group.getContext()), setting, step, formatter);
        preference.setTitle(title);
        group.addPreference(preference);
    }

    private static void addColor(PreferenceGroup group, IntSetting setting, String title) {
        Preference preference = new ColorPreference(SettingsUi.preferenceContext(group.getContext()), setting);
        preference.setTitle(title);
        group.addPreference(preference);
    }
}

