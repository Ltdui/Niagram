/* Niagram joined-chat media feed. Distributed under the repository's GPL terms. */
package org.telegram.ui;

import android.app.Activity;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.PagerSnapHelper;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileStreamLoadOperation;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.Components.MediaActivity;
import org.telegram.ui.Components.ShareAlert;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.VideoPlayer;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import top.nkbe.niagram.helpers.ChatLockManager;

public final class MediaFeedFragment extends BaseFragment implements NotificationCenter.NotificationCenterDelegate {
    private static final int EXPLORE = 0, ALL_MEDIA = 1, GROUP_VIDEOS = 2, CHANNEL_FLOW = 3;
    private final int mode;
    private Integer previousOrientation;
    private static final int PER_CHAT_LIMIT = 8;
    private static final int CHAT_QUERIES_PER_BATCH = 4;
    private static final int DISCOVERY_TIMEOUT_MS = 12_000;
    private static final int SEARCH_TIMEOUT_MS = 20_000;
    private static final int MAX_CONSECUTIVE_EMPTY_PAGES = 3;
    private final ArrayList<MessageObject> media = new ArrayList<>();
    private final HashSet<String> seen = new HashSet<>();
    private final HashSet<String> deleted = new HashSet<>();
    private final PagerSnapHelper snap = new PagerSnapHelper();
    private RecyclerView list;
    private LinearLayoutManager layout;
    private RecyclerView.Adapter<?> adapter;
    private TextView status;
    private ProgressBar loadingView;
    private VideoPlayer player;
    private MediaPage playingPage;
    private boolean loading, end, failed, foreground, destroyed;
    private boolean muted = true;
    private SharedPreferences settings;
    private boolean autoplay, wifiOnly, dataSaver;
    private long selectedSource;
    private boolean videosOnly;
    private ImageButton sourceControl;
    private TextView videoControl;
    private float playbackSpeed = 1f;
    private final Runnable progressTick = new Runnable() {
        @Override public void run() {
            if (player == null || playingPage == null || !foreground) return;
            playingPage.syncProgress();
            AndroidUtilities.runOnUIThread(this, 500);
        }
    };
    private boolean previewOpen;
    private int activeRequest;
    private final ArrayDeque<SourceCursor> sources = new ArrayDeque<>();
    private final ArrayDeque<SourceCursor> retrySources = new ArrayDeque<>();
    private final HashSet<Long> knownSources = new HashSet<>();
    private final ArrayList<MessageObject> batch = new ArrayList<>();
    private int emptyPages;
    private int requestSequence;
    private Runnable searchTimeout;
    private int discoveryFolder = -1;
    private int nextDiscoveryFolder;
    private int batchesSinceDiscovery;
    private long retryAfterMs;
    private boolean discoveryStalled;
    private final Runnable cooldownRefresh = this::refreshStatus;
    private final Runnable discoveryTimeout = () -> {
        if (discoveryFolder == -1 || destroyed) return;
        discoveryFolder = -1;
        discoveryStalled = true;
        queryNext(CHAT_QUERIES_PER_BATCH, false);
    };

    private static final class SourceCursor {
        final long dialogId;
        int offsetId;
        SourceCursor(long dialogId) { this.dialogId = dialogId; }
    }

    public MediaFeedFragment(int account) {
        this(account, EXPLORE);
    }

    private MediaFeedFragment(int account, int mode) {
        setCurrentAccount(account);
        this.mode = mode;
        videosOnly = mode == GROUP_VIDEOS;
    }

    @Override public boolean onFragmentCreate() {
        if (!super.onFragmentCreate()) return false;
        if (mode == EXPLORE) return true;
        getNotificationCenter().addObserver(this, NotificationCenter.dialogsNeedReload);
        getNotificationCenter().addObserver(this, NotificationCenter.messagesDeleted);
        getNotificationCenter().addObserver(this, NotificationCenter.didUpdateConnectionState);
        settings = getMessagesController().getMainSettings();
        autoplay = settings.getBoolean("media_feed_autoplay", true);
        wifiOnly = settings.getBoolean("media_feed_wifi_only", true);
        dataSaver = settings.getBoolean("media_feed_data_saver", false);
        return true;
    }

