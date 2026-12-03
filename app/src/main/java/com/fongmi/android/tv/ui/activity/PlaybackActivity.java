package com.fongmi.android.tv.ui.activity;

import android.annotation.SuppressLint;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.util.Log;
import android.util.SparseBooleanArray;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.Observer;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.session.MediaController;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerSeekView;
import androidx.media3.ui.PlayerView;
import androidx.media3.ui.SubtitleView;
import androidx.media3.ui.TimeBar;
import androidx.media3.ui.danmaku.Danmaku;
import androidx.media3.ui.danmaku.DanmakuConfig;

import com.fongmi.android.tv.Constant;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.giantscreen.GiantScreenController;
import com.fongmi.android.tv.playback.PlaybackIntent;
import com.fongmi.android.tv.player.LiveDanmaku;
import com.fongmi.android.tv.player.PlayerManager;
import com.fongmi.android.tv.player.media.PlaySpec;
import com.fongmi.android.tv.service.PlaybackService;
import com.fongmi.android.tv.setting.DanmakuSetting;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.setting.SubtitleSetting;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.ui.custom.BrowserWebView;
import com.fongmi.android.tv.ui.danmaku.DanmakuPlayerViewController;
import com.fongmi.android.tv.ui.dialog.CloudflareDialog;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.UrlUtil;
import com.fongmi.android.tv.utils.Util;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.UriUtil;
import com.google.common.util.concurrent.ListenableFuture;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public abstract class PlaybackActivity extends BaseActivity implements MediaController.Listener, Player.Listener, ServiceConnection {

    private final GiantScreenController giantScreen = new GiantScreenController(this::onGiantScreenScale);
    private final DanmakuPlayerViewController danmakuController = new DanmakuPlayerViewController();
    private final LiveDanmaku liveDanmaku = new LiveDanmaku(danmakuController::post, this::onDanmakuState);
    private final List<ServiceReadyObserver<?>> serviceReadyObservers = new ArrayList<>();
    private final MutableLiveData<PlayerManager> playbackPlayerState = new MutableLiveData<>(null);
    private final List<Runnable> foreverObserverRemovers = new ArrayList<>();
    private final SparseBooleanArray discMenuHeldKeys = new SparseBooleanArray();
    private boolean playbackEndHandled;
    private ListenableFuture<MediaController> mControllerFuture;
    private MediaController mController;
    private PlaybackService mService;
    private PlaybackResume pendingResume;
    private boolean playbackReplaced;
    @Nullable private BrowserWebView webView;
    @Nullable private CloudflareDialog webChallengeDialog;
    @Nullable private ViewGroup webChallengeParent;
    @Nullable private ViewGroup.LayoutParams webChallengeParams;
    private int webChallengeIndex;
    private boolean resumeWebPlaybackOnResume;
    private int webPlaybackState;
    private boolean initialized;
    private boolean audioOnly;
    private boolean scrubbing;
    private boolean redirect;
    private boolean bound;
    private boolean stop;
    private boolean lock;
    private int giantScreenResizeMode = -1;

    protected MediaController controller() {
        return mController;
    }

    public void openPush(String target) {
        if (isFinishing() || isDestroyed()) return;
        VideoActivity.start(this, SiteApi.PUSH, "push://" + target, target);
    }

    protected PlaybackService service() {
        return mService;
    }

    protected PlayerManager player() {
        return mService.player();
    }

    protected boolean hasDiscMenu() {
        return false;
    }

    protected boolean isIsoNavigationPlayback() {
        return false;
    }

    protected boolean isIsoPlaybackOngoing() {
        return false;
    }

    protected boolean isDiscMenuActive() {
        return false;
    }

    protected boolean isDiscMenuTransition() {
        return false;
    }

    protected boolean dispatchDiscMenuKey(KeyEvent event) {
        return false;
    }

    protected void openDiscMenu() {
    }

    protected boolean openDiscTitleMenu() {
        return false;
    }

    protected boolean openDiscPopupMenu() {
        return false;
    }

    protected boolean handleDiscMenuBack() {
        return false;
    }

    protected boolean dispatchDiscMenuTouch(MotionEvent event) {
        return false;
    }

    protected void onDiscMenuLongPress() {
    }

    public List<Danmaku> getDanmakuItems() {
        return danmakuController.getItems();
    }

    public PlayerManager getPlaybackPlayer() {
        return mService == null ? null : player();
    }

    public LiveData<PlayerManager> getPlaybackPlayerState() {
        return playbackPlayerState;
    }

    public PlayerView getPlaybackPlayerView() {
        return getPlayerView();
    }

    public SubtitleView getPlaybackSubtitleView() {
        return getPlayerView().getSubtitleView();
    }

    private void updatePlaybackPlayerState() {
        PlayerManager current = initialized && isPlaybackCurrent() && !player().isReleased() ? player() : null;
        if (playbackPlayerState.getValue() != current) playbackPlayerState.setValue(current);
        syncSeekPlayer();
    }

    protected boolean isRedirect() {
        return redirect;
    }

    protected void setRedirect(boolean redirect) {
        this.redirect = redirect;
        if (mService != null) mService.setNavigationCallback(redirect ? null : getNavigationCallback(), getPlaybackKey());
    }

    protected void updateNavigationKey() {
        updateNavigationKey(getPlaybackKey());
    }

    protected void updateNavigationKey(String key) {
        if (isBindingOwner()) mService.setNavigationCallback(getNavigationCallback(), key);
    }

    protected boolean isAudioOnly() {
        return audioOnly;
    }

    protected void setAudioOnly(boolean audioOnly) {
        this.audioOnly = audioOnly;
    }

    protected boolean isStop() {
        return stop;
    }

    protected void setStop(boolean stop) {
        this.stop = stop;
    }

    protected boolean isLock() {
        return lock;
    }

    protected void setLock(boolean lock) {
        this.lock = lock;
    }

    protected abstract PlaybackService.NavigationCallback getNavigationCallback();

    protected abstract PlayerSeekView getSeekView();

    protected abstract PlayerView getPlayerView();

    protected abstract String getPlaybackKey();

    protected boolean isOwner() {
        String key = getPlaybackKey();
        return key == null || (mService != null && key.equals(player().getKey()));
    }

    protected boolean isBindingOwner() {
        return mService != null && mService.ownsBinding(getNavigationCallback());
    }

    protected boolean isPlaybackCurrent() {
        return !playbackReplaced && isBindingOwner() && isOwner();
    }

    protected boolean isNativePlaybackCurrent() {
        return isPlaybackCurrent() && !isWebPlaybackActive();
    }

    private boolean isNativePlaybackOwner() {
        return isOwner() && isBindingOwner() && !isWebPlaybackActive();
    }

    protected boolean hasPlaybackSource() {
        return mService != null && isOwner() && !player().isEmpty();
    }

    protected <T> void observeForever(LiveData<T> liveData, Observer<T> observer) {
        liveData.observeForever(observer);
        foreverObserverRemovers.add(() -> liveData.removeObserver(observer));
    }

    protected <T> void observeWhenServiceReady(LiveData<T> liveData, Observer<T> observer) {
        ServiceReadyObserver<T> serviceObserver = new ServiceReadyObserver<>(observer);
        serviceReadyObservers.add(serviceObserver);
        observeForever(liveData, serviceObserver);
    }

    public void toggleDebugView() {
        getPlayerView().toggleDebugView();
        PlayerSetting.putDebug(getPlayerView().isDebugViewVisible());
    }

    public void onChoose() {
        if (!hasPlaybackSource()) return;
        PlayerManager player = player();
        PlaybackIntent.choose(this, player.getUrl(), player.getHeaders(), player.isVod(), player.getPosition(), player.getMediaTitle());
        setRedirect(true);
    }

    public void onShare(CharSequence title, String url, Map<String, String> headers) {
        PlaybackIntent.share(this, url, headers, title);
        setRedirect(true);
    }

    protected void setSeekNextFocusDown(int id) {
        View timeBar = getSeekView().findViewById(androidx.media3.ui.R.id.exo_progress);
        if (timeBar != null) timeBar.setNextFocusDownId(id);
    }

    protected void setActionFocusBoundary(View view) {
        if (view == null) return;
        if (view.isFocusable() && view.getId() != View.NO_ID) view.setNextFocusDownId(view.getId());
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) setActionFocusBoundary(group.getChildAt(i));
    }

    protected boolean isIdle() {
        return isPlaybackState(Player.STATE_IDLE);
    }

    protected boolean isEnded() {
        return isPlaybackState(Player.STATE_ENDED);
    }

    protected boolean isBuffering() {
        return isPlaybackState(Player.STATE_BUFFERING);
    }

    protected boolean isPaused() {
        return mController != null && !isBuffering() && !isIdle();
    }

    private boolean isPlaybackState(int state) {
        return mController != null && player().getPlayer().getPlaybackState() == state;
    }

    protected void onServiceConnected() {
    }

    protected void onPrepare() {
    }

    protected void onTracksChanged() {
    }

    protected void onDecodeChanged() {
    }

    protected void onMediaOptionsChanged() {
    }

    protected void onError(String msg) {
    }

    protected boolean onRefresh() {
        return false;
    }

    protected void onPlayingChanged(boolean isPlaying) {
    }

    protected void onStateChanged(int state) {
    }

    protected void onPlaybackEnded() {
    }

    protected void onPreloadError(Object tag) {
    }

    protected void onPreloadTransition(Object tag, long oldPositionMs, long oldDurationMs) {
    }

    protected void onWebPlaybackChanged(boolean active) {
    }

    protected void onWebProgressChanged(boolean visible) {
    }

    protected void onWebFullscreenChanged(boolean fullscreen) {
    }

    protected boolean supportsWebSeek() {
        return false;
    }

    protected void onSizeChanged(VideoSize size) {
    }

    /**
     * 巨幕模式预补偿：校正后整帧 16:9 会被横向拉伸 21/16，先给播放器加 padding 压窄视频，拉伸后比例才正确。
     */
    private void onGiantScreenScale(float ratio, boolean giant) {
        PlayerView view = getPlayerView();
        if (view == null) return;
        if (giant) {
            if (giantScreenResizeMode < 0) giantScreenResizeMode = view.getResizeMode();
            int width = view.getWidth() > 0 ? view.getWidth() : getResources().getDisplayMetrics().widthPixels;
            Rect padding = GiantScreenController.paddingFor(ratio, width);
            view.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
            view.setPadding(padding.left, padding.top, padding.right, padding.bottom);
            view.setClipToPadding(false);
        } else {
            view.setPadding(0, 0, 0, 0);
            if (giantScreenResizeMode >= 0) view.setResizeMode(giantScreenResizeMode);
            giantScreenResizeMode = -1;
        }
    }

    protected void onReclaim() {
    }

    protected long startPositionMs() {
        return C.TIME_UNSET;
    }

    protected void setSeekPreviewTime(TextView durationView, TextView positionView, long deltaMs) {
        long durationMs = Math.max(0, getActivePlaybackDuration());
        long previewMs = getSeekPreviewPosition(deltaMs, durationMs);
        durationView.setText(Util.timeMs(durationMs));
        positionView.setText(Util.timeMs(previewMs));
    }

    protected void setSeekPreviewTime(TextView positionView, long deltaMs) {
        long durationMs = Math.max(0, getActivePlaybackDuration());
        positionView.setText(Util.timeMs(getSeekPreviewPosition(deltaMs, durationMs)));
    }

    private long getSeekPreviewPosition(long deltaMs, long durationMs) {
        long positionMs = getActivePlaybackPosition();
        return positionMs < 0 ? 0 : Math.clamp(positionMs + deltaMs, 0, durationMs);
    }

    protected boolean seekTo(long deltaMs) {
        if (isWebPlaybackActive()) {
            long positionMs = getActivePlaybackPosition();
            long durationMs = getActivePlaybackDuration();
            if (positionMs < 0 || durationMs <= 0) return false;
            long targetMs = Math.max(0, positionMs + deltaMs);
            boolean seekToEnd = targetMs >= durationMs;
            webView.seekVideo(seekToEnd ? durationMs : targetMs);
            if (!seekToEnd) webView.resumeVideo();
            return seekToEnd;
        }
        PlayerManager player = player();
        long targetMs = Math.max(0, player.getPosition() + deltaMs);
        long durationMs = player.getDuration();
        boolean seekToEnd = durationMs > 0 && targetMs >= durationMs;
        mController.seekTo(seekToEnd ? durationMs : targetMs);
        if (!seekToEnd) mController.play();
        return seekToEnd;
    }

    protected void startPlayer(String key, Result result, boolean useParse, long timeout, MediaMetadata metadata) {
        startPlayer(key, result, useParse, timeout, startPositionMs(), metadata);
    }

    protected void startPlayer(String key, Result result, boolean useParse, long timeout, long startPositionMs, MediaMetadata metadata) {
        String error = getPlaybackError(result);
        if (error != null) onError(error);
        else startPlayerInternal(key, result, useParse, timeout, startPositionMs, metadata);
    }

    protected boolean startWebPlayback(ViewGroup parent, Result result) {
        return startWebPlayback(parent, result, null);
    }

    protected boolean startWebPlayback(ViewGroup parent, Result result, @Nullable Consumer<MotionEvent> touchObserver) {
        String value = result.getRealUrl();
        if (!UrlUtil.isWebView(value) || result.hasMsg()) {
            releaseWebView();
            return false;
        }
        String url = UrlUtil.unwrapWebView(value);
        String scheme = UriUtil.scheme(url);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            releaseWebView();
            onError(ResUtil.getString(R.string.error_play_url));
            return true;
        }
        prepareWebPlayback(parent, touchObserver);
        webView.loadPlayback(url, result.getHeader(), result.getClick());
        onWebPlaybackChanged(true);
        onStateChanged(Player.STATE_BUFFERING);
        webView.requestFocus();
        return true;
    }

    @SuppressLint("ClickableViewAccessibility")
    private void prepareWebPlayback(ViewGroup parent, @Nullable Consumer<MotionEvent> touchObserver) {
        stopNativePlaybackForWeb();
        if (webView == null) {
            webView = BrowserWebView.createPlayback(this, webViewListener);
            addWebView(parent);
        } else if (webView.getParent() != parent) {
            if (webView.getParent() instanceof ViewGroup oldParent) oldParent.removeView(webView);
            addWebView(parent);
        }
        webView.setOnTouchListener(touchObserver == null ? null : (view, event) -> {
            touchObserver.accept(event);
            return false;
        });
        resumeWebPlaybackOnResume = false;
        webPlaybackState = Player.STATE_BUFFERING;
        getSeekView().setPlayer(null);
        getSeekView().setVisibility(View.GONE);
    }

    private void stopNativePlaybackForWeb() {
        discMenuHeldKeys.clear();
        PlayerManager player = player();
        player.reset();
        player.stop();
        player.clear();
        hidePlayerViewForWebPlayback();
    }

    private void addWebView(ViewGroup parent) {
        int playerIndex = parent.indexOfChild(getPlayerView());
        parent.addView(webView, playerIndex < 0 ? 0 : playerIndex + 1, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    protected boolean isWebPlayback(Result result) {
        return UrlUtil.isWebView(result.getRealUrl());
    }

    protected boolean isWebPlaybackActive() {
        return webView != null && webView.isPlaybackActive();
    }

    protected boolean isWebPlaybackPlaying() {
        return webView != null && webView.isVideoPlaying();
    }

    protected boolean hasActivePlaybackSession() {
        return isWebPlaybackActive() || (isPlaybackCurrent() && player().hasPlaySpec());
    }

    protected long getActivePlaybackPosition() {
        if (!isWebPlaybackActive()) return isPlaybackCurrent() ? player().getPosition() : C.TIME_UNSET;
        long position = webView.getVideoPosition();
        return position < 0 ? C.TIME_UNSET : position;
    }

    protected long getActivePlaybackDuration() {
        if (!isWebPlaybackActive()) return isPlaybackCurrent() ? player().getDuration() : C.TIME_UNSET;
        long duration = webView.getVideoDuration();
        return duration <= 0 ? C.TIME_UNSET : duration;
    }

    protected boolean canTrackActivePlaybackProgress() {
        return getActivePlaybackPosition() >= 0 && getActivePlaybackDuration() > 0;
    }

    protected boolean replayWebPlayback(long position) {
        if (!isWebPlaybackActive()) return false;
        webView.seekVideo(Math.max(0, position));
        webView.resumeVideo();
        return true;
    }

    protected boolean pauseWebPlayback() {
        if (!isWebPlaybackActive()) return false;
        resumeWebPlaybackOnResume = false;
        webView.pauseVideo();
        return true;
    }

    protected boolean stopWebPlayback() {
        if (!isWebPlaybackActive()) return false;
        webView.stopPlayback();
        resumeWebPlaybackOnResume = false;
        webPlaybackState = Player.STATE_IDLE;
        syncSeekPlayer();
        getSeekView().setVisibility(View.VISIBLE);
        onWebPlaybackChanged(false);
        return true;
    }

    protected boolean resumeWebPlayback() {
        if (!isWebPlaybackActive()) return false;
        webView.resumeVideo();
        return true;
    }

    protected int getWebVideoWidth() {
        return webView == null ? 0 : webView.getVideoWidth();
    }

    protected int getWebVideoHeight() {
        return webView == null ? 0 : webView.getVideoHeight();
    }

    protected boolean hasWebMediaTarget() {
        return webView != null && webView.hasMediaTarget();
    }

    protected boolean handleWebViewNavigation() {
        return webView != null && webView.handleBackNavigation();
    }

    @Nullable
    private String getPlaybackError(Result result) {
        if (result.hasMsg()) return result.getMsg();
        if (result.getRealUrl().isEmpty()) return ResUtil.getString(R.string.error_play_url);
        return null;
    }

    private void startPlayerInternal(String key, Result result, boolean useParse, long timeout, long startPositionMs, MediaMetadata metadata) {
        discMenuHeldKeys.clear();
        updateNavigationKey(key);
        if (result.needParse() || useParse) player().parse(key, result, useParse, metadata, startPositionMs, endingDurationMs());
        else player().start(PlaySpec.from(result, key, metadata).setEnding(endingDurationMs()), timeout, startPositionMs);
    }

    protected long endingDurationMs() {
        return 0;
    }

    private void bindPlaybackService() {
        startService(new Intent(this, PlaybackService.class));
        bindService(new Intent(this, PlaybackService.class).setAction(PlaybackService.LOCAL_BIND_ACTION), this, BIND_AUTO_CREATE);
        bound = true;
    }

    private void buildControllerAsync() {
        ListenableFuture<MediaController> future = new MediaController.Builder(this, mService.getSessionToken()).setListener(this).buildAsync();
        mControllerFuture = future;
        future.addListener(() -> onControllerConnected(future), ContextCompat.getMainExecutor(this));
    }

    private void onControllerConnected(ListenableFuture<MediaController> future) {
        if (mControllerFuture != future) return;
        try {
            mController = future.get();
        } catch (Exception e) {
            Log.e("PlaybackActivity", "Failed to connect media controller", e);
            return;
        }
        syncSeekPlayer();
        mController.addListener(this);
        syncPlaybackState();
        updateKeyIncrement();
    }

    private void syncPlaybackState() {
        if (mController == null || !isNativePlaybackCurrent()) return;
        Player current = player().getPlayer();
        onPlaybackStateChanged(current.getPlaybackState());
        onIsPlayingChanged(current.isPlaying());
        onVideoSizeChanged(current.getVideoSize());
        onTracksChanged();
        onDecodeChanged();
        onMediaOptionsChanged();
    }

    private void addSeekListener() {
        TimeBar timeBar = getSeekView().getTimeBar();
        timeBar.addListener(new TimeBar.OnScrubListener() {
            @Override
            public void onScrubStart(@NonNull TimeBar timeBar, long position) {
                PlaybackActivity.this.setScrubbing(true);
            }

            @Override
            public void onScrubMove(@NonNull TimeBar timeBar, long position) {
                PlaybackActivity.this.setScrubbing(true);
            }

            @Override
            public void onScrubStop(@NonNull TimeBar timeBar, long position, boolean canceled) {
                PlaybackActivity.this.onScrubStop(position, canceled);
            }
        });
    }

    protected boolean isScrubbing() {
        return scrubbing;
    }

    protected void onScrubStop(long position, boolean canceled) {
        if (!canceled) {
            if (isWebPlaybackActive()) webView.seekVideo(position);
            else if (mController != null && mController.isCommandAvailable(Player.COMMAND_PLAY_PAUSE)) mController.setPlayWhenReady(true);
        }
        setScrubbing(false);
    }

    private void syncSeekPlayer() {
        getSeekView().setPlayer(!isWebPlaybackActive() && isPlaybackCurrent() ? mController : null);
    }

    private void setScrubbing(boolean scrubbing) {
        if (this.scrubbing == scrubbing) return;
        this.scrubbing = scrubbing;
        onScrubbingChanged(scrubbing);
    }

    protected void onScrubbingChanged(boolean scrubbing) {
    }

    private void updateKeyIncrement() {
        long durationMs = getActivePlaybackDuration();
        long incrementMs = getKeyTimeIncrementMs(durationMs);
        TimeBar timeBar = getSeekView().getTimeBar();
        timeBar.setKeyTimeIncrement(incrementMs);
    }

    private long getKeyTimeIncrementMs(long durationMs) {
        if (Util.isLeanback()) return Constant.INTERVAL_SEEK;
        if (durationMs > TimeUnit.HOURS.toMillis(3)) return TimeUnit.MINUTES.toMillis(5);
        else if (durationMs > TimeUnit.MINUTES.toMillis(30)) return TimeUnit.MINUTES.toMillis(1);
        else if (durationMs > TimeUnit.MINUTES.toMillis(15)) return TimeUnit.SECONDS.toMillis(30);
        else if (durationMs > TimeUnit.MINUTES.toMillis(10)) return TimeUnit.SECONDS.toMillis(15);
        else return TimeUnit.SECONDS.toMillis(10);
    }

    private PendingIntent buildSessionIntent() {
        Intent intent = new Intent(this, getClass()).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        return PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private boolean shouldReclaim() {
        return mService != null && (playbackReplaced || !isOwner());
    }

    private void resumePlayback() {
        PlaybackResume resume = pendingResume;
        pendingResume = null;
        if (shouldReclaim()) {
            reclaimPlayback();
        } else {
            attachPlayerView();
            if (resume == null || mService == null || isFinishing() || isInPictureInPictureMode() || !isOwner() || !isBindingOwner()) return;
            Player current = player().getPlayer();
            if (!resume.matches(current) || current.getPlayWhenReady() || !canResume(current)) return;
            if (current.getPlaybackState() == Player.STATE_ENDED && isIsoPlaybackOngoing()) current.setPlayWhenReady(true);
            else player().play();
        }
    }

    private void restoreWebPlayback() {
        pendingResume = null;
        if (!isBindingOwner()) return;
        if (playbackReplaced) {
            stopNativePlaybackForWeb();
            playbackReplaced = false;
        }
        if (resumeWebPlaybackOnResume) webView.resumeVideo();
        resumeWebPlaybackOnResume = false;
    }

    private void reclaimPlayback() {
        detachPlayerView();
        onReclaim();
    }

    private void claimBinding() {
        if (mService == null) return;
        mService.claimBinding(getNavigationCallback(), this::onPlaybackReplaced);
        mService.setSessionActivity(buildSessionIntent());
    }

    private void onPlaybackReplaced() {
        playbackReplaced = true;
        playbackPlayerState.setValue(null);
        pendingResume = null;
        if (isWebPlaybackActive()) pauseWebPlaybackForResume();
        detachPlayerView();
        getSeekView().setPlayer(null);
        if (isInPictureInPictureMode()) finish();
    }

    private boolean canActivate() {
        return mService != null && !isFinishing() && getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED);
    }

    private boolean canDispatch() {
        return !isFinishing() && !isRedirect() && isBindingOwner() && (getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED) || isInPictureInPictureMode() || PlayerSetting.isBackgroundOn());
    }

    private void activateService() {
        if (!canActivate()) return;
        claimBinding();
        if (!isRedirect()) updateNavigationKey();
        dispatchPendingObservers();
        initService();
        updatePlaybackPlayerState();
        if (isWebPlaybackActive() && getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.RESUMED)) restoreWebPlayback();
        syncPlaybackState();
    }

    private void initService() {
        if (initialized) return;
        onServiceConnected();
        initialized = true;
    }

    private void attachPlayerView() {
        getPlayerView().setVisibility(View.VISIBLE);
        if (mService != null) syncPlayerView(player().getPlayer());
    }

    private void detachPlayerView() {
        liveDanmaku.setDataSource(null);
        getPlayerView().setPlayer(null);
    }

    private void hidePlayerViewForWebPlayback() {
        PlayerView playerView = getPlayerView();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        View shutter = playerView.findViewById(androidx.media3.ui.R.id.exo_shutter);
        if (shutter != null) shutter.setVisibility(View.VISIBLE);
        detachPlayerView();
        playerView.setVisibility(View.INVISIBLE);
    }

    private void syncPlayerView(Player player) {
        getPlayerView().setPlayer(player);
        player().bindPlayerView(getPlayerView());
        danmakuController.bind(getPlayerView());
        danmakuController.setConfig(player().getDanmakuConfig());
        syncDanmakuSource();
        restoreDebugView();
    }

    private void restoreDebugView() {
        if (PlayerSetting.isDebug() && !getPlayerView().isDebugViewVisible()) getPlayerView().toggleDebugView();
    }

    private void configurePlayerView() {
        PlayerView playerView = getPlayerView();
        playerView.setRender(PlayerSetting.getRender());
        danmakuController.setOkHttpClient(OkHttp.player());
        danmakuController.setEnabled(DanmakuSetting.isShow());
        liveDanmaku.setEnabled(DanmakuSetting.isShow());
        danmakuController.setConfig(DanmakuSetting.getConfig());
        SubtitleSetting.applyStyle(playerView.getSubtitleView());
    }

    private void syncDanmakuSource() {
        if (mService == null || !isOwner()) return;
        setDanmakuSource(player().getSelectedDanmakuUri());
    }

    private void setDanmakuSource(@Nullable Uri uri) {
        boolean live = LiveDanmaku.isLive(uri);
        liveDanmaku.setDataSource(live && getPlayerView().getPlayer() != null ? uri : null);
        danmakuController.setDataSource(live ? null : uri);
        renderDanmakuTitle();
    }

    /**
     * 弹幕来源变化后的标题刷新钩子。
     *
     * <p>点播页用它把左上角标题换成「弹幕接口返回的片名」（见 VideoActivity），
     * 直播 / 其它播放页无需处理，默认空实现。
     */
    protected void renderDanmakuTitle() {
    }

    private void onDanmakuState(String state, String msg) {
        if (!state.isEmpty()) SpiderDebug.log("danmaku", "state=%s,msg=%s", state, msg);
    }

    private void releasePlaybackService() {
        playbackPlayerState.setValue(null);
        if (mService != null) releaseService(isOwner());
        releaseController();
        releaseBinding();
    }

    private void releaseService(boolean playbackOwner) {
        mService.removePlayerCallback(mPlayerCallback);
        if (!mService.releaseBinding(getNavigationCallback())) return;
        if (isChangingConfigurations()) mService.resetSessionActivity();
        else if (shouldKeepServiceAlive()) keepServiceAlive(playbackOwner);
        else mService.shutdown();
    }

    private boolean shouldKeepServiceAlive() {
        return mService.hasMediaClient() || mService.hasPlayerCallback();
    }

    private void keepServiceAlive(boolean playbackOwner) {
        if (playbackOwner) mService.suspend();
        mService.resetSessionActivity();
    }

    private boolean shouldPausePlayback() {
        return !isBindingOwner() || isFinishing() || isRedirect() || (!getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED) && !isInPictureInPictureMode() && PlayerSetting.isBackgroundOff());
    }

    private void pauseWebPlaybackForResume() {
        resumeWebPlaybackOnResume = !isFinishing() && (resumeWebPlaybackOnResume || !webView.isPlaybackPaused());
        webView.pauseVideo();
    }

    private void pausePlayback() {
        if (isChangingConfigurations()) return;
        if (isWebPlaybackActive()) {
            pauseWebPlaybackForResume();
            return;
        }
        if (mService == null || !isOwner() || !isBindingOwner() || (isInPictureInPictureMode() && !isFinishing())) {
            pendingResume = null;
            return;
        }
        Player current = player().getPlayer();
        if (isFinishing() || (pendingResume != null && !pendingResume.matches(current))) pendingResume = null;
        if (!isFinishing() && current != null && current.getPlayWhenReady() && canResume(current) && current.getCurrentMediaItem() != null) pendingResume = new PlaybackResume(current, current.getCurrentMediaItem());
        player().pause();
    }

    private boolean canResume(Player player) {
        return player.getPlaybackState() == Player.STATE_READY || player.getPlaybackState() == Player.STATE_BUFFERING || (player.getPlaybackState() == Player.STATE_ENDED && isIsoPlaybackOngoing());
    }

    private record PlaybackResume(Player player, MediaItem item) {
        boolean matches(Player current) {
            if (player != current) return false;
            MediaItem mediaItem = current.getCurrentMediaItem();
            return mediaItem != null && item.mediaId.equals(mediaItem.mediaId) && Objects.equals(item.localConfiguration, mediaItem.localConfiguration);
        }
    }

    private void releaseController() {
        ListenableFuture<MediaController> future = mControllerFuture;
        mControllerFuture = null;
        if (future != null) MediaController.releaseFuture(future);
        if (mController != null) mController.removeListener(this);
        if (mController != null) getSeekView().setPlayer(null);
        mController = null;
    }

    private void releaseBinding() {
        playbackPlayerState.setValue(null);
        if (!bound) return;
        bound = false;
        if (mService != null) mService.removePlayerCallback(mPlayerCallback);
        unbindService(this);
        mService = null;
    }

    private void clearObservers() {
        foreverObserverRemovers.forEach(Runnable::run);
        foreverObserverRemovers.clear();
        serviceReadyObservers.clear();
    }

    private void dispatchPendingObservers() {
        if (!canDispatch()) return;
        serviceReadyObservers.forEach(ServiceReadyObserver::dispatch);
    }

    private final PlaybackService.PlayerCallback mPlayerCallback = new PlaybackService.PlayerCallback() {

        @Override
        public void onPreloadError(Object tag) {
            if (isNativePlaybackCurrent()) PlaybackActivity.this.onPreloadError(tag);
        }

        @Override
        public void onPreloadTransition(Object tag, long oldPositionMs, long oldDurationMs) {
            if (!isNativePlaybackCurrent()) return;
            playbackEndHandled = false;
            PlaybackActivity.this.onPreloadTransition(tag, oldPositionMs, oldDurationMs);
        }

        @Override
        public void onPrepare() {
            if (isNativePlaybackOwner()) {
                playbackReplaced = false;
                playbackEndHandled = false;
                discMenuHeldKeys.clear();
                attachPlayerView();
                onVideoSizeChanged(player().getPlayer().getVideoSize());
                PlaybackActivity.this.onPrepare();
                if (shouldPausePlayback()) pausePlayback();
            }
            updatePlaybackPlayerState();
        }

        @Override
        public void onTracksChanged() {
            if (!isNativePlaybackOwner()) return;
            PlaybackActivity.this.onTracksChanged();
            restoreDebugView();
        }

        @Override
        public void onDecodeChanged() {
            if (isNativePlaybackOwner()) PlaybackActivity.this.onDecodeChanged();
        }

        @Override
        public void onMediaOptionsChanged() {
            if (isNativePlaybackOwner()) PlaybackActivity.this.onMediaOptionsChanged();
        }

        @Override
        public void onError(String msg) {
            if (isNativePlaybackOwner()) PlaybackActivity.this.onError(msg);
        }

        @Override
        public boolean onRefresh() {
            if (!isNativePlaybackOwner()) return false;
            boolean handled = PlaybackActivity.this.onRefresh();
            updatePlaybackPlayerState();
            return handled;
        }

        @Override
        public void onPlayerRebuild(Player player) {
            if (!isNativePlaybackOwner()) return;
            discMenuHeldKeys.clear();
            syncPlayerView(player);
            if (initialized && isBindingOwner() && playbackPlayerState.getValue() != null) playbackPlayerState.setValue(player());
        }

        @Override
        public void onDanmakuSourceChanged(@Nullable Uri uri) {
            if (isNativePlaybackOwner()) setDanmakuSource(uri);
        }

        @Override
        public void onDanmakuConfigChanged(DanmakuConfig config) {
            if (isNativePlaybackOwner()) danmakuController.setConfig(config);
        }

        @Override
        public void onDanmakuEnabledChanged(boolean enabled) {
            if (!isNativePlaybackOwner()) return;
            liveDanmaku.setEnabled(enabled);
            danmakuController.setEnabled(enabled);
        }

        @Override
        public void onDanmakuSent(String text) {
            if (isNativePlaybackOwner()) danmakuController.sendNow(text);
        }
    };

    @Override
    protected void initView(Bundle savedInstanceState) {
        super.initView(savedInstanceState);
        configurePlayerView();
        bindPlaybackService();
        addSeekListener();
    }

    @Override
    public void onEvents(@NonNull Player player, @NonNull Player.Events events) {
        if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION) && pendingResume != null && (mService == null || !pendingResume.matches(player().getPlayer()))) pendingResume = null;
        if (events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_POSITION_DISCONTINUITY, Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_AVAILABLE_COMMANDS_CHANGED)) updateKeyIncrement();
        if (isNativePlaybackCurrent() && events.containsAny(Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION)) {
            Player current = player().getPlayer();
            boolean ended = current.getPlaybackState() == Player.STATE_ENDED;
            if (!ended) {
                playbackEndHandled = false;
            } else if (!playbackEndHandled) {
                playbackEndHandled = true;
                onPlaybackEnded();
            }
        }
    }

    @Override
    public void onIsPlayingChanged(boolean isPlaying) {
        if (!isNativePlaybackCurrent()) return;
        updateKeepScreenOn(isPlaying);
        onPlayingChanged(isPlaying);
    }

    private void updateKeepScreenOn(boolean isPlaying) {
        int flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
        boolean screenOn = (getWindow().getAttributes().flags & flag) != 0;
        boolean keepScreenOn = isPlaying || isDiscMenuActive();
        if (keepScreenOn && !screenOn) getWindow().addFlags(flag);
        else if (!keepScreenOn && !isBuffering() && screenOn) getWindow().clearFlags(flag);
    }

    @Override
    public void onPlaybackStateChanged(int state) {
        if (!isNativePlaybackCurrent()) return;
        onStateChanged(state);
    }

    @Override
    public void onVideoSizeChanged(@NonNull VideoSize size) {
        if (isNativePlaybackCurrent()) onSizeChanged(size);
        if (!audioOnly) giantScreen.onVideoSize(size.width, size.height, size.pixelWidthHeightRatio);
    }

    @Override
    public void onServiceConnected(ComponentName name, IBinder binder) {
        mService = ((PlaybackService.LocalBinder) binder).getService();
        mService.addPlayerCallback(mPlayerCallback);
        buildControllerAsync();
        activateService();
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        liveDanmaku.setDataSource(null);
        releaseController();
        playbackPlayerState.setValue(null);
        pendingResume = null;
        initialized = false;
        mService = null;
    }

    @Override
    protected void onStart() {
        super.onStart();
        activateService();
    }

    @Override
    protected void onResume() {
        super.onResume();
        claimBinding();
        setRedirect(false);
        dispatchPendingObservers();
        updatePlaybackPlayerState();
        if (webView != null) webView.onResume();
        if (!isWebPlaybackActive()) {
            resumePlayback();
        } else {
            restoreWebPlayback();
        }
    }

    @Override
    protected void onPause() {
        if (webView != null && !isInPictureInPictureMode()) webView.onPause();
        giantScreen.onActivityPause();
        super.onPause();
        if (isRedirect()) pausePlayback();
    }

    @Override
    protected void onStop() {
        super.onStop();
        discMenuHeldKeys.clear();
        if ((isWebPlaybackActive() || isOwner()) && shouldPausePlayback()) pausePlayback();
        if (!isInPictureInPictureMode()) detachPlayerView();
    }

    @Override
    protected void onDestroy() {
        discMenuHeldKeys.clear();
        pendingResume = null;
        releaseWebView();
        clearObservers();
        detachPlayerView();
        liveDanmaku.close();
        danmakuController.close();
        giantScreen.release();
        super.onDestroy();
        releasePlaybackService();
    }

    private void releaseWebView() {
        releaseWebView(true);
    }

    private void releaseWebView(boolean destroy) {
        if (webView == null) return;
        BrowserWebView current = webView;
        current.pauseVideo();
        current.hideCustomView();
        hideWebChallenge(current);
        webView = null;
        resumeWebPlaybackOnResume = false;
        webPlaybackState = Player.STATE_IDLE;
        if (current.getParent() instanceof ViewGroup parent) parent.removeView(current);
        if (destroy) current.release();
        syncSeekPlayer();
        getSeekView().setVisibility(View.VISIBLE);
        onWebPlaybackChanged(false);
    }

    private final BrowserWebView.PlaybackListener webViewListener = new BrowserWebView.PlaybackListener() {
        @Override
        public void onPlayingChanged(@NonNull BrowserWebView view, boolean isPlaying) {
            if (webView != view) return;
            if (isPlaying && shouldPausePlayback()) {
                pauseWebPlaybackForResume();
                return;
            }
            if (!isBindingOwner()) return;
            if (isPlaying) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            PlaybackActivity.this.onPlayingChanged(isPlaying);
        }

        @Override
        public void onStateChanged(@NonNull BrowserWebView view, @NonNull BrowserWebView.PlaybackState state) {
            if (webView != view || !isBindingOwner()) return;
            updateWebSeek(state);
            int playerState = state.ended() ? Player.STATE_ENDED : state.buffering() ? Player.STATE_BUFFERING : Player.STATE_READY;
            if (webPlaybackState != playerState) {
                webPlaybackState = playerState;
                PlaybackActivity.this.onStateChanged(playerState);
            }
            View progress = findViewById(R.id.progress);
            boolean visible = state.started() && state.buffering();
            if (progress != null && (progress.getVisibility() == View.VISIBLE) != visible) onWebProgressChanged(visible);
        }

        @Override
        public void onFailure(@NonNull BrowserWebView view, boolean rendererGone) {
            if (webView != view) return;
            releaseWebView(!rendererGone);
            if (isBindingOwner()) onError(ResUtil.getString(R.string.error_play_url));
        }

        @Override
        public void onFullscreenChanged(@NonNull BrowserWebView view, boolean fullscreen) {
            if (webView == view && (!fullscreen || isBindingOwner())) onWebFullscreenChanged(fullscreen);
        }

        @Override
        public void onChallengeChanged(@NonNull BrowserWebView view, boolean visible) {
            if (webView != view) return;
            if (!visible) hideWebChallenge(view);
            else if (isBindingOwner()) showWebChallenge(view);
        }
    };

    private void showWebChallenge(@NonNull BrowserWebView view) {
        if (webChallengeDialog != null) return;
        view.hideCustomView();
        if (!(view.getParent() instanceof ViewGroup parent)) return;
        webChallengeParent = parent;
        webChallengeIndex = parent.indexOfChild(view);
        webChallengeParams = view.getLayoutParams();
        parent.removeView(view);
        webChallengeDialog = CloudflareDialog.create(this, view, ignored -> onWebChallengeDismissed(view)).show();
    }

    private void hideWebChallenge(@NonNull BrowserWebView view) {
        CloudflareDialog dialog = webChallengeDialog;
        webChallengeDialog = null;
        if (dialog != null) dialog.dismiss();
        restoreWebChallenge(view);
    }

    private void onWebChallengeDismissed(@NonNull BrowserWebView view) {
        webChallengeDialog = null;
        restoreWebChallenge(view);
    }

    private void restoreWebChallenge(@NonNull BrowserWebView view) {
        ViewGroup parent = webChallengeParent;
        ViewGroup.LayoutParams params = webChallengeParams;
        webChallengeParent = null;
        webChallengeParams = null;
        if (webView != view || parent == null || view.getParent() != null) return;
        if (params == null) params = new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        parent.addView(view, Math.min(Math.max(0, webChallengeIndex), parent.getChildCount()), params);
        view.requestFocus();
    }

    private void updateWebSeek(@NonNull BrowserWebView.PlaybackState state) {
        if (!supportsWebSeek()) return;
        PlayerSeekView seekView = getSeekView();
        seekView.setVisibility(state.isSeekable() ? View.VISIBLE : View.GONE);
        if (!state.isSeekable() || scrubbing) return;
        TimeBar timeBar = seekView.getTimeBar();
        timeBar.setKeyTimeIncrement(getKeyTimeIncrementMs(state.durationMs()));
        timeBar.setDuration(state.durationMs());
        timeBar.setPosition(state.positionMs());
        timeBar.setBufferedPosition(state.positionMs());
        TextView position = seekView.findViewById(androidx.media3.ui.R.id.exo_position);
        TextView duration = seekView.findViewById(androidx.media3.ui.R.id.exo_duration);
        if (position != null) position.setText(Util.timeMs(state.positionMs()));
        if (duration != null) duration.setText(Util.timeMs(state.durationMs()));
    }

    private final class ServiceReadyObserver<T> implements Observer<T> {

        private final Observer<T> observer;
        private T pendingValue;
        private boolean pending;

        private ServiceReadyObserver(Observer<T> observer) {
            this.observer = observer;
        }

        @Override
        public void onChanged(T value) {
            if (!canDispatch()) {
                pendingValue = value;
                pending = true;
            } else {
                deliver(value);
            }
        }

        private void deliver(T value) {
            pendingValue = null;
            pending = false;
            observer.onChanged(value);
        }

        private void dispatch() {
            if (pending && canDispatch()) deliver(pendingValue);
        }
    }
}
