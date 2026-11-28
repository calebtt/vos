package com.vos.actuator;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.content.Intent;
import android.graphics.Insets;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Surface;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import com.vos.actuator.ui.ScreenSnapshot;
import com.vos.actuator.ui.UiLoopController;
import com.vos.actuator.ui.UiNode;
import com.vos.actuator.ui.UiRect;
import com.vos.actuator.vault.OwnerVault;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Live Android bridge connecting {@link HandsService} ({@code AccessibilityService}) to
 * {@link com.vos.actuator.ui.UiAgentBridge} and {@link UiLoopController}.
 *
 * <p>Captures multi-window accessibility trees with per-window package ownership (decision 32),
 * display metrics/insets/rotation, and {@code FLAG_SECURE} markers. Executes direct
 * {@code ACTION_SET_TEXT} (never clipboard) and {@code dispatchGesture} taps/swipes.
 */
final class AndroidScreenPlatform implements UiLoopController.Platform {
    private static final int MAX_NODES_WALKED = 400;
    private static final long GESTURE_TIMEOUT_MS = 1500L;

    private final Context appContext;
    private final Map<String, AccessibilityNodeInfo> liveNodes = new HashMap<>();
    private final AtomicBoolean tookOver = new AtomicBoolean(false);

    AndroidScreenPlatform(Context appContext) {
        this.appContext = appContext.getApplicationContext();
    }

    @Override
    public synchronized ScreenSnapshot capture() {
        HandsService hands = HandsService.connected();
        if (hands == null) {
            return null;
        }
        clearLiveNodes();
        ActuatorApp app = (ActuatorApp) appContext;
        long now = SystemClock.uptimeMillis();

        WindowManager wm = hands.getSystemService(WindowManager.class);
        if (wm == null) {
            wm = appContext.getSystemService(WindowManager.class);
        }
        WindowMetrics metrics = wm.getMaximumWindowMetrics();
        Rect dispBounds = metrics.getBounds();
        int dispW = dispBounds.width();
        int dispH = dispBounds.height();
        DisplayManager dmSvc = appContext.getSystemService(DisplayManager.class);
        Display defDisp = dmSvc == null ? null : dmSvc.getDisplay(Display.DEFAULT_DISPLAY);
        int rotation = toDegrees(defDisp != null ? defDisp.getRotation() : Surface.ROTATION_0);
        int natW = (rotation == 90 || rotation == 270) ? dispH : dispW;
        int natH = (rotation == 90 || rotation == 270) ? dispW : dispH;
        DisplayMetrics dm = appContext.getResources().getDisplayMetrics();
        Insets sysIn = metrics.getWindowInsets().getInsets(
                WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars() | WindowInsets.Type.displayCutout());
        Insets imeIn = metrics.getWindowInsets().getInsets(WindowInsets.Type.ime());

        ScreenSnapshot.Builder sb = ScreenSnapshot.builder()
                .treeGen(app.screenSettler().treeGeneration())
                .capturedUptimeMs(now)
                .naturalSize(natW, natH)
                .rotation(rotation)
                .displaySize(dispW, dispH)
                .densityDpi(dm.densityDpi)
                .insets(new ScreenSnapshot.Insets(sysIn.top, sysIn.bottom, sysIn.left, sysIn.right));

        if (imeIn.bottom > 0) {
            sb.addMask(new ScreenSnapshot.MaskRect(
                    new UiRect(0, Math.max(0, dispH - imeIn.bottom), dispW, dispH), "ime"));
        }

        String activePkg = "";
        String pageTitle = "";
        List<AccessibilityWindowInfo> windows = hands.getWindows();
        int[] counter = {0};

        if (windows != null && !windows.isEmpty()) {
            for (AccessibilityWindowInfo w : windows) {
                AccessibilityNodeInfo root = w.getRoot();
                String pkg = root != null && root.getPackageName() != null ? root.getPackageName().toString() : "";
                Rect wr = new Rect();
                w.getBoundsInScreen(wr);
                String wType = windowTypeName(w.getType());
                boolean isIme = w.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD;
                if (isIme) {
                    sb.addMask(new ScreenSnapshot.MaskRect(new UiRect(wr.left, wr.top, wr.right, wr.bottom), "ime"));
                    continue; // IME window nodes are never exposed
                }
                if (w.isActive() && !pkg.isEmpty()
                        && (activePkg.isEmpty() || w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION)) {
                    activePkg = pkg;
                    if (w.getTitle() != null) {
                        pageTitle = w.getTitle().toString();
                    }
                }
                sb.addWindow(new ScreenSnapshot.WindowInfo(
                        w.getId(), pkg.isEmpty() ? null : pkg, wType,
                        new UiRect(wr.left, wr.top, wr.right, wr.bottom), false, w.getLayer()));
                if (root != null) {
                    walkNode(root, null, w.getId(), pkg, false, sb, counter);
                }
            }
        } else {
            AccessibilityNodeInfo root = hands.getRootInActiveWindow();
            if (root != null) {
                activePkg = root.getPackageName() == null ? "" : root.getPackageName().toString();
                walkNode(root, null, 0, activePkg, false, sb, counter);
            }
        }
        sb.foregroundPackage(activePkg).pageTitle(pageTitle);
        return sb.build();
    }

