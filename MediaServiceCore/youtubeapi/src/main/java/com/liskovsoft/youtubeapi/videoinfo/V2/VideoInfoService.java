package com.liskovsoft.youtubeapi.videoinfo.V2;

import androidx.annotation.Nullable;

import com.liskovsoft.sharedutils.helpers.Helpers;
import com.liskovsoft.sharedutils.mylogger.Log;
import com.liskovsoft.sharedutils.prefs.GlobalPreferences;
import com.liskovsoft.youtubeapi.app.AppService;
import com.liskovsoft.youtubeapi.app.PoTokenGate;
import com.liskovsoft.youtubeapi.app.ReloadPlaybackGate;
import com.liskovsoft.youtubeapi.common.helpers.AppClient;
import com.liskovsoft.googlecommon.common.helpers.RetrofitHelper;
import com.liskovsoft.youtubeapi.service.internal.MediaServiceData;
import com.liskovsoft.youtubeapi.innertube.initialresponse.InitialResponseService;
import com.liskovsoft.youtubeapi.innertube.ytcfg.YtCfgService;
import com.liskovsoft.youtubeapi.videoinfo.VideoInfoServiceBase;
import com.liskovsoft.youtubeapi.videoinfo.models.CaptionTrack;
import com.liskovsoft.youtubeapi.videoinfo.models.TranslationLanguage;
import com.liskovsoft.youtubeapi.videoinfo.models.VideoInfo;
import com.liskovsoft.youtubeapi.videoinfo.models.VideoInfoHls;
import com.liskovsoft.youtubeapi.videoinfo.models.VideoInfoReel;

import java.util.List;

import retrofit2.Call;

public class VideoInfoService extends VideoInfoServiceBase {
    private static final String TAG = VideoInfoService.class.getSimpleName();
    private static VideoInfoService sInstance;
    private final VideoInfoApi mVideoInfoApi;
    // Try the TV clients from SmartTube before the legacy and single-audio fallbacks.
    private final static AppClient[] VIDEO_INFO_TYPE_LIST = {
            AppClient.TV_PLAYBACK,
            AppClient.TV_SAMSUNG,
            AppClient.TV_DOWNGRADED,
            AppClient.WEB_EMBED,
            AppClient.WEB,
            AppClient.WEB_SAFARI,
            AppClient.IOS,
            AppClient.GEO,
            AppClient.MWEB,
            AppClient.ANDROID_VR,
            AppClient.TV,
            AppClient.ANDROID_REEL,
            AppClient.TV_LEGACY,
            AppClient.TV_EMBED,
            AppClient.TV_SIMPLY,
            //AppClient.ANDROID_SDK_LESS,
    };
    @Nullable
    private AppClient mActualInfoType = null;
    @Nullable
    private AppClient mNextInfoType = null;
    private boolean mAuthBlock;
    private List<TranslationLanguage> mCachedTranslationLanguages;
    private boolean mIsUnplayable;
    /** Age-gate playback must not move the client used by ordinary videos. */
    private boolean mAgeGateSticky;

    private VideoInfoService() {
        mVideoInfoApi = RetrofitHelper.create(VideoInfoApi.class);
    }

    public static VideoInfoService instance() {
        if (sInstance == null) {
            sInstance = new VideoInfoService();
        }

        return sInstance;
    }

    public VideoInfo getVideoInfo(String videoId, String clickTrackingParams) {
        if (videoId == null) {
            return null;
        }

        //initInfoTypeIfNeeded();

        AppService.instance().resetClientPlaybackNonce(); // unique value per each video info

        mAuthBlock = true;

        VideoInfo result;
        try {
            result = firstPlayable(videoId, clickTrackingParams);
        } finally {
            ReloadPlaybackGate.reset(videoId);
        }

        if (result == null) {
            Log.e(TAG, "Can't get video info. videoId: %s", videoId);
            return null;
        }

        applyFixesIfNeeded(result, videoId, clickTrackingParams);

        transformFormats(result);

        persistRecentTypeIfNeeded(result);

        mIsUnplayable = result.isUnplayable();

        return result;
    }

