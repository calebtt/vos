package com.vos.actuator.comms;

import java.util.List;

/**
 * Seam over the actuator's {@code NotificationListenerService} so {@link NotificationReader} and
 * {@link NotificationReplier} run on the JVM. The Android implementation lives with the listener
 * service; nothing here touches the manifest, permissions or exported components.
 */
public interface NotificationPlatform {
    /**
     * The currently active notifications, or {@code null} when the listener is not bound
     * (callers fail closed).
     */
    List<NotificationSnapshot> listActiveNotifications();

    /**
     * Fires the notification's {@code RemoteInput} reply action with {@code replyBody} under
     * {@code resultKey}. Returns {@code true} only when the {@code PendingIntent} was sent without
     * error. A {@code true} here is a confession, not proof: delivery is verified separately via
     * {@link #findNotificationByKey(String)} (P3, oracle over confession).
     */
    boolean sendRemoteInputReply(String notificationKey, String resultKey, String replyBody);

    /** The current state of {@code notificationKey}, or {@code null} when it is no longer active. */
    NotificationSnapshot findNotificationByKey(String notificationKey);

    /** Sleeps between oracle polls (the JVM tests advance a fake clock instead). */
    void sleep(long ms);
}
