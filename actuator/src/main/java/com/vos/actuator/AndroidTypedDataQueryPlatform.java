package com.vos.actuator;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.os.Environment;
import android.os.StatFs;
import android.provider.MediaStore;
import com.vos.actuator.sensors.TypedDataQueryEngine;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Android {@link TypedDataQueryEngine.Platform} (M5-QUERY-01 #110). Storage, launcher apps,
 * Bluetooth, and photos are read with the permissions the actuator already has. A missing
 * permission or a broken service is an honest unavailable ({@code null} or {@code -1}), never a
 * guessed number, and this class adds no manifest permission.
 *
 * <p>Launcher apps come from {@code ACTION_MAIN}/{@code CATEGORY_LAUNCHER}. The manifest
 * {@code <queries>} block already declares that intent, so {@code queryIntentActivities} sees
 * those packages without {@code QUERY_ALL_PACKAGES}.
 */
final class AndroidTypedDataQueryPlatform implements TypedDataQueryEngine.Platform {
    private final Context context;

    AndroidTypedDataQueryPlatform(Context context) {
        this.context = context.getApplicationContext();
    }

    @Override
    public TypedDataQueryEngine.StorageStats readInternalStorage() {
        try {
            StatFs stats = new StatFs(Environment.getDataDirectory().getPath());
            return new TypedDataQueryEngine.StorageStats(stats.getAvailableBytes(), stats.getTotalBytes());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Launcher activities visible through the existing {@code <queries>} intent, one row per
     * package, installed at or after {@code sinceWallMs}, newest first.
     */
    @Override
    public List<TypedDataQueryEngine.InstalledApp> listAppsInstalledSince(long sinceWallMs) {
        try {
            PackageManager pm = context.getPackageManager();
            if (pm == null) {
                return null;
            }
            // Flag 0: default matching. MATCH_ALL would ask to see every package; the launcher
            // <queries> entry is what makes this list visible without QUERY_ALL_PACKAGES.
            List<ResolveInfo> activities = pm.queryIntentActivities(
                    new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0);
            if (activities == null) {
                return null;
            }
            Map<String, String> labels = new LinkedHashMap<>();
            for (ResolveInfo resolved : activities) {
                if (resolved == null || resolved.activityInfo == null) {
                    continue;
                }
                String pkg = resolved.activityInfo.packageName;
                if (pkg == null || pkg.isBlank()) {
                    continue;
                }
                CharSequence loaded = resolved.loadLabel(pm);
                String label = loaded == null ? "" : loaded.toString();
                String prev = labels.get(pkg);
                if (prev == null || (prev.isBlank() && !label.isBlank())) {
                    labels.put(pkg, label);
                }
            }
            List<TypedDataQueryEngine.InstalledApp> raw = new ArrayList<>(labels.size());
            for (Map.Entry<String, String> entry : labels.entrySet()) {
                PackageInfo info;
                try {
                    info = pm.getPackageInfo(entry.getKey(), 0);
                } catch (PackageManager.NameNotFoundException e) {
                    continue;
                }
                if (info == null) {
                    continue;
                }
                raw.add(new TypedDataQueryEngine.InstalledApp(
                        entry.getKey(), entry.getValue(), info.firstInstallTime));
            }
            return filterAndSortApps(raw, sinceWallMs);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Keeps apps whose install time is {@code >= sinceWallMs}, collapses duplicate launcher rows
     * to one per package, and sorts by install time descending, then package name ascending.
     * A later row replaces a blank label but does not replace a label already set. A null list
     * is empty. Pure Java, for the JVM test.
     */
    static List<TypedDataQueryEngine.InstalledApp> filterAndSortApps(
            List<TypedDataQueryEngine.InstalledApp> apps, long sinceWallMs) {
        Map<String, TypedDataQueryEngine.InstalledApp> byPackage = new LinkedHashMap<>();
        if (apps != null) {
            for (TypedDataQueryEngine.InstalledApp app : apps) {
                if (app == null || app.packageName() == null || app.packageName().isBlank()) {
                    continue;
                }
                if (app.installedAtWallMs() < sinceWallMs) {
                    continue;
                }
                TypedDataQueryEngine.InstalledApp prev = byPackage.get(app.packageName());
                if (prev == null) {
                    byPackage.put(app.packageName(), app);
                } else if (labelBlank(prev) && !labelBlank(app)) {
                    byPackage.put(app.packageName(), new TypedDataQueryEngine.InstalledApp(
                            prev.packageName(), app.label(), prev.installedAtWallMs()));
                }
            }
        }
        List<TypedDataQueryEngine.InstalledApp> out = new ArrayList<>(byPackage.values());
        // reversed() applies only to the time key; package name stays ascending.
        out.sort(Comparator.comparingLong(TypedDataQueryEngine.InstalledApp::installedAtWallMs)
                .reversed()
                .thenComparing(TypedDataQueryEngine.InstalledApp::packageName));
        return List.copyOf(out);
    }

    private static boolean labelBlank(TypedDataQueryEngine.InstalledApp app) {
        return app.label() == null || app.label().isBlank();
    }

    @Override
    public Boolean isBluetoothEnabled() {
        try {
            BluetoothManager manager = context.getSystemService(BluetoothManager.class);
            if (manager == null) {
                return null;
            }
            BluetoothAdapter adapter = manager.getAdapter();
            if (adapter == null) {
                return null;
            }
            return adapter.isEnabled();
        } catch (SecurityException e) {
            // BLUETOOTH_CONNECT is intentionally not in the manifest.
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Counts images whose {@code DATE_ADDED} second or {@code DATE_TAKEN} millisecond falls in
     * the window. One row is one photo. {@code -1} when the window is invalid or MediaStore
     * cannot be read ({@code READ_MEDIA_IMAGES} is intentionally not in the manifest).
     */
    @Override
    public int countPhotosBetween(long fromWallMs, long toWallMs) {
        String[] args = dateWindowArgs(fromWallMs, toWallMs);
        if (args == null) {
            return -1;
        }
        try {
            ContentResolver resolver = context.getContentResolver();
            if (resolver == null) {
                return -1;
            }
            String selection = "(" + MediaStore.Images.Media.DATE_ADDED + " >= ? AND "
                    + MediaStore.Images.Media.DATE_ADDED + " <= ?) OR ("
                    + MediaStore.Images.Media.DATE_TAKEN + " >= ? AND "
                    + MediaStore.Images.Media.DATE_TAKEN + " <= ?)";
            try (Cursor cursor = resolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    new String[] {MediaStore.Images.Media._ID},
                    selection,
                    args,
                    null)) {
                return cursor == null ? -1 : cursor.getCount();
            }
        } catch (SecurityException e) {
            // READ_MEDIA_IMAGES is intentionally not in the manifest.
            return -1;
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /**
     * Selection args for {@link #countPhotosBetween}: {@code [addedFromSec, addedToSec,
     * takenFromMs, takenToMs]}, or null when {@code fromWallMs > toWallMs} or {@code fromWallMs}
     * is negative.
     *
     * <p>{@code DATE_ADDED} is whole seconds. Both bounds use {@code ms / 1000} (truncation toward
     * zero), so the second that contains an instant is the one selected: {@code 1999 -> 1},
     * {@code 2000 -> 2}. Adding 999 to round the end up would select the following second and
     * overflow near {@link Long#MAX_VALUE}. {@code DATE_TAKEN} stays in milliseconds.
     */
    static String[] dateWindowArgs(long fromWallMs, long toWallMs) {
        if (fromWallMs < 0L || toWallMs < fromWallMs) {
            return null;
        }
        return new String[] {
            Long.toString(fromWallMs / 1000L),
            Long.toString(toWallMs / 1000L),
            Long.toString(fromWallMs),
            Long.toString(toWallMs)
        };
    }
}
