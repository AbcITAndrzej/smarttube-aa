package com.liskovsoft.smartyoutubetv2.common.app.models.playback.controllers;

import android.annotation.SuppressLint;

import com.liskovsoft.sharedutils.helpers.Helpers;
import com.liskovsoft.sharedutils.helpers.MessageHelpers;
import com.liskovsoft.sharedutils.mylogger.Log;
import com.liskovsoft.smartyoutubetv2.common.R;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.BasePlayerController;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.listener.PlayerEventListener;
import com.liskovsoft.smartyoutubetv2.common.exoplayer.selector.FormatItem;
import com.liskovsoft.smartyoutubetv2.common.misc.BufferingDetector;
import com.liskovsoft.smartyoutubetv2.common.misc.MobileDiagnostics;
import com.liskovsoft.smartyoutubetv2.common.misc.BufferingDetector.OnLongBuffering;
import com.liskovsoft.smartyoutubetv2.common.prefs.PlayerData;
import com.liskovsoft.smartyoutubetv2.common.prefs.PlayerTweaksData;
import com.liskovsoft.smartyoutubetv2.common.utils.Utils;
import com.google.android.exoplayer2.source.sabr.parser.exceptions.PoTokenError;
import com.google.android.exoplayer2.source.sabr.parser.exceptions.SabrBackoffError;
import com.google.android.exoplayer2.source.sabr.parser.exceptions.SabrReloadPlayerError;
import com.google.android.exoplayer2.source.sabr.parser.exceptions.SabrStreamError;
import com.liskovsoft.youtubeapi.service.YouTubeServiceManager;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.List;

public class ErrorFixerController extends BasePlayerController implements OnLongBuffering {
    private static final String TAG = ErrorFixerController.class.getSimpleName();
    private static final long STREAM_END_THRESHOLD_MS = 180_000;
    private static final long VIDEO_END_THRESHOLD_MS = 3_000;
    private static final int MAX_SABR_ERROR_FIX_ATTEMPTS = 1;
    // V13: recover a silent startup stall before the mobile-only 8s watchdog blindly reloads SABR.
    // This controller is shared by TV/mobile, so the policy applies globally rather than by language.
    private static final long STARTUP_PROGRESSIVE_FALLBACK_MS = 7_000;
    private final BufferingDetector mBufferingDetector = new BufferingDetector(this);
    private final Runnable mStartupProgressiveFallback = this::runStartupProgressiveFallback;
    private VideoLoaderController mVideoLoaderController;
    private long mNextNetworkBackoffLogMs;
    private String mSabrErrorFixVideoId;
    private int mSabrErrorFixAttempts;

    @Override
    public void onInit() {
        mVideoLoaderController = getController(VideoLoaderController.class);
    }

    @Override
    public void onEngineError(int type, int rendererIndex, Throwable error) {
        Log.e(TAG, "Player error occurred: %s. Trying to fix…", type);
        MobileDiagnostics.sessionError("EngineError",
                "type=" + type + " renderer=" + rendererIndex, error);

        mBufferingDetector.reset();
        runEngineErrorAction(type, rendererIndex, error);
    }

    @Override
    public void onTickle() {
        handleTickleErrorsIfNeeded();
    }

    private void handleTickleErrorsIfNeeded() {
        if (getPlayer() == null || !getPlayer().getPlayWhenReady() || getPlayer().isPlaying() || mBufferingDetector.isBuffering()) {
            return;
        }

        handleUnthrownErrors();
    }

