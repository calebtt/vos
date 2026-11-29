package com.vos.actuator;

import android.app.NotificationManager;
import android.content.ContentResolver;
import android.content.Context;
import android.media.AudioManager;
import android.provider.Settings;
import com.vos.actuator.undo.SettingsPlatform;

/**
 * Android platform adapter for {@link SettingsPlatform} backing {@code UndoJournal} (M2-UNDO-01
 * #155). Uses existing actuator permissions only and reports honest {@link SecurityException} or
 * {@link UnobservableException} when a system write or readback is unavailable.
 */
final class AndroidSettingsPlatform implements SettingsPlatform {
    private final Context context;
    private final AudioManager audioManager;
    private final NotificationManager notificationManager;

    AndroidSettingsPlatform(Context context) {
        this.context = context.getApplicationContext();
        this.audioManager = this.context.getSystemService(AudioManager.class);
        this.notificationManager = this.context.getSystemService(NotificationManager.class);
    }

    @Override
    public void setStreamVolume(int stream, int index) {
        if (audioManager == null) {
            throw new UnobservableException("AudioManager unavailable");
        }
        audioManager.setStreamVolume(stream, index, 0);
    }

    @Override
    public int getStreamVolume(int stream) {
        if (audioManager == null) {
            throw new UnobservableException("AudioManager unavailable");
        }
        return audioManager.getStreamVolume(stream);
    }

    @Override
    public void setInterruptionFilter(int filter) {
        if (notificationManager == null) {
            throw new UnobservableException("NotificationManager unavailable");
        }
        if (!notificationManager.isNotificationPolicyAccessGranted()) {
            throw new SecurityException("notification policy access not granted");
        }
        notificationManager.setInterruptionFilter(filter);
    }

    @Override
    public int getInterruptionFilter() {
        if (notificationManager == null) {
            throw new UnobservableException("NotificationManager unavailable");
        }
        return notificationManager.getCurrentInterruptionFilter();
    }

    @Override
    public void setAutoBrightness(boolean auto) {
        if (!Settings.System.canWrite(context)) {
            throw new SecurityException("WRITE_SETTINGS not granted");
        }
        ContentResolver cr = context.getContentResolver();
        Settings.System.putInt(
                cr,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                auto ? Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                        : Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
    }

    @Override
    public boolean isAutoBrightness() {
        try {
            int mode = Settings.System.getInt(
                    context.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE);
            return mode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC;
        } catch (Settings.SettingNotFoundException e) {
            throw new UnobservableException("SCREEN_BRIGHTNESS_MODE unreadable");
        }
    }

    @Override
    public void setBrightness(int level) {
        if (!Settings.System.canWrite(context)) {
            throw new SecurityException("WRITE_SETTINGS not granted");
        }
        Settings.System.putInt(context.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, level);
    }

    @Override
    public int getBrightness() {
        try {
            return Settings.System.getInt(context.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS);
        } catch (Settings.SettingNotFoundException e) {
            throw new UnobservableException("SCREEN_BRIGHTNESS unreadable");
        }
    }
}
