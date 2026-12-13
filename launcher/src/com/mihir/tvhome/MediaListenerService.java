package com.mihir.tvhome;

import android.service.notification.NotificationListenerService;

/**
 * Holds notification-listener access, which is the permission Android requires before an app may
 * read the active media session. The launcher uses it only to render the "now playing" card; this
 * service never touches notifications.
 *
 * Granted over ADB (or Settings → Apps → Special access → Notification access):
 *   adb shell cmd notification allow_listener com.mihir.tvhome/com.mihir.tvhome.MediaListenerService
 */
public class MediaListenerService extends NotificationListenerService {
}