    @Override
    public void onLongBuffering() {
        if (getPlayer() == null || !getPlayer().getPlayWhenReady()) {
            return;
        }

        if (handleUnthrownErrors()) {
            return;
        }

        MobileDiagnostics.session("LongBuffer",
                "playable=" + mBufferingDetector.isPlayable()
                        + " offline=" + isOfflineVideo()
                        + " subtitles=" + isSubtitlesEnabled());

        if (isStreamEnded() || isVideoNearEnd()) {
            getMainController().onPlayEnd();
        } else if (isOfflineVideo() && isSubtitlesEnabled()) {
            // Long loading subtitles cause hangs
            disableSubtitles();
            mVideoLoaderController.reloadVideo();
        } else if (!mBufferingDetector.isPlayable()
                && mVideoLoaderController.tryPreserveMultiAudioRecovery("long-buffer")) {
            Log.d(TAG, "V16_MULTI_AUDIO long buffering -> preserve adaptive audio");
            MobileDiagnostics.session("V16_MULTI_AUDIO", "long-buffer -> adaptive-client-rotation");
        } else if (!mBufferingDetector.isPlayable()
                && mVideoLoaderController.recoverAdaptiveForCurrentVideo("long-buffer")) {
            Log.d(TAG, "V17_ADAPTIVE_RECOVERY long buffering -> next adaptive client");
        } else if (!mBufferingDetector.isPlayable()) {
            // Match upstream SmartTube: recover a stalled source with fresh adaptive metadata, never
            // by replacing its adaptive stream with a one-audio muxed file.
            MessageHelpers.showLongMessage(getContext(), "Fixing stalled client...");
            YouTubeServiceManager.instance().switchNextClientNow();
            mVideoLoaderController.reloadVideo();
        } else if (!getPlayerTweaksData().isNetworkErrorFixingDisabled()) {
            // Upstream: invalidate format cache and reload rather than permanently lowering quality.
            YouTubeServiceManager.instance().invalidateFormatCache();
            mVideoLoaderController.reloadVideo();
        }
    }

    @Override
    public void onBuffering() {
        mBufferingDetector.onStartBuffering();
        if (!mBufferingDetector.isPlayable()) {
            Utils.removeCallbacks(mStartupProgressiveFallback);
            Utils.postDelayed(mStartupProgressiveFallback, STARTUP_PROGRESSIVE_FALLBACK_MS);
        }
    }

    @Override
    public void onSeekEnd() {
        mBufferingDetector.reset();
        Utils.removeCallbacks(mStartupProgressiveFallback);
        // Detect a stall that starts immediately after a seek.
        mBufferingDetector.onStartBuffering();
    }

    @Override
    public void onPlay() {
        Utils.removeCallbacks(mStartupProgressiveFallback);
        mBufferingDetector.onStopBuffering();
        mSabrErrorFixAttempts = 0;
    }

    @Override
    public void onPause() {
        // A user/app pause can happen while the source is still BUFFERING.
        // Keep the startup recovery armed until the engine is no longer loading.
        if (getPlayer() == null || !getPlayer().isLoading()) {
            Utils.removeCallbacks(mStartupProgressiveFallback);
        }
        mBufferingDetector.onStopBuffering();
    }

    @Override
    public void onNewVideo(Video item) {
        Utils.removeCallbacks(mStartupProgressiveFallback);
        mBufferingDetector.start();
        // Arm recovery from the media lifecycle itself, not only from a buffering
        // callback. Some legacy ExoPlayer/SABR stalls never deliver that callback
        // reliably, which is exactly what the aa1.28 diagnostic log exposed.
        Utils.postDelayed(mStartupProgressiveFallback, STARTUP_PROGRESSIVE_FALLBACK_MS);
    }

    @Override
    public void onFinish() {
        Utils.removeCallbacks(mStartupProgressiveFallback);
        mBufferingDetector.reset();
    }

    @Override
    public void onEngineReleased() {
        Utils.removeCallbacks(mStartupProgressiveFallback);
        mBufferingDetector.reset();
    }

    private void runStartupProgressiveFallback() {
        if (getPlayer() == null || !getPlayer().isLoading()
                || mVideoLoaderController == null) {
            return;
        }

        if (mVideoLoaderController.tryPreserveMultiAudioRecovery("startup-stall")) {
            Log.d(TAG, "V16_MULTI_AUDIO startup stall -> preserve adaptive audio");
            MobileDiagnostics.session("V16_MULTI_AUDIO", "startup-stall -> adaptive-client-rotation");
            return;
        }

        if (mVideoLoaderController.recoverAdaptiveForCurrentVideo("startup-stall")) {
            Log.d(TAG, "V17_ADAPTIVE_RECOVERY startup stall -> next adaptive client");
        }
    }

    private void runEngineErrorAction(int type, int rendererIndex, Throwable error) {
        // Hide begin errors in embed mode (e.g. wrong date/time: unable to connect to...)
        if (isEmbedPlayer() && getPlayer() != null && getPlayer().getPositionMs() == 0) {
            getPlayer().finish();
            return;
        }

        if (isStreamEnded() || isVideoNearEnd()) {
            // Url no longer works (e.g. live stream ended) or error on the last segment
            getMainController().onPlayEnd();
            return;
        }

        // The real error usually is wrapped inside ExoPlayer error wrapper
        Throwable unwrapped = error != null && error.getCause() != null ? error.getCause() : error;

        if (applySabrErrorAction(unwrapped)) {
            return;
        }

        applyEngineErrorAction(type, rendererIndex, unwrapped);
    }

