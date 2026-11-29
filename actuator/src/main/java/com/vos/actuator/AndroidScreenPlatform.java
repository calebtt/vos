package com.vos.actuator;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.content.Intent;
import android.graphics.Insets;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.InputType;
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
import com.vos.actuator.ui.UiSafetyGate;
import com.vos.actuator.ui.WindowObservationCodec;
import com.vos.actuator.vault.OwnerVault;
import com.vos.actuator.vault.VaultEntry;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Live Android bridge connecting {@link HandsService} ({@code AccessibilityService}) to
 * {@link com.vos.actuator.ui.UiAgentBridge} and {@link UiLoopController}.
 *
 * <p>Captures multi-window accessibility trees with per-window package ownership (decision 32),
 * display metrics/insets/rotation, monotonic {@code captureEpoch} binding for safe {@code setText},
 * and browser URL-bar host extraction for strict domain matching. Note: stock Android's
 * {@link AccessibilityWindowInfo} does not expose {@code FLAG_SECURE}; blocked/sensitive packages
 * are marked secure at the window level here, and full {@code FLAG_SECURE} detection lands with
 * Tier F patch {@code F5}. Each window also carries its {@code CloudMinimizer} kind and bounded, redacted
 * text snippets ({@link WindowObservationCodec}) for the observation's {@code windows} array.
 */
final class AndroidScreenPlatform implements UiLoopController.Platform {
    private static final int MAX_NODES_WALKED = 400;
    private static final long GESTURE_TIMEOUT_MS = 1500L;

    /** Known browser URL-bar resource ID suffixes (owned by the browser package, never web content). */
    private static final Set<String> BROWSER_URL_BAR_IDS = Set.of(
            "url_bar",
            "mozac_browser_toolbar_url_view",
            "location_bar_edit_text");

    private static final Set<String> OTP_TOKENS = Set.of(
            "otp", "totp", "2fa", "onetime", "mfa");
    private static final Pattern OTP_PHRASES = Pattern.compile(
            "\\b(one[- ]?time|verification\\s+code|auth(?:entication)?\\s+code|security\\s+code|2fa\\s+code)\\b");
    private static final Set<String> NON_OTP_NUMERIC_TOKENS = Set.of(
            "zip", "postal", "postcode", "year", "age", "month", "day", "dob",
            "birth", "cvv", "cvc", "pin", "card", "phone", "tel");

    private final Context appContext;
    private final Set<String> securePackages;
    private final Map<String, AccessibilityNodeInfo> liveNodes = new HashMap<>();
    private final AtomicBoolean tookOver = new AtomicBoolean(false);
    private long liveEpoch = 0;

    AndroidScreenPlatform(Context appContext) {
        this(appContext, Set.of());
    }

    AndroidScreenPlatform(Context appContext, Set<String> extraSecurePackages) {
        this.appContext = appContext.getApplicationContext();
        this.securePackages = extraSecurePackages == null ? Set.of() : Set.copyOf(extraSecurePackages);
    }

    @Override
    public synchronized ScreenSnapshot capture() {
        HandsService hands = HandsService.connected();
        if (hands == null) {
            return null;
        }
        clearLiveNodes();
        long epoch = ++liveEpoch;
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
                .captureEpoch(epoch)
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
        String[] activeDomain = {null};
        List<AccessibilityWindowInfo> windows;
        try {
            windows = hands.getWindows();
        } catch (RuntimeException e) { // SecurityException / binder death: fall back to the active window
            windows = null;
        }
        int[] counter = {0};

        if (windows != null && !windows.isEmpty()) {
            boolean splitScreen = false;
            for (AccessibilityWindowInfo w : windows) {
                if (w != null && w.getType() == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER) {
                    splitScreen = true;
                    break;
                }
            }
            for (AccessibilityWindowInfo w : windows) {
                if (w == null) {
                    continue;
                }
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
                boolean secureWin = isSecurePackage(pkg);
                if (w.isActive() && !pkg.isEmpty()
                        && (activePkg.isEmpty() || w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION)) {
                    activePkg = pkg;
                    if (w.getTitle() != null) {
                        pageTitle = w.getTitle().toString();
                    }
                }
                List<UiNode> windowNodes = new ArrayList<>();
                if (root != null) {
                    walkNode(root, null, w.getId(), pkg, secureWin, w.isActive(), false, dispH, activeDomain, sb,
                            counter, windowNodes);
                }
                String title = w.getTitle() == null ? "" : w.getTitle().toString();
                WindowObservationCodec.WindowKind kind = WindowObservationCodec.kindFor(
                        w.getType(), pkg, title, splitScreen, w.isInPictureInPictureMode());
                sb.addWindow(new ScreenSnapshot.WindowInfo(
                        w.getId(), pkg.isEmpty() ? null : pkg, wType,
                        new UiRect(wr.left, wr.top, wr.right, wr.bottom), secureWin, w.getLayer(),
                        kind, WindowObservationCodec.snippets(windowNodes, secureWin)));
            }
        } else {
            AccessibilityNodeInfo root = hands.getRootInActiveWindow();
            if (root != null) {
                activePkg = root.getPackageName() == null ? "" : root.getPackageName().toString();
                boolean secureWin = isSecurePackage(activePkg);
                walkNode(root, null, 0, activePkg, secureWin, true, false, dispH, activeDomain, sb, counter, null);
            }
        }
        sb.foregroundPackage(activePkg).pageTitle(pageTitle);
        if (UiSafetyGate.BROWSER_PACKAGES.contains(activePkg) && activeDomain[0] != null) {
            sb.activeDomain(activeDomain[0]);
        }
        return sb.build();
    }