    public VideoInfo getAuthVideoInfo(String videoId, String clickTrackingParams) {
        if (videoId == null) {
            return null;
        }

        mAuthBlock = true;

        // Only the tv client supports auth features
        return getVideoInfo(AppClient.TV, videoId, clickTrackingParams);
    }

    private VideoInfo firstPlayable(String videoId, String clickTrackingParams) {
        VideoInfo result = firstInfoWith(videoId, clickTrackingParams,
                info -> isUsablePlaybackResult(info, videoId));

        // Do not feed a nominally "OK" but media-empty response to the player.
        // Keep an unplayable response only so the UI can still show YouTube's reason.
        return result != null ? result : firstInfoWith(videoId, clickTrackingParams,
                info -> info != null && info.isUnplayable());
    }

    private boolean isUsablePlaybackResult(VideoInfo info, String videoId) {
        if (info == null || info.isUnplayable()) {
            return false;
        }

        AppClient client = info.getClient();
        if (client == null) {
            return false;
        }

        boolean directMedia = hasDirectPlaybackMedia(info);
        boolean completeSabr = info.getAdaptiveFormats() != null
                && !info.getAdaptiveFormats().isEmpty()
                && hasText(info.getServerAbrStreamingUrl())
                && hasText(info.getVideoPlaybackUstreamerConfig());

        // The legacy SABR implementation in this app is validated only for the
        // WEB-family PoToken path. URL-less SABR returned by another client can
        // look playable to the model and still produce "Empty format info".
        if (client.isTvPotRequired()) {
            return (directMedia || completeSabr) && hasText(PoTokenGate.getLivingRoomPoTokenId(client));
        }

        if (!client.isWebPotRequired()) {
            Log.d(TAG, "V13_GLOBAL_FALLBACK candidate client=%s direct=%s sabr=%s usable=%s",
                    client.getClientName(), directMedia, completeSabr, directMedia);
            return directMedia;
        }

        String poToken = null;
        if (directMedia || completeSabr) {
            try {
                poToken = PoTokenGate.getPoToken(client, videoId);
            } catch (RuntimeException error) {
                Log.w(TAG, "V11_SABR_POT token rejected client=%s error=%s",
                        client.getClientName(), error.getClass().getSimpleName());
            }
        }

        boolean usable = (directMedia || completeSabr) && hasText(poToken);
        Log.d(TAG, "V13_GLOBAL_FALLBACK candidate client=%s direct=%s completeSabr=%s pot=%s potLen=%s usable=%s",
                client.getClientName(), directMedia, completeSabr, hasText(poToken),
                poToken != null ? poToken.length() : 0, usable);

        if (usable) {
            // Reused by transformFormats; PoTokenGate also keeps the matching
            // videoId-bound token cached for this request/session.
            info.setPoToken(poToken);
        }

        return usable;
    }

    private static boolean hasDirectPlaybackMedia(VideoInfo info) {
        if (info == null) {
            return false;
        }

        if (hasText(info.getDashManifestUrl()) || hasText(info.getHlsManifestUrl())) {
            return true;
        }

        if (info.getRegularFormats() != null) {
            for (com.liskovsoft.youtubeapi.videoinfo.models.formats.RegularVideoFormat format : info.getRegularFormats()) {
                if (format != null && !format.isBroken() && hasText(format.getMimeType())) {
                    return true;
                }
            }
        }

        if (info.getAdaptiveFormats() != null) {
            for (com.liskovsoft.youtubeapi.videoinfo.models.formats.AdaptiveVideoFormat format : info.getAdaptiveFormats()) {
                if (format != null && !format.isBroken() && hasText(format.getMimeType())) {
                    return true;
                }
            }
        }

        return false;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isEmpty();
    }

    private interface InfoTester {
        boolean test(VideoInfo info);
    }