    private boolean applySabrErrorAction(Throwable error) {
        Video video = getVideo();

        if (!(error instanceof SabrStreamError) || video == null || checkAttempts(video)) {
            return false;
        }

        if (error instanceof SabrReloadPlayerError) {
            SabrReloadPlayerError reloadError = (SabrReloadPlayerError) error;
            Log.w(TAG, "SABR ReloadPlayerResponse requested (hasToken=%s); reloading player response",
                    reloadError.reloadPlaybackToken != null);
            MobileDiagnostics.session("SABR_RELOAD", "reloadPlayerResponse token="
                    + (reloadError.reloadPlaybackToken != null));
            YouTubeServiceManager.instance().reloadPlayerResponse(video.videoId, reloadError.reloadPlaybackToken);
        } else if (error instanceof SabrBackoffError) {
            Log.w(TAG, "SABR high backoff requested: %s; invalidating format cache", error.getMessage());
            MobileDiagnostics.session("SABR_BACKOFF", error.getMessage());
            YouTubeServiceManager.instance().invalidateFormatCache();
        } else if (error instanceof PoTokenError) {
            Log.w(TAG, "SABR PoTokenError: %s; switching client", error.getMessage());
            MobileDiagnostics.session("SABR_POT", error.getMessage());
            YouTubeServiceManager.instance().switchNextClient();
        } else {
            return false;
        }

        mVideoLoaderController.reloadVideo();
        return true;
    }

    private boolean checkAttempts(Video video) {
        if (!Helpers.equals(video.videoId, mSabrErrorFixVideoId)) {
            mSabrErrorFixVideoId = video.videoId;
            mSabrErrorFixAttempts = 0;
        }

        return ++mSabrErrorFixAttempts > MAX_SABR_ERROR_FIX_ATTEMPTS;
    }

