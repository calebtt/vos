package com.vos.actuator.ui;

import java.util.List;

/**
 * Typed action space for the modern Android computer-use loop (§3.13, decisions 27 & 39, plus
 * {@link Kind#FILL_VAULT} for zero-knowledge credential/profile injection).
 *
 * <p>Scrolls use content-intent directions only ({@link ScrollToward#END}, {@link ScrollToward#START},
 * {@link ScrollToward#NEXT}, {@link ScrollToward#PREV}); raw finger directions are never accepted.
 */
public final class UiAction {
    public enum Kind {
        TAP,
        LONG_PRESS,
        TYPE,
        SET_TOGGLE,
        TAP_SEQ,
        ACT_SEQ,
        SCROLL,
        PAN,
        BACK,
        HOME,
        OPEN_APP,
        ZOOM,
        TAP_POINT,
        TAP_BOX,
        FILL_VAULT,
        ANSWER,
        GOAL_REACHED,
        NEEDS_USER,
        GIVE_UP
    }

    /** Content-intent scroll directions (§3.5.1 scroll direction convention). */
    public enum ScrollToward { END, START, NEXT, PREV }

    /** Map pan directions: reveal what lies to the north/south/east/west. */
    public enum PanReveal { N, S, E, W }

    public final Kind kind;
    public final String elementId;
    public final List<String> elementIds; // TAP_SEQ
    public final List<UiAction> batch; // ACT_SEQ (<= 5)
    public final String text; // TYPE, ANSWER, NEEDS_USER, GIVE_UP
    public final boolean wantToggleOn; // SET_TOGGLE
    public final ScrollToward scrollToward;
    public final PanReveal panReveal;
    public final String targetPackage; // OPEN_APP
    public final String imageId; // TAP_POINT, TAP_BOX
    public final double[] coords; // TAP_POINT [a,b], TAP_BOX [a1,b1,a2,b2], ZOOM [x1,y1,x2,y2]
    public final String vaultRef; // FILL_VAULT
    public final String vaultField; // FILL_VAULT
    public final boolean confirmedByTrustedPath;
    /** Optional freshness guard: observation tree_gen the model acted on. */
    public final Long expectedTreeGen;
    /** Optional freshness guard: observation screen_sig the model acted on. */
    public final String expectedScreenSig;

    private UiAction(Builder b) {
        this.kind = b.kind;
        this.elementId = b.elementId;
        this.elementIds = b.elementIds == null ? List.of() : List.copyOf(b.elementIds);
        this.batch = b.batch == null ? List.of() : List.copyOf(b.batch);
        this.text = b.text;
        this.wantToggleOn = b.wantToggleOn;
        this.scrollToward = b.scrollToward;
        this.panReveal = b.panReveal;
        this.targetPackage = b.targetPackage;
        this.imageId = b.imageId;
        this.coords = b.coords == null ? null : b.coords.clone();
        this.vaultRef = b.vaultRef;
        this.vaultField = b.vaultField;
        this.confirmedByTrustedPath = b.confirmedByTrustedPath;
        this.expectedTreeGen = b.expectedTreeGen;
        this.expectedScreenSig = b.expectedScreenSig;
    }

    /** True if this action references an element id from a prior observation. */
    public boolean referencesElementId() {
        return elementId != null || !elementIds.isEmpty()
                || batch.stream().anyMatch(UiAction::referencesElementId);
    }

    public boolean changesState() {
        return kind != Kind.ANSWER && kind != Kind.GOAL_REACHED
                && kind != Kind.NEEDS_USER && kind != Kind.GIVE_UP && kind != Kind.ZOOM;
    }

    /** Stable key for stuck detection and audit lines (never includes vault secrets). */
    public String actId() {
        return switch (kind) {
            case TAP, LONG_PRESS -> kind.name() + ":" + elementId;
            case TYPE -> "TYPE:" + elementId + ":" + (text == null ? 0 : text.length());
            case SET_TOGGLE -> "SET_TOGGLE:" + elementId + ":" + (wantToggleOn ? "on" : "off");
            case TAP_SEQ -> "TAP_SEQ:" + String.join(",", elementIds);
            case ACT_SEQ -> "ACT_SEQ:" + batch.size();
            case SCROLL -> "SCROLL:" + scrollToward + ":" + (elementId == null ? "screen" : elementId);
            case PAN -> "PAN:" + panReveal;
            case OPEN_APP -> "OPEN_APP:" + targetPackage;
            case FILL_VAULT -> "FILL_VAULT:" + elementId + ":" + vaultRef + "#" + vaultField;
            case TAP_POINT, TAP_BOX -> kind.name() + ":" + imageId;
            case ZOOM -> elementId != null ? "ZOOM:" + elementId : "ZOOM:box";
            default -> kind.name();
        };
    }