    private VideoInfo firstInfoWith(String videoId, String clickTrackingParams, InfoTester infoTester) {
        //final AppClient beginType = getDefaultClient();
        final AppClient beginType = mNextInfoType != null ? mNextInfoType : VIDEO_INFO_TYPE_LIST[0];
        AppClient nextType = beginType;
        boolean sawAgeGate = false;
        boolean triedAgeGateFallback = false;

        do {
            VideoInfo result = null;
            try {
                result = getVideoInfoWithRentFix(nextType, videoId, clickTrackingParams);
            } catch (RuntimeException error) {
                Log.w(TAG, "V11_SABR_POT client fallback client=%s error=%s",
                        nextType.getClientName(), error.getClass().getSimpleName());
            }

            if (result != null && result.isAgeRestricted()) {
                sawAgeGate = true;
            }

            // Current YouTube TV player identities can return stream URLs that
            // the CDN rejects. Retry only age-gated videos with the known
            // WEB_EMBED and legacy Cobalt TV identities from SmartTube 32.45.
            if (sawAgeGate && !triedAgeGateFallback) {
                triedAgeGateFallback = true;
                for (AppClient fallbackClient : new AppClient[]{AppClient.WEB_EMBED, AppClient.TV_DOWNGRADED}) {
                    try {
                        VideoInfo fallback = getVideoInfoWithRentFix(fallbackClient, videoId, clickTrackingParams);
                        if (fallback != null && infoTester.test(fallback)) {
                            mAgeGateSticky = true;
                            return fallback;
                        }
                    } catch (RuntimeException error) {
                        Log.w(TAG, "V18_AGE_GATE fallback client=%s error=%s",
                                fallbackClient.getClientName(), error.getClass().getSimpleName());
                    }
                }
            }

            if (result != null && infoTester.test(result)) {
                if (sawAgeGate) {
                    mAgeGateSticky = true;
                }
                return result;
            }

            nextType = Helpers.getNextValue(VIDEO_INFO_TYPE_LIST, nextType);
        } while (nextType != beginType);

        return null;
    }

    //private void initInfoTypeIfNeeded() {
    //    if (mActualInfoType != null) {
    //        return;
    //    }
    //
    //    restoreVideoInfoType();
    //}

    public void switchNextFormat() {
        switchNextFormat(false);
    }

    /**
     * {@code force} follows upstream's immediate recovery path: skip a PoToken
     * refresh for the failing client and start the next client right away.
     */
    public void switchNextFormat(boolean force) {
        // An age-restricted failure must not drag the next ordinary video onto another client.
        if (mAgeGateSticky) {
            mAgeGateSticky = false;
            mNextInfoType = null;
            Log.d(TAG, "V18_AGE_GATE keep ordinary client");
            return;
        }

        if (force) {
            nextVideoInfoType();
            return;
        }

        //initInfoTypeIfNeeded();

        // Try to reset pot cache for the last video
        if (!mIsUnplayable && mActualInfoType != null && PoTokenGate.resetCache(mActualInfoType)) {
            return;
        }
        // The Premium is likely broken
        //if (getData().isFormatEnabled(MediaServiceData.FORMATS_EXTENDED_HLS)) {
        //    // Skip additional formats fetching that could produce an error
        //    getData().setFormatEnabled(MediaServiceData.FORMATS_EXTENDED_HLS, false);
        //    return;
        //}
        // And last, try to switch the client
        nextVideoInfoType();
        //persistVideoInfoType();
    }

    public void switchNextSubtitle() {
        CaptionTrack.sFormat = Helpers.getNextValue(CaptionTrack.CaptionFormat.values(), CaptionTrack.sFormat);
    }

    public void resetInfoType() {
        resetInfoTypeToDefault();
        PoTokenGate.resetCache();
    }

    private void nextVideoInfoType() {
        mNextInfoType = Helpers.getNextValue(VIDEO_INFO_TYPE_LIST, mActualInfoType);
    }