    private boolean isSecurePackage(String pkg) {
        return UiSafetyGate.BLOCKED_PACKAGES.contains(pkg) || securePackages.contains(pkg);
    }

    private void walkNode(AccessibilityNodeInfo node, String parentId, int windowId, String windowPkg,
            boolean secureWin, boolean activeWin, boolean inWebView, int dispH, String[] activeDomain,
            ScreenSnapshot.Builder sb, int[] counter, List<UiNode> windowNodes) {
        if (node == null || counter[0] >= MAX_NODES_WALKED) {
            return;
        }
        String id = "e" + (++counter[0]);
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        String cls = node.getClassName() == null ? "" : node.getClassName().toString();
        boolean nodeIsWebView = inWebView || cls.contains("WebView");
        String role = simplifyRole(cls, node);
        if (cls.endsWith("ProgressBar") && node.isVisibleToUser()) {
            sb.busyIndicatorVisible(true);
        }
        String resId = node.getViewIdResourceName();
        String nodeText = node.getText() == null ? "" : node.getText().toString();
        // Extract browser domain ONLY from a visible, editable, top-toolbar browser-chrome URL bar
        // outside any WebView subtree so web content can never spoof a trusted domain.
        if (activeWin && !nodeIsWebView && activeDomain[0] == null
                && UiSafetyGate.BROWSER_PACKAGES.contains(windowPkg)
                && node.isVisibleToUser() && node.isEditable()
                && r.top >= 0 && r.height() > 0 && r.bottom <= Math.max(dispH / 3, 400)
                && isBrowserUrlBar(windowPkg, resId) && !nodeText.isBlank()) {
            activeDomain[0] = extractHostFromUrlBar(nodeText);
        }
        boolean isSecretHint = hasSecretHint(node);
        boolean isOtpHint = hasOtpHint(node);
        UiNode uiNode = UiNode.builder(id, new UiRect(r.left, r.top, r.right, r.bottom))
                .parentId(parentId)
                .windowId(windowId)
                .windowPkg(windowPkg)
                .role(role)
                .resourceId(resId)
                .text(nodeText)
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
                .otpHint(isOtpHint)
                .build();
        sb.addNode(uiNode);
        if (windowNodes != null) {
            windowNodes.add(uiNode);
        }
        liveNodes.put(id, node);
        int childCount = node.getChildCount();
        for (int i = 0; i < childCount && counter[0] < MAX_NODES_WALKED; i++) {
            walkNode(node.getChild(i), id, windowId, windowPkg, secureWin, activeWin, nodeIsWebView,
                    dispH, activeDomain, sb, counter, windowNodes);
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
        return performSetText(node, text);
    }

    /**
     * Epoch- and identity-verified {@code ACTION_SET_TEXT}: refuses to write if {@code liveNodes}
     * was replaced since {@code snap} was captured or if the live node's package, editability, or
     * password bit no longer matches the gate-checked {@link UiNode}.
     */
    @Override
    public synchronized boolean setText(ScreenSnapshot snap, UiNode checkedNode, char[] text) {
        if (snap == null || checkedNode == null || snap.captureEpoch != liveEpoch) {
            return false;
        }
        AccessibilityNodeInfo node = liveNodes.get(checkedNode.id);
        if (node == null || !node.isEditable() || node.isPassword() != checkedNode.password) {
            return false;
        }
        String livePkg = node.getPackageName() == null ? "" : node.getPackageName().toString();
        String wantPkg = checkedNode.windowPkg == null ? "" : checkedNode.windowPkg;
        if (!wantPkg.isEmpty() && !wantPkg.equals(livePkg)) {
            return false;
        }
        return performSetText(node, text);
    }

    private static boolean performSetText(AccessibilityNodeInfo node, char[] text) {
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
        // Trusted-path voice/biometric confirmation UI lands in M2-TP/M2-CHAT-02.
        // Fail closed (false) on all release builds AND on physical devices running debug builds;
        // allow TRUSTED_ANNOUNCE only on headless emulator pre-check builds.
        return BuildConfig.DEBUG && isEmulator() && level == OwnerVault.Confirmation.TRUSTED_ANNOUNCE;
    }

    private static boolean isEmulator() {
        String fp = Build.FINGERPRINT == null ? "" : Build.FINGERPRINT.toLowerCase(Locale.ROOT);
        String hw = Build.HARDWARE == null ? "" : Build.HARDWARE.toLowerCase(Locale.ROOT);
        return fp.contains("generic") || fp.contains("emulator")
                || hw.contains("ranchu") || hw.contains("goldfish");
    }

    /**
     * Strictly parses a bare HTTPS host from a browser URL bar string; rejects plaintext {@code http://},
     * userinfo ({@code @}), non-HTTPS schemes, and ambiguous strings (returns null to fail closed).
     */
    static String extractHostFromUrlBar(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.isEmpty() || s.contains(" ") || s.contains("@")) {
            return null;
        }
        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://")) {
            return null; // never bind vault logins to plaintext HTTP
        }
        // Vanadium/Chrome omits "https://" for HTTPS origins while keeping explicit schemes for others.
        String candidate = s.contains("://") ? s : ("https://" + s);
        try {
            URI uri = URI.create(candidate);
            String scheme = uri.getScheme();
            if (scheme == null || !"https".equalsIgnoreCase(scheme)) {
                return null;
            }
            if (uri.getUserInfo() != null) {
                return null;
            }
            return VaultEntry.normalizeDomain(uri.getHost());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean isBrowserUrlBar(String browserPkg, String resourceId) {
        if (resourceId == null || !resourceId.startsWith(browserPkg + ":id/")) {
            return false;
        }
        String suffix = resourceId.substring((browserPkg + ":id/").length());
        return BROWSER_URL_BAR_IDS.contains(suffix);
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
        if (lower.contains("webview")) return "webview";
        if (lower.contains("surfaceview") || lower.contains("textureview")
                || lower.contains("flutterview") || lower.contains("mapview")) {
            return "surface";
        }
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

    private static boolean hasOtpHint(AccessibilityNodeInfo n) {
        return isOtpField(
                n.isEditable(),
                n.getInputType(),
                n.getMaxTextLength(),
                n.getHintText() == null ? null : n.getHintText().toString(),
                n.getContentDescription() == null ? null : n.getContentDescription().toString(),
                n.getViewIdResourceName());
    }

    /**
     * Token-boundary OTP field detector: matches explicit OTP/2FA/verification-code tokens or
     * short numeric fields (4..8 digits) while rejecting unrelated substrings like {@code footprint_*},
     * {@code photo_options}, or postal/ZIP/year numeric fields.
     */
    static boolean isOtpField(boolean editable, int inputType, int maxLen,
            String hint, String contentDesc, String resourceId) {
        if (!editable) {
            return false;
        }
        String raw = ((hint == null ? "" : hint) + " "
                + (contentDesc == null ? "" : contentDesc) + " "
                + (resourceId == null ? "" : resourceId));
        // Split camelCase and non-alphanumeric separators into clean lowercase word tokens.
        String spaced = raw.replaceAll("([a-z])([A-Z])", "$1 $2")
                .replaceAll("[^A-Za-z0-9]+", " ")
                .toLowerCase(Locale.ROOT)
                .trim();
        if (OTP_PHRASES.matcher(spaced).find()) {
            return true;
        }
        boolean hasNonOtpNumericWord = false;
        if (!spaced.isEmpty()) {
            for (String tok : spaced.split("\\s+")) {
                if (OTP_TOKENS.contains(tok)) {
                    return true;
                }
                if (NON_OTP_NUMERIC_TOKENS.contains(tok)) {
                    hasNonOtpNumericWord = true;
                }
            }
        }
        int inputClass = inputType & InputType.TYPE_MASK_CLASS;
        return inputClass == InputType.TYPE_CLASS_NUMBER && maxLen >= 4 && maxLen <= 8 && !hasNonOtpNumericWord;
    }
}