    public static UiAction tap(String elementId) {
        return new Builder(Kind.TAP).elementId(elementId).build();
    }

    public static UiAction confirmedTap(String elementId) {
        return new Builder(Kind.TAP).elementId(elementId).confirmedByTrustedPath(true).build();
    }

    public static UiAction type(String elementId, String text) {
        return new Builder(Kind.TYPE).elementId(elementId).text(text).build();
    }

    public static UiAction setToggle(String elementId, boolean on) {
        return new Builder(Kind.SET_TOGGLE).elementId(elementId).wantToggleOn(on).build();
    }

    public static UiAction tapSeq(List<String> elementIds) {
        return new Builder(Kind.TAP_SEQ).elementIds(elementIds).build();
    }

    public static UiAction actSeq(List<UiAction> actions) {
        return new Builder(Kind.ACT_SEQ).batch(actions).build();
    }

    public static UiAction scroll(String elementId, ScrollToward toward) {
        return new Builder(Kind.SCROLL).elementId(elementId).scrollToward(toward).build();
    }

    public static UiAction openApp(String pkg) {
        return new Builder(Kind.OPEN_APP).targetPackage(pkg).build();
    }

    public static UiAction tapPoint(String imageId, double a, double b) {
        return new Builder(Kind.TAP_POINT).imageId(imageId).coords(new double[]{a, b}).build();
    }

    /**
     * Read-only {@code screen.zoom} on a display box {@code [x1,y1,x2,y2]}: pixels, or fractions of
     * the display when every value is within {@code 0..1}.
     */
    public static UiAction zoom(double x1, double y1, double x2, double y2) {
        return new Builder(Kind.ZOOM).coords(new double[]{x1, y1, x2, y2}).build();
    }

    /** Read-only {@code screen.zoom} on one observed element's bounds (padded). */
    public static UiAction zoomElement(String elementId) {
        return new Builder(Kind.ZOOM).elementId(elementId).build();
    }

    public static UiAction fillVault(String elementId, String ref, String field) {
        return new Builder(Kind.FILL_VAULT).elementId(elementId).vaultRef(ref).vaultField(field).build();
    }

    public static UiAction answer(String text) {
        return new Builder(Kind.ANSWER).text(text).build();
    }

    public static UiAction needsUser(String reason) {
        return new Builder(Kind.NEEDS_USER).text(reason).build();
    }

    public static UiAction giveUp(String reason) {
        return new Builder(Kind.GIVE_UP).text(reason).build();
    }

    public static final class Builder {
        private final Kind kind;
        private String elementId;
        private List<String> elementIds;
        private List<UiAction> batch;
        private String text;
        private boolean wantToggleOn;
        private ScrollToward scrollToward;
        private PanReveal panReveal;
        private String targetPackage;
        private String imageId;
        private double[] coords;
        private String vaultRef;
        private String vaultField;
        private boolean confirmedByTrustedPath;
        private Long expectedTreeGen;
        private String expectedScreenSig;

        public Builder(Kind kind) {
            this.kind = kind;
        }

        public Builder elementId(String v) { this.elementId = v; return this; }
        public Builder elementIds(List<String> v) { this.elementIds = v; return this; }
        public Builder batch(List<UiAction> v) { this.batch = v; return this; }
        public Builder text(String v) { this.text = v; return this; }
        public Builder wantToggleOn(boolean v) { this.wantToggleOn = v; return this; }
        public Builder scrollToward(ScrollToward v) { this.scrollToward = v; return this; }
        public Builder panReveal(PanReveal v) { this.panReveal = v; return this; }
        public Builder targetPackage(String v) { this.targetPackage = v; return this; }
        public Builder imageId(String v) { this.imageId = v; return this; }
        public Builder coords(double[] v) { this.coords = v; return this; }
        public Builder vaultRef(String v) { this.vaultRef = v; return this; }
        public Builder vaultField(String v) { this.vaultField = v; return this; }
        public Builder confirmedByTrustedPath(boolean v) { this.confirmedByTrustedPath = v; return this; }
        public Builder expectedTreeGen(Long v) { this.expectedTreeGen = v; return this; }
        public Builder expectedScreenSig(String v) { this.expectedScreenSig = v; return this; }

        public UiAction build() {
            return new UiAction(this);
        }
    }
}
