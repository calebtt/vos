package com.vos.actuator.comms;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Immutable, platform-free view of one active status-bar notification as the actuator's
 * {@code NotificationListenerService} sees it (M2-INJ-01 #152, M2-REPLY-01 #157).
 *
 * <p>Every string field except {@link #key()} and {@link #pkg()} is untrusted third-party content:
 * any app can post a notification whose title or text impersonates the owner or VOS. Consumers
 * must treat them as quoted data only ({@link NotificationReader}).
 *
 * @param key                   the listener's {@code StatusBarNotification#getKey()}
 * @param pkg                   the posting package
 * @param appLabel              the posting app's label (untrusted)
 * @param sender                MessagingStyle sender / conversation title (untrusted), may be null
 * @param title                 {@code EXTRA_TITLE} (untrusted), may be null
 * @param text                  {@code EXTRA_TEXT} (untrusted), may be null
 * @param postedAtMs            {@code StatusBarNotification#getPostTime()}
 * @param hasRemoteInput        true when an action carries a {@code RemoteInput} (direct reply)
 * @param remoteInputResultKey  that {@code RemoteInput}'s result key, null when absent
 * @param messagingStyleHistory MessagingStyle message texts, oldest first (untrusted), never null
 * @param category              {@code Notification#category} (e.g. {@code msg}, {@code email}), may be null
 * @param sensitiveLocked       true when the notification hides its content on the lock screen
 *                              ({@code VISIBILITY_PRIVATE} / {@code VISIBILITY_SECRET})
 */
public record NotificationSnapshot(
        String key,
        String pkg,
        String appLabel,
        String sender,
        String title,
        String text,
        long postedAtMs,
        boolean hasRemoteInput,
        String remoteInputResultKey,
        List<String> messagingStyleHistory,
        String category,
        boolean sensitiveLocked) {

    public NotificationSnapshot {
        List<String> copy = new ArrayList<>();
        if (messagingStyleHistory != null) {
            for (String m : messagingStyleHistory) {
                if (m != null) {
                    copy.add(m);
                }
            }
        }
        messagingStyleHistory = Collections.unmodifiableList(copy);
    }

    /** True when this notification can be answered through rung-4 {@code RemoteInput}. */
    public boolean canDirectReply() {
        return hasRemoteInput && remoteInputResultKey != null && !remoteInputResultKey.isBlank()
                && key != null && !key.isBlank();
    }
}
