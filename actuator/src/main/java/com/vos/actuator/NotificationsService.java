package com.vos.actuator;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Parcelable;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import com.vos.actuator.comms.NotificationPlatform;
import com.vos.actuator.comms.NotificationSnapshot;
import java.util.ArrayList;
import java.util.List;

/**
 * Actuator notification listener (§3.1, M2-INJ-01 #152, M2-REPLY-01 #157): provides MediaController
 * access, quoted notification snapshots, and rung-4 {@code RemoteInput} replies behind
 * {@link NotificationPlatform}. Fails closed ({@code null}) when the listener is not bound.
 */
public final class NotificationsService extends NotificationListenerService {
    private static volatile NotificationsService live;

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        live = this;
    }

    @Override
    public void onListenerDisconnected() {
        if (live == this) {
            live = null;
        }
        super.onListenerDisconnected();
    }

    /** Live {@link NotificationPlatform} backed by the connected listener; fails closed if unbound. */
    static NotificationPlatform platform() {
        return LIVE_PLATFORM;
    }

    private static final NotificationPlatform LIVE_PLATFORM = new NotificationPlatform() {
        @Override
        public List<NotificationSnapshot> listActiveNotifications() {
            NotificationsService svc = live;
            if (svc == null) {
                return null;
            }
            StatusBarNotification[] sbns;
            try {
                sbns = svc.getActiveNotifications();
            } catch (RuntimeException e) {
                return null;
            }
            if (sbns == null) {
                return List.of();
            }
            List<NotificationSnapshot> out = new ArrayList<>(sbns.length);
            for (StatusBarNotification sbn : sbns) {
                if (sbn == null || sbn.getNotification() == null) {
                    continue;
                }
                if (svc.getPackageName().equals(sbn.getPackageName())) {
                    continue; // skip VOS's own foreground/chat notifications
                }
                out.add(snapshotOf(svc, sbn));
            }
            return out;
        }

        @Override
        public boolean sendRemoteInputReply(String notificationKey, String resultKey, String replyBody) {
            NotificationsService svc = live;
            if (svc == null || notificationKey == null || resultKey == null || replyBody == null) {
                return false;
            }
            StatusBarNotification target = findSbn(svc, notificationKey);
            if (target == null || target.getNotification() == null || target.getNotification().actions == null) {
                return false;
            }
            for (Notification.Action action : target.getNotification().actions) {
                if (action == null || action.actionIntent == null || action.getRemoteInputs() == null) {
                    continue;
                }
                for (RemoteInput ri : action.getRemoteInputs()) {
                    if (ri != null && resultKey.equals(ri.getResultKey())) {
                        Intent fill = new Intent();
                        Bundle results = new Bundle();
                        results.putCharSequence(resultKey, replyBody);
                        RemoteInput.addResultsToIntent(action.getRemoteInputs(), fill, results);
                        try {
                            action.actionIntent.send(svc, 0, fill);
                            return true;
                        } catch (PendingIntent.CanceledException | RuntimeException e) {
                            return false;
                        }
                    }
                }
            }
            return false;
        }

        @Override
        public NotificationSnapshot findNotificationByKey(String notificationKey) {
            NotificationsService svc = live;
            if (svc == null || notificationKey == null) {
                return null;
            }
            StatusBarNotification sbn = findSbn(svc, notificationKey);
            return sbn == null ? null : snapshotOf(svc, sbn);
        }

        @Override
        public void sleep(long ms) {
            try {
                Thread.sleep(Math.max(1L, ms));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    };

    private static StatusBarNotification findSbn(NotificationsService svc, String key) {
        try {
            StatusBarNotification[] active = svc.getActiveNotifications(new String[] { key });
            if (active != null && active.length > 0 && active[0] != null) {
                return active[0];
            }
        } catch (RuntimeException ignored) {
            // Fall through to full scan below.
        }
        try {
            StatusBarNotification[] all = svc.getActiveNotifications();
            if (all != null) {
                for (StatusBarNotification sbn : all) {
                    if (sbn != null && key.equals(sbn.getKey())) {
                        return sbn;
                    }
                }
            }
        } catch (RuntimeException ignored) {
            return null;
        }
        return null;
    }

    private static NotificationSnapshot snapshotOf(NotificationsService svc, StatusBarNotification sbn) {
        Notification n = sbn.getNotification();
        Bundle extras = n.extras == null ? Bundle.EMPTY : n.extras;
        String pkg = sbn.getPackageName() == null ? "" : sbn.getPackageName();
        String appLabel = resolveAppLabel(svc.getPackageManager(), pkg);

        String title = charSeq(extras.getCharSequence(Notification.EXTRA_TITLE));
        String convTitle = charSeq(extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE));
        String text = charSeq(extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
        if (text.isEmpty()) {
            text = charSeq(extras.getCharSequence(Notification.EXTRA_TEXT));
        }

        List<String> history = new ArrayList<>();
        String sender = !convTitle.isEmpty() ? convTitle : title;
        Parcelable[] rawMsgs = extras.getParcelableArray(Notification.EXTRA_MESSAGES);
        if (rawMsgs != null) {
            for (Parcelable p : rawMsgs) {
                if (p instanceof Bundle mb) {
                    String mText = charSeq(mb.getCharSequence("text"));
                    if (!mText.isEmpty()) {
                        history.add(mText);
                    }
                    String mSender = charSeq(mb.getCharSequence("sender"));
                    if (sender.isEmpty() && !mSender.isEmpty()) {
                        sender = mSender;
                    }
                }
            }
        }

        String remoteKey = null;
        if (n.actions != null) {
            for (Notification.Action a : n.actions) {
                if (a != null && a.actionIntent != null && a.getRemoteInputs() != null) {
                    for (RemoteInput ri : a.getRemoteInputs()) {
                        if (ri != null && ri.getResultKey() != null && !ri.getResultKey().isBlank()) {
                            remoteKey = ri.getResultKey();
                            break;
                        }
                    }
                }
                if (remoteKey != null) {
                    break;
                }
            }
        }

        boolean sensitiveLocked = n.visibility == Notification.VISIBILITY_PRIVATE
                || n.visibility == Notification.VISIBILITY_SECRET;

        return new NotificationSnapshot(
                sbn.getKey(),
                pkg,
                appLabel,
                sender,
                title,
                text,
                sbn.getPostTime(),
                remoteKey != null,
                remoteKey,
                history,
                n.category,
                sensitiveLocked);
    }

    private static String resolveAppLabel(PackageManager pm, String pkg) {
        if (pm == null || pkg.isEmpty()) {
            return pkg;
        }
        try {
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence label = pm.getApplicationLabel(ai);
            return label == null || label.length() == 0 ? pkg : label.toString();
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return pkg;
        }
    }

    private static String charSeq(CharSequence cs) {
        return cs == null ? "" : cs.toString();
    }
}