    private void applyEngineErrorAction(int type, int rendererIndex, Throwable error) {
        boolean restartEngine = true;
        boolean showMessage = true;
        String errorContent = error != null ? error.getMessage() : null;
        boolean forbiddenStream = Helpers.startsWithAny(
                errorContent, "Response code: 403");
        String errorTitle = getErrorTitle(type, rendererIndex);
        String errorMessage = errorTitle + "\n" + errorContent;

        if (Helpers.startsWithAny(errorContent, "Unable to connect to")) {
            // No internet connection or WRONG DATE on the device
            // Recently this message starting to show for other reasons
            //YouTubeServiceManager.instance().applyNoPlaybackFix(); // ?
            //switchNextEngine(); // ?
            //restartEngine = false;
            if (!getPlayerTweaksData().isNetworkErrorFixingDisabled()) {
                switchNextEngine();
            }
        } else if (error instanceof OutOfMemoryError || (error != null && error.getCause() instanceof OutOfMemoryError)) {
            if (getPlayerTweaksData().getPlayerDataSource() == PlayerTweaksData.PLAYER_DATA_SOURCE_OKHTTP) {
                // OkHttp has memory leak problems
                enableFasterDataSource();
            } else if (getPlayerData().getVideoBufferType() == PlayerData.BUFFER_HIGH || getPlayerData().getVideoBufferType() == PlayerData.BUFFER_HIGHEST) {
                getPlayerData().setVideoBufferType(PlayerData.BUFFER_MEDIUM);
            } else {
                getPlayerTweaksData().setSectionPlaylistEnabled(false);
                restartEngine = false;
            }
        } else if (Helpers.containsAny(errorContent, "Exception in CronetUrlRequest") && !getPlayerTweaksData().isNetworkErrorFixingDisabled()) {
            if (getVideo() != null && !getVideo().isLive) { // Finished live stream may provoke errors in Cronet
                getPlayerTweaksData().setPlayerDataSource(PlayerTweaksData.PLAYER_DATA_SOURCE_DEFAULT);
            } else {
                restartEngine = false;
            }
        } else if (type == PlayerEventListener.ERROR_TYPE_SOURCE && rendererIndex == PlayerEventListener.RENDERER_INDEX_UNKNOWN) {
            // NOTE: Starts with any (url deciphered incorrectly)
            // "Response code: 403" (poToken error, forbidden)
            // "Response code: 404" (not sure whether below helps)
            // "Response code: 503" (not sure whether below helps)
            // "Response code: 400" (not sure whether below helps)
            // "Response code: 429" (subtitle error, too many requests)
            // "Response code: 500" (subtitle error, generic server error)

            // NOTE: Fixing too many requests or network issues
            // NOTE: All these errors have unknown renderer (-1)
            // "Unable to connect to", "Invalid NAL length", "Response code: 421",
            // "Response code: 404", "Response code: 429", "Invalid integer size",
            // "Unexpected ArrayIndexOutOfBoundsException", "Unexpected IndexOutOfBoundsException"

            //if (Helpers.startsWithAny(errorContent, "Response code: 403")) {
            //    YouTubeServiceManager.instance().applyNoPlaybackFix();
            //} else if (isSubtitlesEnabled()) {
            //    disableSubtitles(); // Response code: 429
            //} else if (getPlayerTweaksData().isHighBitrateFormatsEnabled()) {
            //    getPlayerTweaksData().setHighBitrateFormatsEnabled(false); // Response code: 429
            //} else {
            //    YouTubeServiceManager.instance().applyNoPlaybackFix(); // Response code: 403
            //}

            restartEngine = false;
            showMessage = false;

            boolean isGeneralError = Helpers.startsWithAny(errorContent, "Response code: 429", "Response code: 500");
            if (isGeneralError && isSubtitlesEnabled()) {
                disableSubtitles(); // Response code: 429
            } else if (isGeneralError && getPlayerTweaksData().isHighBitrateFormatsEnabled()) {
                getPlayerTweaksData().setHighBitrateFormatsEnabled(false); // Response code: 429
            } else if (!mBufferingDetector.isPlayable()) {
                // Use upstream-style fresh adaptive metadata. Direct/muxed fallback removes
                // dubbed languages and captions from the active player.
                if (mVideoLoaderController.recoverAdaptiveForCurrentVideo("source-error")) {
                    return;
                }
                YouTubeServiceManager.instance().applyNoPlaybackFix();
                showMessage = true;
            } else if (forbiddenStream) {
                YouTubeServiceManager.instance().applyNoPlaybackFix();
            } else {
                YouTubeServiceManager.instance().applyNoPlaybackFix(); // Response code: 403
            }
        } else if (type == PlayerEventListener.ERROR_TYPE_RENDERER && rendererIndex == PlayerEventListener.RENDERER_INDEX_SUBTITLE) {
            // "Response code: 429" (subtitle error)
            // "Response code: 500" (subtitle error)
            disableSubtitles();
            restartEngine = false;
        } else if (type == PlayerEventListener.ERROR_TYPE_RENDERER && rendererIndex == PlayerEventListener.RENDERER_INDEX_VIDEO) {
            getPlayerData().setFormat(FormatItem.VIDEO_FHD_AVC_30);
            if (getPlayerTweaksData().isSWDecoderForced()) {
                getPlayerTweaksData().setSWDecoderForced(false);
            } else {
                restartEngine = false;
            }
        } else if (type == PlayerEventListener.ERROR_TYPE_RENDERER && rendererIndex == PlayerEventListener.RENDERER_INDEX_AUDIO) {
            getPlayerData().setFormat(FormatItem.AUDIO_HQ_MP4A);
            restartEngine = false;
        } else if (type == PlayerEventListener.ERROR_TYPE_UNEXPECTED) {
            if (error instanceof PoTokenError) {
                YouTubeServiceManager.instance().switchNextClient();
                restartEngine = false;
                showMessage = false;
            } else if (Helpers.startsWithAny(errorContent, "Buffer too small", "Invalid to call at Released state; only valid in executing state")) {
                // IllegalStateException: Buffer too small (5242880 < 7208383)
                lowerVideoQuality();
                //restartEngine = false;
            }
        }

        if (showMessage) {
            MessageHelpers.showLongMessage(getContext(), errorMessage);
            if (getPlayer() != null) {
                getPlayer().setTitle(errorContent);
            }
        }

        if (restartEngine) {
            mVideoLoaderController.restartEngine();
        } else {
            // Need at least to reload the video because the player becomes idle after error
            if (forbiddenStream) {
                // Cache invalidation above rotates the player response/client. Shorts often
                // expose a stale signed URL first, so don't leave a visible one-second pause.
                mVideoLoaderController.reloadVideoAfterStreamRefresh();
            } else {
                mVideoLoaderController.reloadVideo();
            }
        }
    }