    private VideoInfo getVideoInfoWithRentFix(AppClient client, String videoId, String clickTrackingParams) {
        VideoInfo result = getVideoInfo(client, videoId, clickTrackingParams);

        if (result != null && result.isRent()) {
            Log.e(TAG, "Found rent content. Show trailer instead...");
            result = getVideoInfo(client, result.getTrailerVideoId(), clickTrackingParams);
        }

        return result;
    }

    private VideoInfo getVideoInfo(AppClient client, String videoId, String clickTrackingParams) {
        VideoInfo result;

        if (client == AppClient.INITIAL) {
            result = InitialResponseService.getVideoInfo(videoId, mAuthBlock);
        } else {
            if (client.isTvPotRequired() && PoTokenGate.getPoToken(client, videoId) == null) {
                Log.d(TAG, "TV playback session unavailable for %s", client);
                return null;
            }
            String videoInfoQuery = VideoInfoApiHelper.getVideoInfoQuery(client, videoId, clickTrackingParams);
            result = getVideoInfo(client, videoInfoQuery);
        }

        if (result != null) {
            result.setClient(client);
        }

        return result;
    }

    private VideoInfo getVideoInfo(AppClient client, String videoInfoQuery) {
        boolean auth = client.isAuthSupported() && mAuthBlock;
        // A WEB PoToken is bound to the visitorData returned by BotGuard. Send
        // the same value in X-Goog-Visitor-Id as in the JSON request context.
        String visitorData = PoTokenGate.getVisitorData(client);
        boolean usesPoTokenVisitor = visitorData != null && !visitorData.isEmpty();

        if (!usesPoTokenVisitor) {
            visitorData = Helpers.firstNonNull(
                    client.isEmbedded() ? YtCfgService.getCachedEmbedVisitorData() : null,
                    mAppService.getVisitorData());
        }

        Log.d(TAG, "V11_SABR_POT request identity client=%s visitorSource=%s",
                client, usesPoTokenVisitor ? "poToken" : "app");

        if (client.isReelClient()) {
            Call<VideoInfoReel> wrapper = mVideoInfoApi.getVideoInfoReel(videoInfoQuery, visitorData,
                    client.getUserAgent(), client.getInnerTubeName(), client.getClientVersion());
            return getVideoInfoReel(wrapper, auth);
        }

        Call<VideoInfo> wrapper = mVideoInfoApi.getVideoInfo(videoInfoQuery, visitorData,
                client.getUserAgent(), client.getInnerTubeName(), client.getClientVersion());
        return getVideoInfo(wrapper, auth);
    }

    private @Nullable VideoInfo getVideoInfo(Call<VideoInfo> wrapper, boolean auth) {
        VideoInfo videoInfo = RetrofitHelper.get(wrapper, auth);

        if (videoInfo == null) {
            return null;
        }

        videoInfo.setAuth(auth);

        return videoInfo;
    }

    private @Nullable VideoInfo getVideoInfoReel(Call<VideoInfoReel> wrapper, boolean auth) {
        VideoInfoReel videoInfo = RetrofitHelper.get(wrapper, auth);

        if (videoInfo == null || videoInfo.getVideoInfo() == null) {
            return null;
        }

        videoInfo.getVideoInfo().setAuth(auth);

        return videoInfo.getVideoInfo();
    }

    private VideoInfoHls getVideoInfoIOSHls(String videoId, String clickTrackingParams) {
        String videoInfoQuery = VideoInfoApiHelper.getVideoInfoQuery(AppClient.IOS, videoId, clickTrackingParams);
        return getVideoInfoHls(AppClient.IOS, videoInfoQuery);
    }

    private VideoInfoHls getVideoInfoHls(AppClient client, String videoInfoQuery) {
        Call<VideoInfoHls> wrapper = mVideoInfoApi.getVideoInfoHls(videoInfoQuery, mAppService.getVisitorData(),
                client.getUserAgent(), client.getInnerTubeName(), client.getClientVersion());

        return RetrofitHelper.get(wrapper, client.isAuthSupported() && mAuthBlock);
    }