    @Override public View createView(Context context) {
        if (mode == EXPLORE) return createExplore(context);
        actionBar.setTitle(mode == GROUP_VIDEOS ? wording(context, "Group Videos", "গ্রুপ ভিডিও")
                : mode == CHANNEL_FLOW ? wording(context, "Channel Flow", "চ্যানেল ফ্লো")
                : localText(context, R.string.MediaFeedTitle));
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.createMenu().addItem(1, R.drawable.ic_ab_other)
                .setContentDescription(text(R.string.MediaFeedOptions));
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override public void onItemClick(int id) {
                if (id == -1) finishFragment();
                if (id == 1) {
                    if (mode == CHANNEL_FLOW) showChannelOptions();
                    else showOptions();
                }
            }
        });
        FrameLayout root = new FrameLayout(context);
        root.setBackgroundColor(Color.BLACK);
        list = new RecyclerView(context);
        layout = new LinearLayoutManager(context);
        adapter = mode == CHANNEL_FLOW ? new ChannelAdapter() : new FeedAdapter();
        list.setLayoutManager(layout);
        list.setAdapter(adapter);
        list.setItemAnimator(null);
        list.setItemViewCacheSize(1);
        layout.setItemPrefetchEnabled(!dataSaver);
        list.setOverScrollMode(View.OVER_SCROLL_NEVER);
        snap.attachToRecyclerView(null);
        if (mode != CHANNEL_FLOW) snap.attachToRecyclerView(list);
        LinearLayout body = new LinearLayout(context);
        body.setOrientation(LinearLayout.VERTICAL);
        root.addView(body, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout filters = new LinearLayout(context);
        filters.setBackgroundColor(0xff202024);
        body.addView(filters, new LinearLayout.LayoutParams(-1, -2));
        sourceControl = iconControl(context);
        sourceControl.setImageResource(R.drawable.ic_filter_list);
        sourceControl.setOnClickListener(v -> showSources());
        videoControl = control(context);
        videoControl.setOnClickListener(v -> {
            videosOnly = !videosOnly;
            refreshFilters();
            resetFeed();
        });
        if (mode == GROUP_VIDEOS) {
            filters.setGravity(Gravity.END);
            filters.addView(sourceControl, new LinearLayout.LayoutParams(AndroidUtilities.dp(56), -2));
        } else {
            filters.addView(sourceControl, new LinearLayout.LayoutParams(0, -2, 1));
        }
        if (mode == ALL_MEDIA) filters.addView(videoControl, new LinearLayout.LayoutParams(0, -2, 1));
        if (mode == CHANNEL_FLOW) {
            TextView refresh = control(context);
            refresh.setText(wording(context, "Refresh", "রিফ্রেশ"));
            refresh.setOnClickListener(v -> resetFeed());
            filters.addView(refresh, new LinearLayout.LayoutParams(0, -2, 1));
        }
        refreshFilters();
        FrameLayout content = new FrameLayout(context);
        body.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        content.addView(list, new FrameLayout.LayoutParams(-1, -1));
        status = new TextView(context);
        status.setTextColor(Color.WHITE);
        status.setBackgroundColor(0xe8202024);
        status.setTextSize(14);
        status.setGravity(Gravity.CENTER);
        status.setMinHeight(AndroidUtilities.dp(48));
        status.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(8),
                AndroidUtilities.dp(12), AndroidUtilities.dp(8));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setOnClickListener(v -> {
            if (!loading && !end && SystemClock.elapsedRealtime() >= retryAfterMs) {
                failed = false;
                emptyPages = 0;
                discoveryStalled = false;
                sources.addAll(retrySources);
                retrySources.clear();
                loadPage();
            }
        });
        FrameLayout.LayoutParams statusParams = new FrameLayout.LayoutParams(-1, -2,
                Gravity.TOP);
        content.addView(status, statusParams);
        loadingView = new ProgressBar(context);
        content.addView(loadingView, new FrameLayout.LayoutParams(AndroidUtilities.dp(40),
                AndroidUtilities.dp(40), Gravity.CENTER));
        list.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrollStateChanged(@NonNull RecyclerView view, int state) {
                if (state == RecyclerView.SCROLL_STATE_IDLE) activateVisible();
                else if (player != null) player.pause();
            }
        });
        fragmentView = root;
        refreshStatus();
        return root;
    }

    private View createExplore(Context context) {
        actionBar.setTitle(wording(context, "Explore", "এক্সপ্লোর"));
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override public void onItemClick(int id) {
                if (id == -1) finishFragment();
            }
        });
        android.widget.ScrollView scroll = new android.widget.ScrollView(context);
        scroll.setBackgroundColor(getThemedColor(org.telegram.ui.ActionBar.Theme.key_windowBackgroundGray));
        LinearLayout rows = new LinearLayout(context);
        rows.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(rows, new FrameLayout.LayoutParams(-1, -2));
        exploreRow(rows, wording(context, "Content search", "কনটেন্ট খোঁজো"), () -> {
            DialogsActivity search = new DialogsActivity(null);
            search.setCurrentAccount(currentAccount);
            search.setSearchString("");
            presentFragment(search);
        });
        exploreRow(rows, wording(context, "Group Videos", "গ্রুপ ভিডিও"),
                () -> presentFragment(new MediaFeedFragment(currentAccount, GROUP_VIDEOS)));
        exploreRow(rows, wording(context, "Channel Subscriptions", "সাবস্ক্রাইব করা চ্যানেল"),
                () -> presentFragment(new MediaFeedFragment(currentAccount, CHANNEL_FLOW)));
        exploreRow(rows, wording(context, "Music Playlist", "মিউজিক প্লেলিস্ট"), this::showMusicSources);
        fragmentView = scroll;
        return scroll;
    }

    private void exploreRow(LinearLayout parent, String label, Runnable onClick) {
        TextView row = control(parent.getContext());
        row.setText(label);
        row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        row.setTextColor(getThemedColor(org.telegram.ui.ActionBar.Theme.key_windowBackgroundWhiteBlackText));
        row.setTextSize(17);
        row.setMinHeight(AndroidUtilities.dp(56));
        int pad = AndroidUtilities.dp(16);
        row.setPaddingRelative(pad, 0, pad, 0);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = AndroidUtilities.dp(2);
        FrameLayout surface = new FrameLayout(parent.getContext());
        surface.setBackgroundColor(getThemedColor(org.telegram.ui.ActionBar.Theme.key_windowBackgroundWhite));
        surface.addView(row, new FrameLayout.LayoutParams(-1, -2));
        parent.addView(surface, params);
        row.setOnClickListener(v -> onClick.run());
    }

    private void showChannelOptions() {
        Activity host = getParentActivity();
        if (host == null) return;
        CharSequence[] options = {wording(host, "Choose channels", "চ্যানেল বাছো"),
                wording(host, "Refresh", "রিফ্রেশ")};
        showDialog(new AlertDialog.Builder(host).setItems(options, (dialog, which) -> {
            if (which == 0) showSources();
            else resetFeed();
        }).create());
    }

    private void showMusicSources() {
        Activity host = getParentActivity();
        if (host == null || currentAccount != UserConfig.selectedAccount) return;
        ArrayList<CharSequence> names = new ArrayList<>();
        ArrayList<Long> ids = new ArrayList<>();
        HashSet<Long> seen = new HashSet<>();
        for (TLRPC.Dialog dialog : getMessagesController().getAllDialogs()) {
            if (!DialogObject.isChatDialog(dialog.id) || !seen.add(dialog.id)) continue;
            TLRPC.Chat chat = getMessagesController().getChat(-dialog.id);
            if (!allowedSource(chat)) continue;
            names.add(chat.title);
            ids.add(dialog.id);
        }
        AlertDialog.Builder dialog = new AlertDialog.Builder(host)
                .setTitle(wording(host, "Music Playlist · choose a source", "মিউজিক প্লেলিস্ট · উৎস বাছো"));
        if (ids.isEmpty()) {
            dialog.setMessage(wording(host, "No groups or channels available.", "কোনো গ্রুপ বা চ্যানেল পাওয়া যায়নি।"));
            dialog.setPositiveButton("OK", null);
        } else {
            dialog.setItems(names.toArray(new CharSequence[0]), (d, which) -> {
                long id = ids.get(which);
                if (!allowedSource(getMessagesController().getChat(-id))) return;
                Bundle args = new Bundle();
                args.putLong("dialog_id", id);
                args.putInt("start_from", org.telegram.ui.Components.SharedMediaLayout.TAB_AUDIO);
                MediaActivity music = new MediaActivity(args, null);
                music.setCurrentAccount(currentAccount);
                presentFragment(music);
            });
        }
        showDialog(dialog.create());
    }

    private static String wording(Context context, String english, String bangla) {
        return "bn".equals(context.getResources().getConfiguration().getLocales().get(0).getLanguage())
                ? bangla : english;
    }

    private boolean onMobileNetwork(Context context) {
        ConnectivityManager manager = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (manager == null) return false;
        NetworkCapabilities capabilities = manager.getNetworkCapabilities(manager.getActiveNetwork());
        return capabilities != null && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR);
    }

    private void toggleLandscape() {
        Activity host = getParentActivity();
        if (host == null) return;
        if (previousOrientation != null) {
            restoreOrientation();
        } else {
            previousOrientation = host.getRequestedOrientation();
            host.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        }
    }

    private void restoreOrientation() {
        if (previousOrientation == null) return;
        int orientation = previousOrientation;
        previousOrientation = null;
        Activity host = getParentActivity();
        if (host != null) host.setRequestedOrientation(orientation);
    }

    private String text(int id) {
        Context context = list == null ? getParentActivity() : list.getContext();
        return localText(context == null ? ApplicationLoader.applicationContext : context, id);
    }

    private static String localText(Context context, int id) {
        String translated = LocaleController.getString(id);
        return translated == null || translated.startsWith("LOC_ERR")
                ? context.getString(id) : translated;
    }

    private TextView control(Context context) {
        TextView view = new TextView(context);
        view.setTextColor(Color.WHITE);
        view.setTextSize(13);
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(AndroidUtilities.dp(48));
        view.setPadding(AndroidUtilities.dp(4), 0, AndroidUtilities.dp(4), 0);
        android.util.TypedValue value = new android.util.TypedValue();
        if (context.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, value, true)) {
            view.setBackgroundResource(value.resourceId);
        }
        return view;
    }

    private ImageButton iconControl(Context context) {
        ImageButton button = new ImageButton(context);
        int target = AndroidUtilities.dp(48);
        int padding = AndroidUtilities.dp(12);
        button.setMinimumWidth(target);
        button.setMinimumHeight(target);
        button.setPadding(padding, padding, padding, padding);
        button.setMaxWidth(AndroidUtilities.dp(56));
        button.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        button.setColorFilter(Color.WHITE);
        android.util.TypedValue value = new android.util.TypedValue();
        if (context.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, value, true)) {
            button.setBackgroundResource(value.resourceId);
        }
        return button;
    }

    private void describeIcon(ImageButton button, String description) {
        button.setContentDescription(description);
        if (android.os.Build.VERSION.SDK_INT >= 26) button.setTooltipText(description);
    }

    private android.graphics.drawable.Drawable reactionIcon() {
        return new android.graphics.drawable.Drawable() {
            final android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            final android.graphics.Path heart = new android.graphics.Path();
            {
                paint.setColor(Color.WHITE);
                paint.setStyle(android.graphics.Paint.Style.STROKE);
                paint.setStrokeWidth(1.8f);
                paint.setStrokeJoin(android.graphics.Paint.Join.ROUND);
                heart.moveTo(12f, 20.5f);
                heart.cubicTo(7f, 16.5f, 3f, 13.4f, 3f, 8.8f);
                heart.cubicTo(3f, 4.4f, 8.8f, 3f, 12f, 7.1f);
                heart.cubicTo(15.2f, 3f, 21f, 4.4f, 21f, 8.8f);
                heart.cubicTo(21f, 13.4f, 17f, 16.5f, 12f, 20.5f);
                heart.close();
            }
            @Override public void draw(@NonNull android.graphics.Canvas canvas) {
                int saved = canvas.save();
                canvas.translate(getBounds().left, getBounds().top);
                canvas.scale(getBounds().width() / 24f, getBounds().height() / 24f);
                canvas.drawPath(heart, paint);
                canvas.restoreToCount(saved);
            }
            @Override public int getIntrinsicWidth() { return AndroidUtilities.dp(24); }
            @Override public int getIntrinsicHeight() { return AndroidUtilities.dp(24); }
            @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); invalidateSelf(); }
            @Override public void setColorFilter(android.graphics.ColorFilter filter) { paint.setColorFilter(filter); invalidateSelf(); }
            @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
        };
    }

    private void refreshFilters() {
        TLRPC.Chat source = selectedSource == 0 ? null : getMessagesController().getChat(-selectedSource);
        String sourceLabel = text(R.string.MediaFeedSources);
        describeIcon(sourceControl, source == null ? sourceLabel : sourceLabel + ": " + source.title);
        sourceControl.setSelected(source != null);
        String videos = text(R.string.MediaShowVideos);
        videoControl.setSelected(videosOnly);
        videoControl.setText(videos + (videosOnly ? "  ✓" : ""));
        videoControl.setContentDescription(option(R.string.MediaShowVideos, videosOnly));
    }

    private void showOptions() {
        if (getParentActivity() == null) return;
        new AlertDialog.Builder(getParentActivity())
                .setTitle(text(R.string.MediaFeedOptions))
                .setItems(new CharSequence[]{
                        text(R.string.MediaFeedSources),
                        option(R.string.MediaFeedAutoplay, autoplay),
                        option(R.string.MediaFeedWifiOnly, wifiOnly),
                        option(R.string.MediaFeedDataSaver, dataSaver)
                }, (dialog, which) -> {
                    if (which == 0) {
                        showSources();
                        return;
                    }
                    if (which == 1) autoplay = !autoplay;
                    if (which == 2) wifiOnly = !wifiOnly;
                    if (which == 3) dataSaver = !dataSaver;
                    settings.edit().putBoolean("media_feed_autoplay", autoplay)
                            .putBoolean("media_feed_wifi_only", wifiOnly)
                            .putBoolean("media_feed_data_saver", dataSaver).apply();
                    layout.setItemPrefetchEnabled(!dataSaver);
                    stopVideo();
                    if (which == 3) adapter.notifyDataSetChanged();
                    list.post(this::activateVisible);
                }).show();
    }

    private String option(int label, boolean on) {
        return text(label) + ": " + text(on ? R.string.MediaFeedOn : R.string.MediaFeedOff);
    }

    private void showSources() {
        if (getParentActivity() == null) return;
        ArrayList<CharSequence> titles = new ArrayList<>();
        ArrayList<Long> ids = new ArrayList<>();
        titles.add(text(R.string.MediaFeedAllSources));
        ids.add(0L);
        HashSet<Long> added = new HashSet<>();
        for (TLRPC.Dialog item : getMessagesController().getAllDialogs()) {
            if (!DialogObject.isChatDialog(item.id) || !added.add(item.id)) continue;
            TLRPC.Chat chat = getMessagesController().getChat(-item.id);
            if (!allowedSource(chat)) continue;
            titles.add(chat.title);
            ids.add(item.id);
        }
        new AlertDialog.Builder(getParentActivity()).setTitle(text(R.string.MediaFeedSources))
                .setItems(titles.toArray(new CharSequence[0]), (dialog, which) -> setSource(ids.get(which)))
                .show();
    }

    private void setSource(long id) {
        if (selectedSource == id) return;
        selectedSource = id;
        refreshFilters();
        resetFeed();
    }

    private void resetFeed() {
        requestSequence++;
        if (activeRequest != 0) getConnectionsManager().cancelRequest(activeRequest, true);
        activeRequest = 0;
        clearSearchTimeout();
        AndroidUtilities.cancelRunOnUIThread(discoveryTimeout);
        discoveryFolder = -1;
        stopVideo();
        batch.clear();
        media.clear();
        seen.clear();
        sources.clear();
        retrySources.clear();
        knownSources.clear();
        loading = end = failed = discoveryStalled = false;
        emptyPages = batchesSinceDiscovery = 0;
        adapter.notifyDataSetChanged();
        layout.scrollToPositionWithOffset(0, 0);
        refreshStatus();
        loadPage();
    }

    private boolean canAutoplay() {
        return MediaFeedPolicy.canAutoplay(autoplay, dataSaver, wifiOnly, ApplicationLoader.isConnectedToWiFi());
    }

    private void collectJoinedSources() {
        for (TLRPC.Dialog dialog : getMessagesController().getAllDialogs()) {
            if (!DialogObject.isChatDialog(dialog.id) || !MediaFeedPolicy.matchesSource(selectedSource, dialog.id)) continue;
            TLRPC.Chat chat = getMessagesController().getChat(-dialog.id);
            if (allowedSource(chat) && knownSources.add(dialog.id)) {
                sources.addLast(new SourceCursor(dialog.id));
            }
        }
    }

    private void loadPage() {
        if (loading || end || destroyed || !foreground) return;
        if (SystemClock.elapsedRealtime() < retryAfterMs) return;
        collectJoinedSources();
        loading = true;
        refreshStatus();
        // Continue discovering newer sources even while a long chat history has more pages.
        if (++batchesSinceDiscovery >= 3 && !discoveryStalled && discoverDialogs()) return;
        queryNext(CHAT_QUERIES_PER_BATCH, true);
    }

    private void queryNext(int remaining, boolean canDiscover) {
        if (destroyed) return;
        if (!foreground || remaining == 0) {
            finishBatch();
            return;
        }
        SourceCursor source = sources.pollFirst();
        while (source != null && !allowedSource(getMessagesController().getChat(-source.dialogId))) {
            knownSources.remove(source.dialogId);
            source = sources.pollFirst();
        }
        if (source == null) {
            if (canDiscover && !discoveryStalled && retrySources.isEmpty() && discoverDialogs()) return;
            finishBatch();
            return;
        }
        final SourceCursor cursor = source;
        TLRPC.TL_messages_search req = new TLRPC.TL_messages_search();
        req.peer = getMessagesController().getInputPeer(cursor.dialogId);
        req.q = "";
        req.filter = mode == CHANNEL_FLOW ? new TLRPC.TL_inputMessagesFilterEmpty()
                : videosOnly ? new TLRPC.TL_inputMessagesFilterVideo() : new TLRPC.TL_inputMessagesFilterPhotoVideo();
        req.limit = dataSaver ? 4 : PER_CHAT_LIMIT;
        req.offset_id = cursor.offsetId;
        int sequence = ++requestSequence;
        int token = getConnectionsManager().sendRequestTyped(req, null, (result, error) ->
                AndroidUtilities.runOnUIThread(() -> {
                    if (destroyed || sequence != requestSequence) return;
                    activeRequest = 0;
                    clearSearchTimeout();
                    if (error != null || result == null) {
                        String reason = error == null || error.text == null ? "" : error.text;
                        if (reason.startsWith("FLOOD_WAIT") || (error != null && error.code == 420)) {
                            int seconds = 30;
                            if (reason.startsWith("FLOOD_WAIT_")) {
                                try {
                                    seconds = Math.max(1, Integer.parseInt(reason.substring("FLOOD_WAIT_".length())));
                                } catch (NumberFormatException ignored) {}
                            }
                            retryAfterMs = SystemClock.elapsedRealtime() + seconds * 1000L;
                            retrySources.addLast(cursor);
                            AndroidUtilities.runOnUIThread(cooldownRefresh, seconds * 1000L);
                            finishBatch();
                            return;
                        }
                        if (!reason.equals("CHANNEL_PRIVATE") && !reason.equals("CHANNEL_INVALID")
                                && !reason.equals("CHAT_ID_INVALID") && !reason.equals("CHAT_ADMIN_REQUIRED")
                                && !reason.equals("PEER_ID_INVALID") && !reason.equals("USER_BANNED_IN_CHANNEL")) {
                            retrySources.addLast(cursor);
                        }
                    } else {
                        getMessagesController().putUsers(result.users, false);
                        getMessagesController().putChats(result.chats, false);
                        consumePage(cursor, result);
                    }
                    queryNext(remaining - 1, false);
                }, 1), ConnectionsManager.RequestFlagFailOnServerErrors);
        activeRequest = token;
        getConnectionsManager().bindRequestToGuid(token, classGuid);
        searchTimeout = () -> {
            if (destroyed || sequence != requestSequence) return;
            requestSequence++;
            searchTimeout = null;
            getConnectionsManager().cancelRequest(token, true);
            activeRequest = 0;
            retrySources.addLast(cursor);
            finishBatch();
        };
        AndroidUtilities.runOnUIThread(searchTimeout, SEARCH_TIMEOUT_MS);
    }

    private void clearSearchTimeout() {
        if (searchTimeout != null) {
            AndroidUtilities.cancelRunOnUIThread(searchTimeout);
            searchTimeout = null;
        }
    }

    private void consumePage(SourceCursor cursor, TLRPC.messages_Messages result) {
        TLRPC.Chat source = getMessagesController().getChat(-cursor.dialogId);
        if (!allowedSource(source)) return;

        int nextOffset = cursor.offsetId;
        for (TLRPC.Message msg : result.messages) {
            if (msg.id <= 0 || MessageObject.getDialogId(msg) != cursor.dialogId) continue;
            if (nextOffset == 0 || msg.id < nextOffset) nextOffset = msg.id;
        }
        getMessagesController().removeDeletedMessagesFromArray(cursor.dialogId, result.messages);
        for (TLRPC.Message msg : result.messages) {
            if (msg.id <= 0 || MessageObject.getDialogId(msg) != cursor.dialogId
                    || deleted.contains(deletedKey(cursor.dialogId, msg.id))
                    || msg.noforwards || msg.ttl != 0 || msg.ttl_period != 0
                    || (msg.media != null && (msg.media.ttl_seconds != 0 || msg.media.spoiler))
                    || (msg.restriction_reason != null && !msg.restriction_reason.isEmpty())) continue;
            MessageObject item = new MessageObject(currentAccount, msg, false, true);
            if (item.isSecretMedia() || item.isSensitive()) continue;
            if (mode == CHANNEL_FLOW) {
                if (!item.isPhoto() && !item.isVideo() && android.text.TextUtils.isEmpty(msg.message)) continue;
            } else if (!item.isPhoto() && !item.isVideo()) {
                continue;
            }
            if (videosOnly && !item.isVideo()) continue;
            if (seen.add(cursor.dialogId + ":" + msg.id)) batch.add(item);
        }
        // Advance past ineligible media, but do not page behind cleared history.
        if (!result.messages.isEmpty() && nextOffset != cursor.offsetId) {
            cursor.offsetId = nextOffset;
            sources.addLast(cursor);
        }
    }

    private boolean discoverDialogs() {
        if (selectedSource != 0) return false;
        MessagesController controller = getMessagesController();
        for (int i = 0; i <= 1; i++) {
            int folder = (nextDiscoveryFolder + i) % 2;
            if (controller.isDialogsEndReached(folder) && controller.isServerDialogsEndReached(folder)) continue;
            discoveryFolder = folder;
            nextDiscoveryFolder = 1 - folder;
            batchesSinceDiscovery = 0;
            AndroidUtilities.runOnUIThread(discoveryTimeout, DISCOVERY_TIMEOUT_MS);
            if (!controller.isLoadingDialogs(folder)) {
                controller.loadDialogs(folder, -1, 100, !controller.isDialogsEndReached(folder));
            }
            return true;
        }
        return false;
    }

    @Override public void didReceivedNotification(int id, int account, Object... args) {
        if (account != currentAccount || destroyed) return;
        if (id == NotificationCenter.didUpdateConnectionState) {
            if (player != null && playingPage != null && !playingPage.manualPlayback && !canAutoplay()) {
                MediaPage page = playingPage;
                stopVideo();
                page.refreshControls();
            }
            if (list != null) list.post(this::activateVisible);
            return;
        }
        if (id == NotificationCenter.messagesDeleted) {
            if (args.length >= 3 && args[0] instanceof List<?> ids && args[1] instanceof Long channel
                    && Boolean.FALSE.equals(args[2])) {
                for (Object value : ids) {
                    if (value instanceof Integer messageId) deleted.add(channel + ":" + messageId);
                }
                batch.removeIf(this::wasDeleted);
                if (media.removeIf(this::wasDeleted)) {
                    stopVideo();
                    if (adapter != null) adapter.notifyDataSetChanged();
                    refreshStatus();
                    if (list != null) list.post(this::activateVisible);
                    if (media.isEmpty() && !failed && !discoveryStalled) loadPage();
                }
            }
            return;
        }
        if (id != NotificationCenter.dialogsNeedReload) return;
        clearRevokedPages();
        if (discoveryFolder != -1 && !getMessagesController().isLoadingDialogs(discoveryFolder)) {
            AndroidUtilities.cancelRunOnUIThread(discoveryTimeout);
            discoveryFolder = -1;
            collectJoinedSources();
            queryNext(CHAT_QUERIES_PER_BATCH, false);
        }
    }

    private String deletedKey(long dialogId, int messageId) {
        TLRPC.Chat source = getMessagesController().getChat(-dialogId);
        long channelId = ChatObject.isChannel(source) ? -dialogId : 0;
        return channelId + ":" + messageId;
    }

    private boolean wasDeleted(MessageObject item) {
        return deleted.contains(deletedKey(item.getDialogId(), item.getId()));
    }

    private void finishBatch() {
        loading = false;
        batch.removeIf(item -> !allowedSource(getMessagesController().getChat(-item.getDialogId())));
        batch.sort((a, b) -> Integer.compare(b.messageOwner.date, a.messageOwner.date));
        int start = media.size();
        int added = batch.size();
        media.addAll(batch);
        batch.clear();
        if (added > 0) {
            emptyPages = 0;
            if (adapter != null) adapter.notifyItemRangeInserted(start, added);
        } else {
            emptyPages++;
        }
        failed = !retrySources.isEmpty() && (added == 0 || sources.isEmpty());
        end = sources.isEmpty() && retrySources.isEmpty() && !discoveryStalled
                && (selectedSource != 0 || getMessagesController().isServerDialogsEndReached(0)
                && getMessagesController().isServerDialogsEndReached(1));
        refreshStatus();
        if (list == null) return;
        if (added == 0 && !end && !failed && (!discoveryStalled || !sources.isEmpty()) && emptyPages < MAX_CONSECUTIVE_EMPTY_PAGES) {
            AndroidUtilities.runOnUIThread(this::loadPage, 250);
        } else if (added > 0 && start == 0) {
            list.post(this::activateVisible);
        }
    }

    private boolean allowedSource(TLRPC.Chat chat) {
        return ChatObject.isInChat(chat) && chat.migrated_to == null
                && (mode != GROUP_VIDEOS || !ChatObject.isChannel(chat) || chat.megagroup)
                && (mode != CHANNEL_FLOW || ChatObject.isChannel(chat) && !chat.megagroup)
                && (!ChatObject.isChannel(chat) || chat.access_hash != 0)
                && !ChatLockManager.isChatLocked(currentAccount, -chat.id)
                && !chat.noforwards
                && (chat.restriction_reason == null || chat.restriction_reason.isEmpty());
    }

    private void refreshStatus() {
        if (status == null) return;
        loadingView.setVisibility(loading && media.isEmpty() ? View.VISIBLE : View.GONE);
        boolean coolingDown = SystemClock.elapsedRealtime() < retryAfterMs;
        int message = coolingDown ? R.string.MediaFeedRateLimited
                : failed ? R.string.MediaFeedRetry
                : end && media.isEmpty() ? R.string.MediaFeedEmpty
                : !loading && !end && (discoveryStalled || emptyPages >= MAX_CONSECUTIVE_EMPTY_PAGES)
                    ? R.string.MediaFeedMore : 0;
        status.setVisibility(message != 0 ? View.VISIBLE : View.GONE);
        status.setClickable(!loading && !end && !coolingDown);
        if (message != 0) status.setText(text(message));
    }

    private void activateVisible() {
        if (!foreground || list == null || destroyed || previewOpen || list.getScrollState() != RecyclerView.SCROLL_STATE_IDLE) return;
        if (mode == CHANNEL_FLOW) {
            if (layout.findLastVisibleItemPosition() >= media.size() - 4 && !failed && !discoveryStalled
                    && emptyPages < MAX_CONSECUTIVE_EMPTY_PAGES) loadPage();
            return;
        }
        View view = snap.findSnapView(layout);
        if (!(view instanceof MediaPage)) return;
        MediaPage page = (MediaPage) view;
        TLRPC.Chat source = page.item == null ? null : getMessagesController().getChat(-page.item.getDialogId());
        if (!allowedSource(source)) {
            stopVideo();
            page.clear();
        } else if (playingPage == page && player != null) {
            if (!page.videoPaused && (page.manualPlayback || canAutoplay())) player.play();
            else stopVideo();
        } else {
            stopVideo();
            if (page.item.isVideo() && !page.videoPaused && (page.manualPlayback || canAutoplay())) startVideo(page);
        }
        if (page.item != null) page.refreshControls();
        int index = layout.getPosition(page);
        if (index != RecyclerView.NO_POSITION && index >= media.size() - 4 && !failed && (!discoveryStalled || !sources.isEmpty()) && emptyPages < MAX_CONSECUTIVE_EMPTY_PAGES) {
            loadPage();
        }
    }

    private void clearRevokedPages() {
        if (list == null) return;
        for (int i = 0; i < list.getChildCount(); i++) {
            View child = list.getChildAt(i);
            if (child instanceof ChannelCard) {
                ChannelCard card = (ChannelCard) child;
                if (!card.usable()) card.clear();
            }
            if (child instanceof MediaPage) {
                MediaPage page = (MediaPage) child;
                if (page.item != null && !allowedSource(getMessagesController().getChat(-page.item.getDialogId()))) {
                    if (playingPage == page) stopVideo();
                    page.clear();
                }
            }
        }
    }

    private void startVideo(MediaPage page) {
        TLRPC.Document document = page.item.getDocument();
        if (document == null) return;
        Uri uri = FileStreamLoadOperation.prepareUri(currentAccount, document, page.item);
        if (uri == null) {
            page.info.setText(text(R.string.MediaFeedVideoError));
            return;
        }
        VideoPlayer active = new VideoPlayer();
        player = active;
        playingPage = page;
        page.videoBox.setVisibility(View.VISIBLE);
        page.texture.setAlpha(0f);
        active.setDelegate(new VideoPlayer.VideoPlayerDelegate() {
            @Override public void onStateChanged(boolean play, int state) {}
            @Override public void onError(VideoPlayer p, Exception error) {
                if (player == p) {
                    stopVideo();
                    page.info.setText(text(R.string.MediaFeedVideoError));
                }
            }
            @Override public void onVideoSizeChanged(int w, int h, int rotation, float ratio) {
                if (player == active && w > 0 && h > 0) {
                    if (rotation == 90 || rotation == 270) {
                        int oldWidth = w;
                        w = h;
                        h = oldWidth;
                    }
                    page.videoBox.setAspectRatio(w * ratio / h, rotation);
                    page.wideVideo = w > h;
                    page.refreshControls();
                }
            }
            @Override public void onRenderedFirstFrame() {
                if (player == active) page.texture.setAlpha(1f);
            }
        });
        try {
            active.setTextureView(page.texture);
            active.preparePlayer(uri, "other");
            if (player != active) return;
            active.setLooping(true);
            active.setMute(muted);
            active.setPlaybackSpeed(playbackSpeed);
            active.play();
            AndroidUtilities.cancelRunOnUIThread(progressTick);
            progressTick.run();
        } catch (RuntimeException error) {
            stopVideo();
            page.info.setText(text(R.string.MediaFeedVideoError));
        }
    }

    private void stopVideo() {
        AndroidUtilities.cancelRunOnUIThread(progressTick);
        VideoPlayer old = player;
        MediaPage page = playingPage;
        player = null;
        playingPage = null;
        if (old != null) old.releasePlayer(false);
        if (page != null) {
            page.texture.setAlpha(0f);
            page.videoBox.setVisibility(View.GONE);
            page.syncProgress();
        }
    }

    @Override public void onResume() {
        super.onResume();
        foreground = true;
        if (list != null) {
            clearRevokedPages();
            list.post(this::activateVisible);
            if (media.isEmpty() && !failed && (!discoveryStalled || !sources.isEmpty()) && emptyPages < MAX_CONSECUTIVE_EMPTY_PAGES)
                loadPage();
        }
    }

    @Override public void onPause() {
        foreground = false;
        stopVideo();
        super.onPause();
    }

    @Override public void onFragmentDestroy() {
        restoreOrientation();
        destroyed = true;
        stopVideo();
        snap.attachToRecyclerView(null);
        AndroidUtilities.cancelRunOnUIThread(discoveryTimeout);
        AndroidUtilities.cancelRunOnUIThread(cooldownRefresh);
        clearSearchTimeout();
        getNotificationCenter().removeObserver(this, NotificationCenter.dialogsNeedReload);
        getNotificationCenter().removeObserver(this, NotificationCenter.messagesDeleted);
        getNotificationCenter().removeObserver(this, NotificationCenter.didUpdateConnectionState);
        super.onFragmentDestroy();
    }

    private final class ChannelAdapter extends RecyclerView.Adapter<ChannelHolder> {
        @NonNull @Override public ChannelHolder onCreateViewHolder(@NonNull ViewGroup parent, int type) {
            return new ChannelHolder(new ChannelCard(parent.getContext()));
        }
        @Override public void onBindViewHolder(@NonNull ChannelHolder holder, int position) {
            holder.card.bind(media.get(position));
        }
        @Override public void onViewRecycled(@NonNull ChannelHolder holder) {
            holder.card.clear();
        }
        @Override public int getItemCount() { return media.size(); }
    }

    private static final class ChannelHolder extends RecyclerView.ViewHolder {
        final ChannelCard card;
        ChannelHolder(ChannelCard card) {
            super(card);
            this.card = card;
        }
    }

    private final class ChannelCard extends LinearLayout {
        final TextView heading, caption, expand, translate, link, star;
        final BackupImageView thumbnail;
        MessageObject item;
        boolean expanded;

        ChannelCard(Context context) {
            super(context);
            setOrientation(VERTICAL);
            RecyclerView.LayoutParams params = new RecyclerView.LayoutParams(-1, -2);
            params.bottomMargin = AndroidUtilities.dp(8);
            setLayoutParams(params);
            int padding = AndroidUtilities.dp(16);
            setPadding(padding, padding, padding, 0);
            setBackgroundColor(0xff202024);
            heading = control(context);
            heading.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            heading.setTypeface(Typeface.DEFAULT_BOLD);
            heading.setOnClickListener(v -> openPost());
            addView(heading, new LinearLayout.LayoutParams(-1, -2));
            caption = new TextView(context);
            caption.setTextColor(Color.WHITE);
            caption.setTextSize(16f);
            addView(caption, new LinearLayout.LayoutParams(-1, -2));
            expand = control(context);
            expand.setOnClickListener(v -> {
                if (usable()) {
                    expanded = !expanded;
                    applyExpanded();
                }
            });
            addView(expand, new LinearLayout.LayoutParams(-1, -2));
            translate = control(context);
            translate.setText(wording(context, "Translate", "অনুবাদ করো"));
            translate.setOnClickListener(v -> {
                if (!usable() || getParentActivity() == null) return;
                String language = getResources().getConfiguration().getLocales().get(0).getLanguage();
                org.telegram.ui.Components.TranslateAlert2.showAlert(getParentActivity(),
                        MediaFeedFragment.this, currentAccount,
                        getMessagesController().getInputPeer(item.getDialogId()), item.getId(), false,
                        "und", language, item.messageOwner.message, item.messageOwner.entities,
                        false, null, null);
            });
            addView(translate, new LinearLayout.LayoutParams(-1, -2));
            thumbnail = new BackupImageView(context);
            thumbnail.setAspectFit(true);
            thumbnail.getImageReceiver().setCurrentAccount(currentAccount);
            thumbnail.setOnClickListener(v -> openPost());
            addView(thumbnail, new LinearLayout.LayoutParams(-1, AndroidUtilities.dp(154)));
            LinearLayout footer = new LinearLayout(context);
            addView(footer, new LinearLayout.LayoutParams(-1, -2));
            link = control(context);
            link.setText(wording(context, "Copy link", "লিঙ্ক কপি করো"));
            link.setOnClickListener(v -> {
                if (!usable()) return;
                String username = ChatObject.getPublicUsername(getMessagesController().getChat(-item.getDialogId()));
                if (!android.text.TextUtils.isEmpty(username)) {
                    AndroidUtilities.addToClipboard("https://t.me/" + username + "/" + item.getId());
                }
            });
            footer.addView(link, new LinearLayout.LayoutParams(0, -2, 1));
            star = control(context);
            star.setOnClickListener(v -> {
                if (!usable()) return;
                String key = starKey();
                settings.edit().putBoolean(key, !settings.getBoolean(key, false)).apply();
                updateStar();
            });
            footer.addView(star, new LinearLayout.LayoutParams(0, -2, 1));
        }

        String starKey() {
            return "channel_flow_star_" + item.getDialogId() + "_" + item.getId();
        }

        void updateStar() {
            boolean saved = settings.getBoolean(starKey(), false);
            star.setSelected(saved);
            star.setText(saved ? wording(getContext(), "★ Starred", "★ তারকা দেওয়া") :
                    wording(getContext(), "☆ Star", "☆ তারকা দাও"));
        }

        void applyExpanded() {
            caption.setMaxLines(expanded ? Integer.MAX_VALUE : 4);
            caption.setEllipsize(expanded ? null : android.text.TextUtils.TruncateAt.END);
            expand.setText(expanded ? wording(getContext(), "Show less", "কম দেখাও")
                    : wording(getContext(), "Read more", "আরও পড়ো"));
        }

        boolean usable() {
            return item != null && item.canForwardMessage()
                    && allowedSource(getMessagesController().getChat(-item.getDialogId()));
        }

        void openPost() {
            if (!usable()) return;
            Bundle args = new Bundle();
            args.putLong("chat_id", -item.getDialogId());
            args.putInt("message_id", item.getId());
            if (getMessagesController().checkCanOpenChat(args, MediaFeedFragment.this)) {
                ChatActivity chat = new ChatActivity(args);
                chat.setCurrentAccount(currentAccount);
                presentFragment(chat);
            }
        }

        void bind(MessageObject object) {
            clear();
            TLRPC.Chat chat = getMessagesController().getChat(-object.getDialogId());
            if (!allowedSource(chat)) return;
            item = object;
            if (!usable()) {
                clear();
                return;
            }
            setVisibility(View.VISIBLE);
            String date = android.text.format.DateUtils.formatDateTime(getContext(),
                    object.messageOwner.date * 1000L, android.text.format.DateUtils.FORMAT_SHOW_DATE
                            | android.text.format.DateUtils.FORMAT_SHOW_TIME);
            heading.setText(chat.title + " · " + date
                    + (object.messageOwner.views > 0 ? " · " + object.messageOwner.views
                    + wording(getContext(), " views", " বার দেখা") : ""));
            String body = object.messageOwner.message;
            caption.setText(body);
            expand.setVisibility(body != null && !body.isEmpty() ? View.VISIBLE : View.GONE);
            translate.setVisibility(body != null && !body.isEmpty() ? View.VISIBLE : View.GONE);
            applyExpanded();
            TLRPC.Photo photo = object.getPhoto();
            TLRPC.Document doc = object.getDocument();
            ImageLocation location = object.isPhoto() && photo != null
                    ? ImageLocation.getForPhoto(FileLoader.getClosestPhotoSizeWithSize(photo.sizes, 640), photo)
                    : object.isVideo() && doc != null
                    ? ImageLocation.getForDocument(FileLoader.getClosestPhotoSizeWithSize(doc.thumbs, 480), doc)
                    : null;
            if (location != null) {
                thumbnail.setVisibility(View.VISIBLE);
                thumbnail.setImage(location, "480_320", (android.graphics.drawable.Drawable) null, object);
                thumbnail.setContentDescription(text(R.string.MediaFeedOpen));
            }
            link.setVisibility(android.text.TextUtils.isEmpty(ChatObject.getPublicUsername(chat))
                    ? View.GONE : View.VISIBLE);
            updateStar();
        }

        void clear() {
            item = null;
            expanded = false;
            thumbnail.clearImage();
            thumbnail.setVisibility(View.GONE);
            caption.setText("");
            setVisibility(View.INVISIBLE);
        }
    }

    private final class FeedAdapter extends RecyclerView.Adapter<FeedHolder> {
        @NonNull @Override public FeedHolder onCreateViewHolder(@NonNull ViewGroup parent, int type) {
            return new FeedHolder(new MediaPage(parent.getContext()));
        }
        @Override public void onBindViewHolder(@NonNull FeedHolder holder, int position) {
            holder.page.bind(media.get(position));
        }
        @Override public void onViewRecycled(@NonNull FeedHolder holder) {
            if (playingPage == holder.page) stopVideo();
            holder.page.clear();
        }
        @Override public int getItemCount() { return media.size(); }
    }

    private static final class FeedHolder extends RecyclerView.ViewHolder {
        final MediaPage page;
        FeedHolder(MediaPage page) {
            super(page);
            this.page = page;
        }
    }

    private final class MediaPage extends FrameLayout {
        final BackupImageView image;
        final AspectRatioFrameLayout videoBox;
        final TextureView texture;
        final TextView info, mobileStatus, filename;
        final ImageButton audio, playback, speed, comments, landscape;
        private int lastPlaybackIcon, lastAudioIcon;
        boolean wideVideo;
        final LinearLayout actions, videoControls;
        final SeekBar seek;
        boolean draggingSeek;
        MessageObject item;
        boolean videoPaused, manualPlayback;

        MediaPage(Context context) {
            super(context);
            setLayoutParams(new RecyclerView.LayoutParams(-1, -1));
            image = new BackupImageView(context);
            image.setAspectFit(true);
            image.getImageReceiver().setCurrentAccount(currentAccount);
            addView(image, new LayoutParams(-1, -1));
            videoBox = new AspectRatioFrameLayout(context);
            texture = new TextureView(context);
            videoBox.addView(texture, new LayoutParams(-1, -1, Gravity.CENTER));
            videoBox.setDrawingReady(true);
            addView(videoBox, new LayoutParams(-1, -1, Gravity.CENTER));
            videoBox.setVisibility(View.GONE);
            LinearLayout panel = new LinearLayout(context);
            panel.setOrientation(LinearLayout.VERTICAL);
            panel.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(6),
                    AndroidUtilities.dp(16), AndroidUtilities.dp(14));
            panel.setBackgroundColor(0xbc101014);
            addView(panel, new LayoutParams(-1, -2, Gravity.BOTTOM));
            info = label(context, 16);
            info.setTypeface(Typeface.DEFAULT_BOLD);
            info.setMaxLines(2);
            panel.addView(info, new LinearLayout.LayoutParams(-1, -2));
            filename = label(context, 13);
            filename.setMinHeight(0);
            filename.setMaxLines(2);
            filename.setEllipsize(android.text.TextUtils.TruncateAt.END);
            panel.addView(filename, new LinearLayout.LayoutParams(-1, -2));
            mobileStatus = label(context, 12);
            mobileStatus.setMinHeight(0);
            mobileStatus.setText(wording(context, "Playing on mobile data. Data charges may apply.",
                    "মোবাইল ডেটায় চলছে। ডেটা চার্জ লাগতে পারে।"));
            panel.addView(mobileStatus, new LinearLayout.LayoutParams(-1, -2));
            LinearLayout controls = new LinearLayout(context);
            controls.setOrientation(LinearLayout.VERTICAL);
            panel.addView(controls, new LinearLayout.LayoutParams(-1, -2));
            videoControls = new LinearLayout(context);
            controls.addView(videoControls, new LinearLayout.LayoutParams(-1, -2));
            playback = iconControl(context);
            audio = iconControl(context);
            speed = iconControl(context);
            speed.setImageResource(R.drawable.msg_speed);
            landscape = iconControl(context);
            landscape.setImageResource(R.drawable.msg_photo_rotate);
            landscape.setOnClickListener(v -> {
                if (usableItem() && item.isVideo()) {
                    toggleLandscape();
                    refreshControls();
                }
            });
            controls.addView(landscape, new LinearLayout.LayoutParams(-1, -2));
            videoControls.addView(playback, new LinearLayout.LayoutParams(0, -2, 1));
            videoControls.addView(audio, new LinearLayout.LayoutParams(0, -2, 1));
            videoControls.addView(speed, new LinearLayout.LayoutParams(0, -2, 1));
            seek = new SeekBar(context);
            seek.setMax(1000);
            seek.setContentDescription(text(R.string.MediaFeedVideo));
            controls.addView(seek, new LinearLayout.LayoutParams(-1, AndroidUtilities.dp(48)));
            seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                    if (fromUser && !draggingSeek) seekToProgress(progress);
                }
                @Override public void onStartTrackingTouch(SeekBar bar) { draggingSeek = true; }
                @Override public void onStopTrackingTouch(SeekBar bar) {
                    if (draggingSeek) seekToProgress(bar.getProgress());
                    draggingSeek = false;
                }
            });
            actions = new LinearLayout(context);
            controls.addView(actions, new LinearLayout.LayoutParams(-1, -2));
            addAction(context, 0, R.string.MediaFeedReactInChat, () -> openOriginal(item, false));
            comments = addAction(context, R.drawable.menu_reply, R.string.MediaFeedRepliesInChat, () -> openOriginal(item, true));
            addAction(context, R.drawable.msg_share, R.string.MediaFeedShare, this::shareItem);
            addAction(context, R.drawable.menu_download_round, R.string.MediaFeedOpenToSave, this::openToSave);
            info.setOnClickListener(v -> { if (usableItem()) openOriginal(item, false); });
            playback.setOnClickListener(v -> {
                if (item == null || !item.isVideo()
                        || !allowedSource(getMessagesController().getChat(-item.getDialogId()))) return;
                if (playingPage == this && player != null && !videoPaused) {
                    videoPaused = true;
                    player.pause();
                } else {
                    videoPaused = false;
                    manualPlayback = true;
                    activateVisible();
                }
                refreshControls();
            });
            audio.setOnClickListener(v -> {
                muted = !muted;
                if (player != null) player.setMute(muted);
                refreshControls();
            });
            speed.setOnClickListener(v -> chooseSpeed());
        }

        private ImageButton addAction(Context context, int icon, int description, Runnable action) {
            ImageButton button = iconControl(context);
            if (icon == 0) button.setImageDrawable(reactionIcon());
            else button.setImageResource(icon);
            describeIcon(button, text(description));
            actions.addView(button, new LinearLayout.LayoutParams(0, -2, 1));
            button.setOnClickListener(v -> {
                if (usableItem() && getParentActivity() != null) action.run();
            });
            return button;
        }

        private void chooseSpeed() {
            if (!usableItem() || getParentActivity() == null) return;
            float[] rates = {0.5f, 1f, 1.25f, 1.5f, 2f};
            CharSequence[] labels = new CharSequence[rates.length];
            for (int i = 0; i < rates.length; i++) labels[i] = rates[i] + "×";
            new AlertDialog.Builder(getParentActivity()).setTitle(text(R.string.Speed))
                    .setItems(labels, (dialog, which) -> {
                        playbackSpeed = rates[which];
                        if (player != null) player.setPlaybackSpeed(playbackSpeed);
                        refreshControls();
                    }).show();
        }

        private void seekToProgress(int progress) {
            if (playingPage != this || player == null || !usableItem()) return;
            long duration = player.getDuration();
            if (duration > 0) player.seekTo(Math.round(duration * (progress / 1000d)));
        }

        private void syncProgress() {
            long duration = playingPage == this && player != null ? player.getDuration() : 0;
            seek.setEnabled(duration > 0);
            if (!draggingSeek) {
                long position = duration > 0 ? player.getCurrentPosition() : 0;
                seek.setProgress(duration > 0 ? (int) Math.max(0, Math.min(1000, Math.round(position * 1000d / duration))) : 0);
            }
        }

        private void shareItem() {
            if (currentAccount != UserConfig.selectedAccount) return;
            ArrayList<MessageObject> messages = new ArrayList<>();
            messages.add(item);
            showDialog(new ShareAlert(getParentActivity(), messages, null,
                    ChatObject.isChannel(getMessagesController().getChat(-item.getDialogId())), null, false));
        }

        private void openToSave() {
            // The viewer owns save/download and its permissions for the active account.
            if (currentAccount != UserConfig.selectedAccount) return;
            stopVideo();
            PhotoViewer viewer = PhotoViewer.getInstance();
            viewer.setParentActivity(MediaFeedFragment.this);
            previewOpen = viewer.openPhoto(item, 0L, 0L, 0L,
                    new PhotoViewer.EmptyPhotoViewerProvider() {
                        @Override public void willHidePhotoViewer() {
                            previewOpen = false;
                            if (list != null) list.post(MediaFeedFragment.this::activateVisible);
                        }
                    }, true);
            if (!previewOpen && list != null) list.post(MediaFeedFragment.this::activateVisible);
            refreshControls();
        }

        private boolean usableItem() {
            return item != null && item.canForwardMessage() &&
                    allowedSource(getMessagesController().getChat(-item.getDialogId()));
        }

        private void openOriginal(MessageObject target, boolean openComments) {

                Bundle args = new Bundle();
                args.putLong("chat_id", -target.getDialogId());
                args.putInt("message_id", target.getId());
                if (openComments && target.messageOwner.replies != null && target.messageOwner.replies.comments) {
                    args.putInt("media_feed_comment_message_id", target.getId());
                    args.putLong("media_feed_comment_channel_id", target.messageOwner.replies.channel_id);
                    args.putInt("media_feed_comment_read_max", target.messageOwner.replies.read_max_id);
                }
                if (getMessagesController().checkCanOpenChat(args, MediaFeedFragment.this)) {
                    ChatActivity chat = new ChatActivity(args);
                    chat.setCurrentAccount(currentAccount);
                    presentFragment(chat);
                }
        }

        private TextView label(Context c, int sp) {
            TextView view = new TextView(c);
            view.setTextSize(sp);
            view.setTextColor(Color.WHITE);
            view.setMinHeight(AndroidUtilities.dp(48));
            view.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            return view;
        }

        void bind(MessageObject object) {
            clear();
            TLRPC.Chat chat = getMessagesController().getChat(-object.getDialogId());
            if (!allowedSource(chat)) return;
            item = object;
            info.setText(chat.title);
            image.setContentDescription(text(object.isVideo()
                    ? R.string.MediaFeedVideo : R.string.MediaFeedPhoto));
            ImageLocation location = null;
            TLRPC.Photo photo = object.getPhoto();
            TLRPC.Document doc = object.getDocument();
            if (object.isVideo() && doc != null) {
                for (TLRPC.DocumentAttribute attribute : doc.attributes) {
                    if (attribute instanceof TLRPC.TL_documentAttributeFilename) {
                        filename.setText(attribute.file_name);
                    }
                    if (attribute instanceof TLRPC.TL_documentAttributeVideo) {
                        wideVideo = attribute.w > attribute.h;
                    }
                }
            }
            filename.setVisibility(filename.length() > 0 ? View.VISIBLE : View.GONE);
            if (object.isPhoto() && photo != null) {
                location = ImageLocation.getForPhoto(
                        FileLoader.getClosestPhotoSizeWithSize(photo.sizes, dataSaver ? 400 : 1280), photo);
            } else if (doc != null) {
                location = ImageLocation.getForDocument(
                        FileLoader.getClosestPhotoSizeWithSize(doc.thumbs, dataSaver ? 320 : 720), doc);
            }
            if (location != null) image.setImage(location, dataSaver ? "320_540" : "720_1200",
                    (android.graphics.drawable.Drawable) null, object);
            boolean hasComments = object.messageOwner.replies != null && object.messageOwner.replies.comments;
            describeIcon(comments, text(hasComments ? R.string.MediaFeedComments : R.string.MediaFeedRepliesInChat));
            info.setContentDescription(chat.title + ", " + text(R.string.MediaFeedOpen));
            videoControls.setVisibility(object.isVideo() ? View.VISIBLE : View.GONE);
            seek.setVisibility(object.isVideo() ? View.VISIBLE : View.GONE);
            actions.setVisibility(View.VISIBLE);
            refreshControls();
        }

        void refreshControls() {
            boolean playing = playingPage == this && player != null && !videoPaused;
            int playIcon = playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play;
            int audioIcon = muted ? R.drawable.news_muted : R.drawable.news_unmuted;
            if (lastPlaybackIcon != playIcon) {
                lastPlaybackIcon = playIcon;
                playback.setImageResource(playIcon);
                describeIcon(playback, text(playing ? R.string.MediaFeedPause : R.string.MediaFeedPlay));
            }
            if (lastAudioIcon != audioIcon) {
                lastAudioIcon = audioIcon;
                audio.setImageResource(audioIcon);
                describeIcon(audio, text(muted ? R.string.MediaFeedUnmute : R.string.MediaFeedMute));
            }
            describeIcon(speed, text(R.string.Speed) + ": " + playbackSpeed + "×");
            describeIcon(landscape, previousOrientation == null
                    ? wording(getContext(), "Watch in landscape", "ল্যান্ডস্কেপে দেখো")
                    : wording(getContext(), "Exit landscape", "ল্যান্ডস্কেপ বন্ধ করো"));
            landscape.setVisibility(item != null && item.isVideo() && (wideVideo || previousOrientation != null)
                    ? View.VISIBLE : View.GONE);
            mobileStatus.setVisibility(playingPage == this && player != null && !videoPaused && onMobileNetwork(getContext())
                    ? View.VISIBLE : View.GONE);
            syncProgress();
        }

        void clear() {
            item = null;
            videoPaused = false;
            manualPlayback = false;
            info.setText("");
            image.clearImage();
            image.setContentDescription(null);
            draggingSeek = false;
            wideVideo = false;
            landscape.setVisibility(View.GONE);
            mobileStatus.setVisibility(View.GONE);
            filename.setText("");
            filename.setVisibility(View.GONE);
            seek.setVisibility(View.GONE);
            syncProgress();
            videoControls.setVisibility(View.GONE);
            actions.setVisibility(View.GONE);
        }
    }
}