    @SuppressLint("StringFormatMatches")
    private String getErrorTitle(int type, int rendererIndex) {
        String errorTitle;
        int msgResId;

        switch (type) {
            // Some ciphered data could be outdated.
            // Might happen when the app wasn't used quite a long time.
            case PlayerEventListener.ERROR_TYPE_SOURCE:
                switch (rendererIndex) {
                    case PlayerEventListener.RENDERER_INDEX_VIDEO:
                        msgResId = R.string.msg_player_error_video_source;
                        break;
                    case PlayerEventListener.RENDERER_INDEX_AUDIO:
                        msgResId = R.string.msg_player_error_audio_source;
                        break;
                    case PlayerEventListener.RENDERER_INDEX_SUBTITLE:
                        msgResId = R.string.msg_player_error_subtitle_source;
                        break;
                    default:
                        msgResId = R.string.unknown_source_error;
                }
                errorTitle = getContext().getString(msgResId);
                break;
            case PlayerEventListener.ERROR_TYPE_RENDERER:
                switch (rendererIndex) {
                    case PlayerEventListener.RENDERER_INDEX_VIDEO:
                        msgResId = R.string.msg_player_error_video_renderer;
                        break;
                    case PlayerEventListener.RENDERER_INDEX_AUDIO:
                        msgResId = R.string.msg_player_error_audio_renderer;
                        break;
                    case PlayerEventListener.RENDERER_INDEX_SUBTITLE:
                        msgResId = R.string.msg_player_error_subtitle_renderer;
                        break;
                    default:
                        msgResId = R.string.unknown_renderer_error;
                }
                errorTitle = getContext().getString(msgResId);
                break;
            case PlayerEventListener.ERROR_TYPE_UNEXPECTED:
                errorTitle = getContext().getString(R.string.player_unexpected_error);
                break;
            default:
                errorTitle = getContext().getString(R.string.msg_player_error, type);
                break;
        }

        return errorTitle;
    }

    public void runFormatErrorAction(Throwable error) {
        if (getPlayer() == null) {
            return;
        }

        if (isEmbedPlayer()) {
            getPlayer().finish();
            return;
        }

        if (isTransientNetworkError(error)) {
            // The screen-off log retried this path about once a second and toasted the stack
            // each time. The player keeps its position; wait for the network instead of spinning.
            long now = android.os.SystemClock.elapsedRealtime();
            if (now >= mNextNetworkBackoffLogMs) {
                MobileDiagnostics.session("FormatError",
                        "network down; next format reload in 5s, no toast");
                mNextNetworkBackoffLogMs = now + 30_000L;
            }
            if (mVideoLoaderController != null) {
                mVideoLoaderController.reloadVideoWhenNetworkReturns();
            }
            return;
        }

        MobileDiagnostics.sessionError("FormatError", "loadFormatInfo failed", error);
        String message = error.getMessage();
        String className = error.getClass().getSimpleName();
        String fullMsg = String.format("loadFormatInfo error: %s: %s", className, Utils.getStackTraceAsString(error));
        Log.e(TAG, fullMsg);

        if (!Helpers.containsAny(message, "fromNullable result is null")) {
            MessageHelpers.showLongMessage(getContext(), fullMsg);
        }

        if (Helpers.containsAny(message, "Unexpected token", "Syntax error", "invalid argument") || // temporal fix
                Helpers.equalsAny(className, "PoTokenException", "BadWebViewException")) {
            YouTubeServiceManager.instance().applyNoPlaybackFix();
            mVideoLoaderController.reloadVideo();
        } else if (Helpers.containsAny(message, "is not defined")) {
            YouTubeServiceManager.instance().invalidateCache();
            mVideoLoaderController.reloadVideo();
        } else {
            Log.e(TAG, "Probably no internet connection");
            mVideoLoaderController.reloadVideo();
        }
    }