    private void applyFixesIfNeeded(VideoInfo result, String videoId, String clickTrackingParams) {
        if (result == null || result.isUnplayable()) {
            return;
        }

        if (shouldObtainExtendedFormats(result)) {
            Log.d(TAG, "Enable high bitrate formats...");
            mAuthBlock = false;
            VideoInfoHls videoInfoHls = getVideoInfoIOSHls(videoId, clickTrackingParams);
            if (videoInfoHls != null) {
                result.setHlsManifestUrl(videoInfoHls.getHlsManifestUrl());
                if (result.isStoryboardBroken()) {
                    result.setStoryboardSpec(videoInfoHls.getStoryboardSpec());
                }
            }
        }

        // Translation languages for auto-generated subtitles:
        // Cache them once and do not block startup on redundant duplicate WEB calls.
        if (result.hasSubtitles()) {
            if (result.getTranslationLanguages() != null && result.getTranslationLanguages().size() >= 100) {
                mCachedTranslationLanguages = result.getTranslationLanguages();
            } else if (mCachedTranslationLanguages != null) {
                result.setTranslationLanguages(mCachedTranslationLanguages);
            } else if (result.getClient() != AppClient.WEB && result.getClient() != AppClient.WEB_DUMMY) {
                mAuthBlock = false;
                try {
                    VideoInfo webInfo = getVideoInfo(AppClient.WEB_DUMMY, videoId, clickTrackingParams);
                    if (webInfo != null && webInfo.getTranslationLanguages() != null) {
                        mCachedTranslationLanguages = webInfo.getTranslationLanguages();
                        result.setTranslationLanguages(mCachedTranslationLanguages);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Subtitles cache fetch failed: %s", e.getMessage());
                }
            }
        }
    }

    //private void restoreVideoInfoType() {
    //    int videoInfoType = getData().getVideoInfoType();
    //    if (videoInfoType != -1) {
    //        mActualInfoType = videoInfoType < AppClient.values().length ? AppClient.values()[videoInfoType] : null;
    //        if (!Arrays.asList(VIDEO_INFO_TYPE_LIST).contains(mActualInfoType)) {
    //            resetInfoTypeToDefault();
    //        }
    //    } else {
    //        resetInfoTypeToDefault();
    //    }
    //}

    private void resetInfoTypeToDefault() {
        mNextInfoType = null;
        mActualInfoType = VIDEO_INFO_TYPE_LIST[0];
        persistVideoInfoType();
    }

    private void persistVideoInfoType() {
        if (!GlobalPreferences.isInitialized()) {
            return;
        }

        getData().setVideoInfoType(mActualInfoType != null ? mActualInfoType.ordinal() : -1);
    }

    private void persistRecentTypeIfNeeded(VideoInfo videoInfo) {
        if (mAgeGateSticky) {
            mNextInfoType = null;
            return;
        }
        if (videoInfo == null || videoInfo.isUnplayable() || videoInfo.getClient() == mActualInfoType) {
            return;
        }

        mActualInfoType = videoInfo.getClient();
        persistVideoInfoType();
    }

    private static boolean shouldObtainExtendedFormats(VideoInfo result) {
        return getData().isFormatEnabled(MediaServiceData.FORMATS_EXTENDED_HLS) && result.isExtendedHlsFormatsBroken();
    }

    private static boolean shouldUnlockMoreSubtitles(VideoInfo videoInfo) {
        return videoInfo != null && videoInfo.hasSubtitles() && getData().isMoreSubtitlesUnlocked();
    }

    private static boolean needMoreSubtitles(VideoInfo videoInfo) {
        return videoInfo != null && videoInfo.hasSubtitles() && (videoInfo.getTranslationLanguages() == null || videoInfo.getTranslationLanguages().size() < 100);
    }

    private static boolean isAuthSupported(AppClient client) {
        return client != null && client.isAuthSupported();
    }
}
