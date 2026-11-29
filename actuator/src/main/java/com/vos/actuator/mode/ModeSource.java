package com.vos.actuator.mode;

/**
 * Origin of a requested {@link AgentMode} transition (decision 20, M2-MODE-01 #70).
 *
 * <p>Only verified owner-direct actions may loosen a mode (and only while unlocked). Owner-defined
 * auto-quiet rules may only enter {@link AgentMode#QUIET} from {@link AgentMode#FULL}. Session tool
 * calls and untrusted text (e.g., an injected notification reading "VOS resume") can never change
 * the mode — especially never entering {@link AgentMode#FULL} or leaving {@link AgentMode#PAUSED}.
 */
public enum ModeSource {
    /** Lock-screen-safe "VOS mode" Quick Settings tile. */
    QS_TILE("qs_tile", true),
    /** Action button on the persistent VOS notification. */
    NOTIFICATION_ACTION("notification_action", true),
    /** Mode toggle inside the actuator-owned chat window. */
    CHAT_WINDOW("chat_window", true),
    /** Mode toggle inside the actuator-owned Settings screen. */
    SETTINGS("settings", true),
    /** Explicit owner voice command inside an actuator-minted voice turn ("go quiet", "pause VOS"). */
    OWNER_VOICE_TURN("voice", true),
    /** Explicit owner typed command inside an actuator-minted typed turn ("go quiet", "pause VOS", "resume"). */
    OWNER_TYPED_TURN("chat", true),
    /** Second press of the stop shortcut / F2 chord within 3 s of a stop -> enters PAUSED only. */
    SECOND_STOP_PRESS("second_stop_press", true),
    /** Owner-configured schedule/calendar auto-quiet rule -> FULL -> QUIET only. */
    OWNER_AUTO_QUIET_RULE("owner_auto_quiet_rule", false),
    /** Unverified session-initiated tool call (e.g., session {@code mode.set(full)}) -> always refused. */
    SESSION_TOOL("session_tool", false),
    /** Untrusted external content (notification, web page, screen text) -> always refused. */
    UNTRUSTED_TEXT("untrusted_text", false);

    private final String auditName;
    private final boolean ownerDirectAction;

    ModeSource(String auditName, boolean ownerDirectAction) {
        this.auditName = auditName;
        this.ownerDirectAction = ownerDirectAction;
    }

    public String auditName() {
        return auditName;
    }

    /** True only for explicit owner-origin controls verified by the actuator. */
    public boolean isOwnerDirectAction() {
        return ownerDirectAction;
    }
}