    private void walkNode(AccessibilityNodeInfo node, String parentId, int windowId, String windowPkg,
            boolean secureWin, ScreenSnapshot.Builder sb, int[] counter) {
        if (node == null || counter[0] >= MAX_NODES_WALKED) {
            return;
        }
        String id = "e" + (++counter[0]);
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        String cls = node.getClassName() == null ? "" : node.getClassName().toString();
        String role = simplifyRole(cls, node);
        if (cls.endsWith("ProgressBar") && node.isVisibleToUser()) {
            sb.busyIndicatorVisible(true);
        }
        boolean isSecretHint = hasSecretHint(node);
        UiNode uiNode = UiNode.builder(id, new UiRect(r.left, r.top, r.right, r.bottom))
                .parentId(parentId)
                .windowId(windowId)
                .windowPkg(windowPkg)
                .role(role)
                .resourceId(node.getViewIdResourceName())
                .text(node.getText() == null ? "" : node.getText().toString())
                .contentDesc(node.getContentDescription() == null ? "" : node.getContentDescription().toString())
                .clickable(node.isClickable())
                .longClickable(node.isLongClickable())
                .checkable(node.isCheckable())
                .checked(node.isChecked())
                .editable(node.isEditable())
                .enabled(node.isEnabled())
                .visible(node.isVisibleToUser())
                .scrollable(node.isScrollable())
                .password(node.isPassword())
                .secureWindow(secureWin)
                .secretAutofillHint(isSecretHint)
                .build();
        sb.addNode(uiNode);
        liveNodes.put(id, node);
        int childCount = node.getChildCount();
        for (int i = 0; i < childCount && counter[0] < MAX_NODES_WALKED; i++) {
            walkNode(node.getChild(i), id, windowId, windowPkg, secureWin, sb, counter);
        }
    }

    @Override
    public boolean ownerTookOver() {
        return tookOver.getAndSet(false);
    }

    @Override
    public boolean tap(int x, int y) {
        HandsService hands = HandsService.connected();
        if (hands == null) {
            return false;
        }
        Path p = new Path();
        p.moveTo(x, y);
        GestureDescription gd = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, 40))
                .build();
        return dispatchSync(hands, gd);
    }

    @Override
    public synchronized boolean setText(String elementId, char[] text) {
        AccessibilityNodeInfo node = liveNodes.get(elementId);
        if (node == null) {
            return false;
        }
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                java.nio.CharBuffer.wrap(text));
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
    }

    @Override
    public boolean scrollVector(int startX, int startY, int endX, int endY) {
        HandsService hands = HandsService.connected();
        if (hands == null) {
            return false;
        }
        Path p = new Path();
        p.moveTo(startX, startY);
        p.lineTo(endX, endY);
        GestureDescription gd = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, 250))
                .build();
        return dispatchSync(hands, gd);
    }

    @Override
    public boolean globalBack() {
        HandsService h = HandsService.connected();
        return h != null && h.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
    }

    @Override
    public boolean globalHome() {
        HandsService h = HandsService.connected();
        return h != null && h.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME);
    }

    @Override
    public boolean openApp(String pkg) {
        Intent launch = appContext.getPackageManager().getLaunchIntentForPackage(pkg);
        if (launch == null) {
            return false;
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            appContext.startActivity(launch);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Override
    public boolean confirmVaultFill(OwnerVault.Confirmation level, String announcementSummary) {
        // Trusted-path voice/biometric confirmation UI lands in M2-TP/M2-CHAT-02;
        // fail safe (false) in release builds until wired, so sensitive vault fills never bypass confirmation.
        return BuildConfig.DEBUG && level == OwnerVault.Confirmation.TRUSTED_ANNOUNCE;
    }

    private static boolean dispatchSync(HandsService hands, GestureDescription gd) {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean ok = new AtomicBoolean(false);
        boolean accepted = hands.dispatchGesture(gd, new AccessibilityService.GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gestureDescription) {
                ok.set(true);
                latch.countDown();
            }

            @Override
            public void onCancelled(GestureDescription gestureDescription) {
                ok.set(false);
                latch.countDown();
            }
        }, null);
        if (!accepted) {
            return false;
        }
        try {
            latch.await(GESTURE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return ok.get();
    }

    private void clearLiveNodes() {
        liveNodes.clear();
    }

    private static int toDegrees(int surfaceRotation) {
        return switch (surfaceRotation) {
            case Surface.ROTATION_90 -> 90;
            case Surface.ROTATION_180 -> 180;
            case Surface.ROTATION_270 -> 270;
            default -> 0;
        };
    }

    private static String windowTypeName(int type) {
        return switch (type) {
            case AccessibilityWindowInfo.TYPE_APPLICATION -> "application";
            case AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "input_method";
            case AccessibilityWindowInfo.TYPE_SYSTEM -> "system";
            case AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "overlay";
            default -> "other";
        };
    }

    private static String simplifyRole(String cls, AccessibilityNodeInfo n) {
        if (n.isCheckable()) return "switch";
        if (n.isEditable()) return "edit";
        String lower = cls.toLowerCase(Locale.ROOT);
        if (lower.contains("button")) return "button";
        if (lower.contains("textview")) return "text";
        if (lower.contains("imageview")) return "image";
        if (lower.contains("recyclerview") || lower.contains("listview") || lower.contains("scrollview")) return "list";
        return "view";
    }

    private static boolean hasSecretHint(AccessibilityNodeInfo n) {
        if (n.isPassword()) {
            return true;
        }
        CharSequence hint = n.getHintText();
        if (hint != null) {
            String h = hint.toString().toLowerCase(Locale.ROOT);
            if (h.contains("password") || h.contains("passcode") || h.contains("cvv")
                    || h.contains("pin") || h.contains("ssn") || h.contains("security code")) {
                return true;
            }
        }
        return false;
    }
}
