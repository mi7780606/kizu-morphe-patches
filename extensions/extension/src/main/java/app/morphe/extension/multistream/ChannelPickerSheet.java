package app.morphe.extension.multistream;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import app.morphe.extension.KizuRuntime;
import app.morphe.extension.Utils;
import app.morphe.extension.settings.SettingsUi;
import app.morphe.extension.settings.TwitchUi;

/**
 * Twitch-styled BottomSheet for searching live channels/games by keyword (just like Twitch's
 * native search), picking followed live channels, or pasting a direct channel ID/URL.
 */
final class ChannelPickerSheet {
    interface OnChannelPicked {
        void onPicked(String login, String displayName);
    }

    private static final long SEARCH_DEBOUNCE_MS = 350L;
    private static final int MAX_IMAGE_BYTES = 1024 * 1024;
    private static final Pattern VALID_LOGIN_PATTERN = Pattern.compile("^[a-z0-9_]{3,25}$");
    private static final Set<String> RESERVED_TWITCH_PATHS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "videos", "directory", "downloads", "settings", "search", "activate",
                    "subscriptions", "wallet", "inventory", "drops", "turbo", "prime",
                    "friends", "messages", "jobs", "p", "legal", "login", "signup", "logout")));

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ThreadPoolExecutor IMAGE_EXECUTOR = createImageExecutor();

    private static ThreadPoolExecutor createImageExecutor() {
        AtomicInteger ids = new AtomicInteger(1);
        ThreadFactory factory = r -> {
            Thread t = new Thread(r, "kizu-picker-img-" + ids.getAndIncrement());
            t.setPriority(Thread.MIN_PRIORITY);
            t.setDaemon(true);
            return t;
        };
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                2, 2, 15L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(64), factory,
                new ThreadPoolExecutor.DiscardOldestPolicy());
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    private static final LruCache<String, Bitmap> THUMB_CACHE = new LruCache<>(3 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return Math.max(1, value.getByteCount());
        }
    };

    private ChannelPickerSheet() {}

    static void trimMemory() {
        THUMB_CACHE.evictAll();
    }

    static Dialog show(Context context, String titleText, Set<String> activeLogins, OnChannelPicked callback) {
        return show(context, titleText, activeLogins, callback, null);
    }

    static Dialog show(Context context, String titleText, Set<String> activeLogins,
                       OnChannelPicked callback, Runnable onDismiss) {
        if (context == null || callback == null) return null;
        Activity hostAct = Utils.findActivity(context);
        if (hostAct != null && (hostAct.isFinishing() || hostAct.isDestroyed())) return null;
        Dialog dlg = TwitchUi.createBottomSheet(context);
        final AtomicBoolean sheetClosed = new AtomicBoolean(false);
        Window w = dlg.getWindow();
        if (w != null) {
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        }

        int pad = TwitchUi.dp(context, 16f);
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, 0, pad, pad);
        root.addView(TwitchUi.dragHandle(context));

        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(0, TwitchUi.dp(context, 4f), 0, TwitchUi.dp(context, 10f));

        TextView title = new TextView(context);
        title.setText(titleText != null ? titleText : "配信を追加");
        title.setTextColor(SettingsUi.primaryTextColor(context));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));
        header.addView(TwitchUi.createCloseButton(context, dlg::dismiss));
        root.addView(header);

        // Search input row (keyword search + URL/ID support)
        LinearLayout inputRow = new LinearLayout(context);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        inputRow.setGravity(Gravity.CENTER_VERTICAL);

        FrameLayout inputWrap = new FrameLayout(context);
        EditText edit = TwitchUi.createPillInput(context, "配信者・ゲーム名で検索 / URL");
        edit.setSingleLine(true);
        edit.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        edit.setPadding(TwitchUi.dp(context, 14f), TwitchUi.dp(context, 10f),
                TwitchUi.dp(context, 34f), TwitchUi.dp(context, 10f));
        inputWrap.addView(edit, new FrameLayout.LayoutParams(-1, -2));

        TextView clearBtn = new TextView(context);
        clearBtn.setText("✕");
        clearBtn.setTextColor(SettingsUi.secondaryTextColor(context));
        clearBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        clearBtn.setGravity(Gravity.CENTER);
        clearBtn.setVisibility(View.GONE);
        clearBtn.setClickable(true);
        clearBtn.setFocusable(true);
        int clearSize = TwitchUi.dp(context, 30f);
        FrameLayout.LayoutParams clrLp = new FrameLayout.LayoutParams(clearSize, clearSize, Gravity.END | Gravity.CENTER_VERTICAL);
        clrLp.rightMargin = TwitchUi.dp(context, 4f);
        inputWrap.addView(clearBtn, clrLp);

        LinearLayout.LayoutParams wrapLp = new LinearLayout.LayoutParams(0, -2, 1f);
        wrapLp.rightMargin = TwitchUi.dp(context, 8f);
        inputRow.addView(inputWrap, wrapLp);

        TextView searchBtn = TwitchUi.createPrimaryButton(context, "検索");
        inputRow.addView(searchBtn, new LinearLayout.LayoutParams(-2, -2));

        LinearLayout.LayoutParams irLp = new LinearLayout.LayoutParams(-1, -2);
        irLp.bottomMargin = TwitchUi.dp(context, 10f);
        root.addView(inputRow, irLp);

        TextView subTitle = new TextView(context);
        subTitle.setText("フォロー中のライブ配信");
        subTitle.setTextColor(SettingsUi.secondaryTextColor(context));
        subTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        subTitle.setTypeface(Typeface.DEFAULT_BOLD);
        subTitle.setPadding(0, 0, 0, TwitchUi.dp(context, 6f));
        root.addView(subTitle);

        int maxListH = Math.round(context.getResources().getDisplayMetrics().heightPixels * 0.48f);
        ScrollView scroll = new ScrollView(context) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int bounded = View.MeasureSpec.makeMeasureSpec(maxListH, View.MeasureSpec.AT_MOST);
                super.onMeasure(widthMeasureSpec, bounded);
            }
        };
        LinearLayout listBox = new LinearLayout(context);
        listBox.setOrientation(LinearLayout.VERTICAL);
        showLoading(context, listBox);

        scroll.addView(listBox, new ViewGroup.LayoutParams(-1, -2));
        root.addView(scroll, new LinearLayout.LayoutParams(-1, -2));

        TwitchUi.prepareBottomSheet(dlg, context, root);
        dlg.setContentView(root);
        try {
            dlg.show();
        } catch (WindowManager.BadTokenException ex) {
            sheetClosed.set(true);
            return null;
        }

        Context appCtx = context.getApplicationContext();
        AtomicInteger searchSeq = new AtomicInteger(0);
        @SuppressWarnings("unchecked")
        final List<MultiStreamApi.ChannelInfo>[] followedCache = new List[]{null};
        final Runnable[] pendingDebounce = new Runnable[1];

        Runnable renderFollowed = () -> {
            if (sheetClosed.get()) return;
            subTitle.setText("フォロー中のライブ配信");
            List<MultiStreamApi.ChannelInfo> items = followedCache[0];
            if (items == null) {
                showLoading(context, listBox);
                return;
            }
            listBox.removeAllViews();
            if (items.isEmpty()) {
                addEmptyMessage(context, listBox,
                        "フォロー中のライブ配信が見つかりませんでした。\n上の検索欄から配信者名やゲーム名で探せます。");
                return;
            }
            for (MultiStreamApi.ChannelInfo info : items) {
                boolean active = activeLogins != null && activeLogins.contains(info.login);
                listBox.addView(buildRow(context, info, active, sheetClosed, () -> {
                    if (active) {
                        Toast.makeText(context, "この配信はすでに視聴中です", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    hideKeyboard(context, edit);
                    dlg.dismiss();
                    callback.onPicked(info.login, info.displayName);
                }));
            }
        };

        Runnable renderLocalFollowedPreview = () -> {
            if (sheetClosed.get()) return;
            List<MultiStreamApi.ChannelInfo> cached = followedCache[0];
            String q = edit.getText() == null ? "" : edit.getText().toString().trim().toLowerCase(Locale.ROOT);
            if (cached == null || cached.isEmpty() || q.isEmpty()) {
                showLoading(context, listBox);
                return;
            }
            List<MultiStreamApi.ChannelInfo> matched = new ArrayList<>();
            for (MultiStreamApi.ChannelInfo info : cached) {
                if ((info.login != null && info.login.toLowerCase(Locale.ROOT).contains(q))
                        || (info.displayName != null && info.displayName.toLowerCase(Locale.ROOT).contains(q))
                        || (info.game != null && info.game.toLowerCase(Locale.ROOT).contains(q))) {
                    matched.add(info);
                }
            }
            if (matched.isEmpty()) {
                showLoading(context, listBox);
                return;
            }
            listBox.removeAllViews();
            for (MultiStreamApi.ChannelInfo info : matched) {
                boolean active = activeLogins != null && activeLogins.contains(info.login);
                listBox.addView(buildRow(context, info, active, sheetClosed, () -> {
                    if (active) {
                        Toast.makeText(context, "この配信はすでに視聴中です", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    hideKeyboard(context, edit);
                    dlg.dismiss();
                    callback.onPicked(info.login, info.displayName);
                }));
            }
        };

        Runnable executeSearch = () -> {
            if (pendingDebounce[0] != null) {
                MAIN.removeCallbacks(pendingDebounce[0]);
                pendingDebounce[0] = null;
            }
            String raw = edit.getText() == null ? "" : edit.getText().toString().trim();
            if (raw.isEmpty()) {
                searchSeq.incrementAndGet();
                renderFollowed.run();
                return;
            }

            // If user pasted a direct Twitch URL (https://www.twitch.tv/xxx), open directly.
            String urlLogin = extractLoginFromUrl(raw);
            if (urlLogin != null) {
                hideKeyboard(context, edit);
                dlg.dismiss();
                callback.onPicked(urlLogin, urlLogin);
                return;
            }

            int seq = searchSeq.incrementAndGet();
            subTitle.setText("「" + raw + "」を検索中...");
            renderLocalFollowedPreview.run();

            KizuRuntime.ioExecutor().execute(() -> {
                List<MultiStreamApi.ChannelInfo> results = MultiStreamApi.searchLiveChannels(appCtx, raw);
                MAIN.post(() -> {
                    if (!dlg.isShowing() || searchSeq.get() != seq) return;
                    listBox.removeAllViews();
                    int liveCount = 0;
                    boolean directLoginPresent = false;
                    String directCandidate = extractDirectLoginCandidate(raw);
                    for (MultiStreamApi.ChannelInfo info : results) {
                        if (info.live) liveCount++;
                        if (directCandidate != null && directCandidate.equals(info.login)) {
                            directLoginPresent = true;
                        }
                    }

                    subTitle.setText(liveCount > 0
                            ? "「" + raw + "」の検索結果（ライブ " + liveCount + "件）"
                            : "「" + raw + "」の検索結果");

                    if (results.isEmpty()) {
                        addEmptyMessage(context, listBox,
                                "「" + raw + "」に一致する配信が見つかりませんでした。");
                    } else {
                        for (MultiStreamApi.ChannelInfo info : results) {
                            boolean active = activeLogins != null && activeLogins.contains(info.login);
                            listBox.addView(buildRow(context, info, active, sheetClosed, () -> {
                                if (active) {
                                    Toast.makeText(context, "この配信はすでに視聴中です", Toast.LENGTH_SHORT).show();
                                    return;
                                }
                                if (!info.live) {
                                    Toast.makeText(context, "このチャンネルは現在オフラインです", Toast.LENGTH_SHORT).show();
                                    return;
                                }
                                hideKeyboard(context, edit);
                                dlg.dismiss();
                                callback.onPicked(info.login, info.displayName);
                            }));
                        }
                    }

                    // Always allow opening an exact channel ID directly if not already listed.
                    if (directCandidate != null && !directLoginPresent) {
                        listBox.addView(buildDirectOpenRow(context, directCandidate, () -> {
                            hideKeyboard(context, edit);
                            dlg.dismiss();
                            callback.onPicked(directCandidate, directCandidate);
                        }));
                    }
                });
            });
        };

        clearBtn.setOnClickListener(v -> {
            edit.setText("");
            searchSeq.incrementAndGet();
            renderFollowed.run();
        });

        searchBtn.setOnClickListener(v -> {
            hideKeyboard(context, edit);
            executeSearch.run();
        });

        edit.setOnEditorActionListener((v, actionId, event) -> {
            hideKeyboard(context, edit);
            executeSearch.run();
            return true;
        });

        edit.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                String text = s == null ? "" : s.toString().trim();
                clearBtn.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
                boolean isUrl = extractLoginFromUrl(text) != null;
                searchBtn.setText(isUrl ? "開く" : "検索");

                if (pendingDebounce[0] != null) {
                    MAIN.removeCallbacks(pendingDebounce[0]);
                    pendingDebounce[0] = null;
                }
                if (text.isEmpty()) {
                    searchSeq.incrementAndGet();
                    renderFollowed.run();
                    return;
                }
                if (isUrl) return;
                subTitle.setText("「" + text + "」を検索中...");
                renderLocalFollowedPreview.run();
                Runnable run = () -> {
                    if (dlg.isShowing()) executeSearch.run();
                };
                pendingDebounce[0] = run;
                MAIN.postDelayed(run, SEARCH_DEBOUNCE_MS);
            }
        });

        dlg.setOnDismissListener(d -> {
            sheetClosed.set(true);
            hideKeyboard(context, edit);
            searchSeq.incrementAndGet();
            if (pendingDebounce[0] != null) {
                MAIN.removeCallbacks(pendingDebounce[0]);
                pendingDebounce[0] = null;
            }
            if (onDismiss != null) {
                try { onDismiss.run(); } catch (Throwable ignored) {}
            }
        });

        // Initial load of followed live channels
        KizuRuntime.ioExecutor().execute(() -> {
            if (sheetClosed.get()) return;
            List<MultiStreamApi.ChannelInfo> items = MultiStreamApi.fetchFollowedLive(appCtx);
            MAIN.post(() -> {
                followedCache[0] = items != null ? items : Collections.emptyList();
                if (sheetClosed.get() || !dlg.isShowing()) return;
                String cur = edit.getText() == null ? "" : edit.getText().toString().trim();
                if (cur.isEmpty()) {
                    renderFollowed.run();
                }
            });
        });
        return dlg;
    }

    private static void showLoading(Context context, LinearLayout listBox) {
        listBox.removeAllViews();
        ProgressBar progress = new ProgressBar(context);
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                TwitchUi.dp(context, 28f), TwitchUi.dp(context, 28f));
        pLp.gravity = Gravity.CENTER_HORIZONTAL;
        pLp.topMargin = TwitchUi.dp(context, 18f);
        pLp.bottomMargin = TwitchUi.dp(context, 18f);
        listBox.addView(progress, pLp);
    }

    private static void addEmptyMessage(Context context, LinearLayout listBox, String message) {
        TextView empty = new TextView(context);
        empty.setText(message);
        empty.setTextColor(SettingsUi.secondaryTextColor(context));
        empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(0, TwitchUi.dp(context, 16f), 0, TwitchUi.dp(context, 16f));
        listBox.addView(empty);
    }

    private static View buildDirectOpenRow(Context c, String login, Runnable onClick) {
        TextView row = new TextView(c);
        row.setText("＋ チャンネルID「" + login + "」を直接追加");
        row.setTextColor(SettingsUi.accentColor(c));
        row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        row.setTypeface(Typeface.DEFAULT_BOLD);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(TwitchUi.dp(c, 10f), TwitchUi.dp(c, 12f), TwitchUi.dp(c, 10f), TwitchUi.dp(c, 12f));
        row.setBackground(TwitchUi.selectableBackground(c));
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(v -> onClick.run());
        return row;
    }

    private static String extractLoginFromUrl(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        String lower = s.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("https://") && !lower.startsWith("http://")
                && !lower.contains("twitch.tv/")) {
            return null;
        }
        String normalized = (lower.startsWith("http://") || lower.startsWith("https://"))
                ? s : ("https://" + s);
        try {
            Uri uri = Uri.parse(normalized);
            String host = uri.getHost();
            if (host == null) return null;
            host = host.toLowerCase(Locale.ROOT);
            if ("clips.twitch.tv".equals(host)) return null;
            if (!"twitch.tv".equals(host) && !host.endsWith(".twitch.tv")) return null;
            if ("player.twitch.tv".equals(host)) {
                String ch = uri.getQueryParameter("channel");
                if (ch == null) return null;
                String clean = ch.replace("@", "").trim().toLowerCase(Locale.ROOT);
                return VALID_LOGIN_PATTERN.matcher(clean).matches() ? clean : null;
            }
            List<String> segs = uri.getPathSegments();
            if (segs == null || segs.isEmpty()) return null;
            String first = segs.get(0).replace("@", "").trim().toLowerCase(Locale.ROOT);
            String candidate;
            if (("popout".equals(first) || "moderator".equals(first)) && segs.size() >= 2) {
                candidate = segs.get(1).replace("@", "").trim().toLowerCase(Locale.ROOT);
            } else {
                candidate = first;
            }
            if (RESERVED_TWITCH_PATHS.contains(candidate)) return null;
            if (segs.size() >= 2 && "clip".equalsIgnoreCase(segs.get(1))) return null;
            return VALID_LOGIN_PATTERN.matcher(candidate).matches() ? candidate : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String extractDirectLoginCandidate(String raw) {
        if (raw == null) return null;
        String candidate = raw.trim().replace("@", "").toLowerCase(Locale.ROOT);
        return VALID_LOGIN_PATTERN.matcher(candidate).matches() ? candidate : null;
    }

    private static void hideKeyboard(Context context, View anchor) {
        try {
            InputMethodManager imm = (InputMethodManager) context.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null && anchor != null) {
                imm.hideSoftInputFromWindow(anchor.getWindowToken(), 0);
            }
        } catch (Throwable ignored) {}
    }

    private static View buildRow(Context c, MultiStreamApi.ChannelInfo info, boolean active,
                                 AtomicBoolean sheetClosed, Runnable onClick) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(TwitchUi.dp(c, 4f), TwitchUi.dp(c, 8f), TwitchUi.dp(c, 4f), TwitchUi.dp(c, 8f));
        row.setBackground(TwitchUi.selectableBackground(c));
        row.setAlpha(active ? 0.62f : (info.live ? 1f : 0.65f));
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(v -> onClick.run());

        int bgAlt = SettingsUi.alternateBackgroundColor(c);
        if (info.live) {
            FrameLayout thumbBox = new FrameLayout(c);
            thumbBox.setBackground(TwitchUi.roundedRect(bgAlt, TwitchUi.dp(c, 6f), 0, 0));
            thumbBox.setClipToOutline(true);

            ImageView thumb = new ImageView(c);
            thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
            thumbBox.addView(thumb, new FrameLayout.LayoutParams(-1, -1));
            int thumbW = TwitchUi.dp(c, 104f);
            int thumbH = TwitchUi.dp(c, 58f);
            loadImage(info.previewUrl, thumb, thumbW, thumbH, sheetClosed);

            TextView viewers = new TextView(c);
            viewers.setText("● " + formatViewers(info.viewers));
            viewers.setTextColor(Color.WHITE);
            viewers.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
            viewers.setTypeface(Typeface.DEFAULT_BOLD);
            viewers.setPadding(TwitchUi.dp(c, 4f), TwitchUi.dp(c, 1f), TwitchUi.dp(c, 4f), TwitchUi.dp(c, 1f));
            viewers.setBackground(TwitchUi.roundedRect(0xCC0E0E10, TwitchUi.dp(c, 3f), 0, 0));
            FrameLayout.LayoutParams vLp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.LEFT);
            vLp.setMargins(TwitchUi.dp(c, 4f), 0, 0, TwitchUi.dp(c, 4f));
            thumbBox.addView(viewers, vLp);

            row.addView(thumbBox, new LinearLayout.LayoutParams(TwitchUi.dp(c, 104f), TwitchUi.dp(c, 58f)));
        }

        LinearLayout infoCol = new LinearLayout(c);
        infoCol.setOrientation(LinearLayout.VERTICAL);
        infoCol.setPadding(TwitchUi.dp(c, info.live ? 10f : 4f), 0, TwitchUi.dp(c, 6f), 0);

        LinearLayout nameRow = new LinearLayout(c);
        nameRow.setGravity(Gravity.CENTER_VERTICAL);

        ImageView avatar = new ImageView(c);
        avatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(bgAlt);
        avatar.setBackground(circle);
        avatar.setClipToOutline(true);
        int avSize = TwitchUi.dp(c, info.live ? 18f : 28f);
        nameRow.addView(avatar, new LinearLayout.LayoutParams(avSize, avSize));
        loadImage(info.avatarUrl, avatar, avSize, avSize, sheetClosed);

        String displayLabel = info.displayName;
        if (!info.login.equalsIgnoreCase(info.displayName)) {
            displayLabel = info.displayName + " (" + info.login + ")";
        }

        TextView name = new TextView(c);
        name.setText(displayLabel);
        name.setTextColor(SettingsUi.primaryTextColor(c));
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setPadding(TwitchUi.dp(c, 6f), 0, TwitchUi.dp(c, 4f), 0);
        nameRow.addView(name, new LinearLayout.LayoutParams(0, -2, 1f));

        if (active) {
            TextView pill = new TextView(c);
            pill.setText("視聴中");
            pill.setTextColor(Color.WHITE);
            pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            pill.setTypeface(Typeface.DEFAULT_BOLD);
            pill.setPadding(TwitchUi.dp(c, 6f), TwitchUi.dp(c, 2f), TwitchUi.dp(c, 6f), TwitchUi.dp(c, 2f));
            pill.setBackground(TwitchUi.roundedRect(SettingsUi.accentStrongColor(c), TwitchUi.dp(c, 4f), 0, 0));
            nameRow.addView(pill);
        } else if (!info.live) {
            TextView pill = new TextView(c);
            pill.setText("オフライン");
            pill.setTextColor(SettingsUi.secondaryTextColor(c));
            pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            pill.setPadding(TwitchUi.dp(c, 6f), TwitchUi.dp(c, 2f), TwitchUi.dp(c, 6f), TwitchUi.dp(c, 2f));
            pill.setBackground(TwitchUi.roundedRect(bgAlt, TwitchUi.dp(c, 4f), 0, 0));
            nameRow.addView(pill);
        }
        infoCol.addView(nameRow);

        if (!info.title.isEmpty()) {
            TextView titleTv = new TextView(c);
            titleTv.setText(info.title);
            titleTv.setTextColor(SettingsUi.secondaryTextColor(c));
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            titleTv.setSingleLine(true);
            titleTv.setEllipsize(TextUtils.TruncateAt.END);
            titleTv.setPadding(0, TwitchUi.dp(c, 2f), 0, 0);
            infoCol.addView(titleTv);
        }

        if (!info.game.isEmpty()) {
            TextView gameTv = new TextView(c);
            gameTv.setText(info.game);
            gameTv.setTextColor(SettingsUi.secondaryTextColor(c));
            gameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            gameTv.setSingleLine(true);
            gameTv.setEllipsize(TextUtils.TruncateAt.END);
            infoCol.addView(gameTv);
        }

        row.addView(infoCol, new LinearLayout.LayoutParams(0, -2, 1f));
        return row;
    }

    private static String formatViewers(int n) {
        if (n >= 10000) return String.format(Locale.JAPAN, "%.1f万人", n / 10000f);
        return String.format(Locale.JAPAN, "%,d人", n);
    }

    private static void loadImage(String url, ImageView into, int reqW, int reqH, AtomicBoolean sheetClosed) {
        if (url == null || url.isEmpty() || (sheetClosed != null && sheetClosed.get())) return;
        Bitmap cached = THUMB_CACHE.get(url);
        if (cached != null) {
            into.setImageBitmap(cached);
            return;
        }
        into.setImageBitmap(null);
        into.setTag(url);
        WeakReference<ImageView> ref = new WeakReference<>(into);
        IMAGE_EXECUTOR.execute(() -> {
            if (sheetClosed != null && sheetClosed.get()) return;
            ImageView precheck = ref.get();
            if (precheck == null || !url.equals(precheck.getTag())) return;
            HttpURLConnection con = null;
            try {
                con = (HttpURLConnection) new URL(url).openConnection();
                con.setConnectTimeout(5000);
                con.setReadTimeout(7000);
                int code = con.getResponseCode();
                if (code < 200 || code >= 300) return;
                byte[] bytes;
                try (InputStream in = con.getInputStream()) {
                    ByteArrayOutputStream bufOut = new ByteArrayOutputStream();
                    byte[] chunk = new byte[4096];
                    int total = 0;
                    int n;
                    while ((n = in.read(chunk)) != -1) {
                        if (sheetClosed != null && sheetClosed.get()) return;
                        total += n;
                        if (total > MAX_IMAGE_BYTES) return;
                        bufOut.write(chunk, 0, n);
                    }
                    bytes = bufOut.toByteArray();
                }
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
                opts.inSampleSize = computeInSampleSize(opts.outWidth, opts.outHeight, reqW, reqH);
                opts.inJustDecodeBounds = false;
                Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
                if (bmp == null) return;
                THUMB_CACHE.put(url, bmp);
                MAIN.post(() -> {
                    if (sheetClosed != null && sheetClosed.get()) return;
                    ImageView target = ref.get();
                    if (target != null && url.equals(target.getTag())) {
                        target.setImageBitmap(bmp);
                    }
                });
            } catch (Throwable ignored) {
            } finally {
                if (con != null) con.disconnect();
            }
        });
    }

    private static int computeInSampleSize(int rawW, int rawH, int reqW, int reqH) {
        int inSampleSize = 1;
        if (rawW <= 0 || rawH <= 0 || reqW <= 0 || reqH <= 0) return 1;
        while ((rawH / inSampleSize) > reqH * 2 || (rawW / inSampleSize) > reqW * 2) {
            inSampleSize *= 2;
        }
        return inSampleSize;
    }
}
