package com.vos.actuator.ui;

/**
 * One node from an accessibility window snapshot, attributed to its owning window package
 * (decision 32 window-owner rule) and carrying security metadata ({@code password},
 * {@code secureWindow}, {@code secretAutofillHint}) for redaction (§5.8) and Vault field-type
 * binding.
 */
public final class UiNode {
    public final String id;
    public final String parentId;
    public final int windowId;
    public final String windowPkg;
    public final String role;
    public final String resourceId;
    public final String text;
    public final String contentDesc;
    public final UiRect bounds;
    public final boolean clickable;
    public final boolean longClickable;
    public final boolean checkable;
    public final boolean checked;
    public final boolean editable;
    public final boolean enabled;
    public final boolean visible;
    public final boolean scrollable;
    public final boolean password;
    public final boolean secureWindow;
    public final boolean secretAutofillHint;
    public final boolean otpHint;
    public final boolean reverseLayout;
    public final boolean rtl;

    private UiNode(Builder b) {
        this.id = b.id;
        this.parentId = b.parentId;
        this.windowId = b.windowId;
        this.windowPkg = b.windowPkg;
        this.role = b.role == null ? "view" : b.role;
        this.resourceId = b.resourceId == null ? "" : b.resourceId;
        this.text = b.text == null ? "" : b.text;
        this.contentDesc = b.contentDesc == null ? "" : b.contentDesc;
        this.bounds = b.bounds == null ? new UiRect(0, 0, 0, 0) : b.bounds;
        this.clickable = b.clickable;
        this.longClickable = b.longClickable;
        this.checkable = b.checkable;
        this.checked = b.checked;
        this.editable = b.editable;
        this.enabled = b.enabled;
        this.visible = b.visible;
        this.scrollable = b.scrollable;
        this.password = b.password;
        this.secureWindow = b.secureWindow;
        this.secretAutofillHint = b.secretAutofillHint;
        this.otpHint = b.otpHint;
        this.reverseLayout = b.reverseLayout;
        this.rtl = b.rtl;
    }

    /** Interactive target eligible for snapping and Set-of-Mark (§3.13 / app-use-workflow §5.5). */
    public boolean isInteractive() {
        return clickable || longClickable || checkable || editable;
    }

    /** Primary human label (text, falling back to contentDescription), empty if none. */
    public String label() {
        if (!text.isBlank()) {
            return text.trim();
        }
        return contentDesc.trim();
    }

    /**
     * Redacted label safe to send to {@code com.vos.session}: never leaks secure-window, password,
     * secret-autofill-hint, or OTP-field text.
     */
    public String safeLabel() {
        if (secureWindow || password || secretAutofillHint || otpHint) {
            return "[secure]";
        }
        return label();
    }

    public static Builder builder(String id, UiRect bounds) {
        return new Builder(id, bounds);
    }

    public static final class Builder {
        private final String id;
        private final UiRect bounds;
        private String parentId;
        private int windowId;
        private String windowPkg;
        private String role = "view";
        private String resourceId = "";
        private String text = "";
        private String contentDesc = "";
        private boolean clickable;
        private boolean longClickable;
        private boolean checkable;
        private boolean checked;
        private boolean editable;
        private boolean enabled = true;
        private boolean visible = true;
        private boolean scrollable;
        private boolean password;
        private boolean secureWindow;
        private boolean secretAutofillHint;
        private boolean otpHint;
        private boolean reverseLayout;
        private boolean rtl;

        Builder(String id, UiRect bounds) {
            this.id = id;
            this.bounds = bounds;
        }

        public Builder parentId(String v) { this.parentId = v; return this; }
        public Builder windowId(int v) { this.windowId = v; return this; }
        public Builder windowPkg(String v) { this.windowPkg = v; return this; }
        public Builder role(String v) { this.role = v; return this; }
        public Builder resourceId(String v) { this.resourceId = v; return this; }
        public Builder text(String v) { this.text = v; return this; }
        public Builder contentDesc(String v) { this.contentDesc = v; return this; }
        public Builder clickable(boolean v) { this.clickable = v; return this; }
        public Builder longClickable(boolean v) { this.longClickable = v; return this; }
        public Builder checkable(boolean v) { this.checkable = v; return this; }
        public Builder checked(boolean v) { this.checked = v; return this; }
        public Builder editable(boolean v) { this.editable = v; return this; }
        public Builder enabled(boolean v) { this.enabled = v; return this; }
        public Builder visible(boolean v) { this.visible = v; return this; }
        public Builder scrollable(boolean v) { this.scrollable = v; return this; }
        public Builder password(boolean v) { this.password = v; return this; }
        public Builder secureWindow(boolean v) { this.secureWindow = v; return this; }
        public Builder secretAutofillHint(boolean v) { this.secretAutofillHint = v; return this; }
        public Builder otpHint(boolean v) { this.otpHint = v; return this; }
        public Builder reverseLayout(boolean v) { this.reverseLayout = v; return this; }
        public Builder rtl(boolean v) { this.rtl = v; return this; }

        public UiNode build() {
            return new UiNode(this);
        }
    }
}
