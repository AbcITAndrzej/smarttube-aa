package com.liskovsoft.mediaserviceinterfaces;

public interface ServiceManager {
    SignInService getSignInService();
    RemoteControlService getRemoteControlService();
    ContentService getContentService();
    MediaItemService getMediaItemService();
    LiveChatService getLiveChatService();
    CommentsService getCommentsService();
    NotificationsService getNotificationsService();
    ChannelGroupService getChannelGroupService();
    void invalidateCache();
    void invalidateFormatCache();
    void refreshCacheIfNeeded();
    void switchNextClient();
    void switchNextClientNow();
    void applyNoPlaybackFix();
    void applySubtitleFix();
    void reloadPlayerResponse(String videoId, String reloadPlaybackToken);
}