    private static boolean isTransientNetworkError(Throwable error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < 12; depth++) {
            if (current instanceof UnknownHostException
                    || current instanceof SocketTimeoutException
                    || current instanceof ConnectException
                    || current instanceof NoRouteToHostException) {
                return true;
            }
            String name = current.getClass().getSimpleName();
            if ("UnknownHostException".equals(name)
                    || "SocketTimeoutException".equals(name)
                    || "ConnectException".equals(name)
                    || "NoRouteToHostException".equals(name)) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && (message.contains("Unable to resolve host")
                    || message.contains("No address associated with hostname")
                    || message.contains("Network is unreachable"))) {
                return true;
            }
            Throwable cause = current.getCause();
            if (cause == current) break;
            current = cause;
        }
        return false;
    }

    /**
     * Bad idea. Faster source is different among devices
     */
    private void enableFasterDataSource() {
        if (isFasterDataSourceEnabled()) {
            return;
        }

        getPlayerTweaksData().setPlayerDataSource(getFasterDataSource());
    }

    private static int getFasterDataSource() {
        return Utils.skipCronet() ? PlayerTweaksData.PLAYER_DATA_SOURCE_DEFAULT : PlayerTweaksData.PLAYER_DATA_SOURCE_CRONET;
    }

    /**
     * Bad idea. Faster source is different among devices
     */
    private boolean isFasterDataSourceEnabled() {
        int fasterDataSource = getFasterDataSource();
        return getPlayerTweaksData().getPlayerDataSource() == fasterDataSource;
    }

    private void switchNextEngine() {
        getPlayerTweaksData().setPlayerDataSource(getNextEngine());
    }

    private int getNextEngine() {
        int currentEngine = getPlayerTweaksData().getPlayerDataSource();
        Integer[] engineList = Utils.skipCronet() ?
                new Integer[] { PlayerTweaksData.PLAYER_DATA_SOURCE_DEFAULT, PlayerTweaksData.PLAYER_DATA_SOURCE_OKHTTP } :
                new Integer[] { PlayerTweaksData.PLAYER_DATA_SOURCE_CRONET, PlayerTweaksData.PLAYER_DATA_SOURCE_DEFAULT, PlayerTweaksData.PLAYER_DATA_SOURCE_OKHTTP };
        return Helpers.getNextValue(engineList, currentEngine);
    }

    private boolean isSubtitlesEnabled() {
        return getPlayer() != null && !FormatItem.SUBTITLE_NONE.equals(getPlayer().getSubtitleFormat());
    }

    private void disableSubtitles() {
        getPlayerData().setSubtitlesPerChannelEnabled(false); // Important!
        getPlayerData().setFormat(FormatItem.SUBTITLE_NONE);
    }

    private boolean isStreamEnded() {
        if (getPlayer() == null || getVideo() == null) {
            return false;
        }

        return getVideo().isLiveEnd && getPlayer().getDurationMs() > 0
                && getPlayer().getDurationMs() - getPlayer().getPositionMs() < STREAM_END_THRESHOLD_MS;
    }

    private boolean isVideoNearEnd() {
        if (getPlayer() == null || !isOfflineVideo()) {
            return false;
        }

        long durationMs = getPlayer().getDurationMs();
        return durationMs > 0 && durationMs - getPlayer().getPositionMs() < VIDEO_END_THRESHOLD_MS;
    }

    private boolean handleUnthrownErrors() {
        if (getPlayer() == null) {
            return false;
        }

        Throwable error = getPlayer().getUnthrownError();

        if (error != null) {
            if (error instanceof PoTokenError && getPlayer().getPositionMs() < 58_000) {
                return true;
            }
            runEngineErrorAction(PlayerEventListener.ERROR_TYPE_UNEXPECTED, PlayerEventListener.RENDERER_INDEX_UNKNOWN, error);
            return true;
        }

        return false;
    }

    private boolean isOfflineVideo() {
        if (getPlayer() == null || getVideo() == null) {
            return false;
        }

        return !getVideo().isLive && !getVideo().isLiveEnd;
    }

    private void lowerVideoQuality() {
        if (getPlayer() == null) {
            return;
        }

        List<FormatItem> videoFormats = getPlayer().getVideoFormats();

        if (videoFormats == null) {
            return;
        }

        int idx = videoFormats.indexOf(getPlayer().getVideoFormat());
        int nextIdx = idx + 1;

        if (videoFormats.size() > nextIdx) {
            FormatItem formatItem = videoFormats.get(nextIdx);
            getPlayer().setFormat(formatItem);
            // This helps to persist the format between engine restart
            getPlayerData().setTempVideoFormat(formatItem);
        }
    }
}
