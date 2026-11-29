package com.vos.actuator.tools;

/**
 * Who is calling the on-device tool surface (§3.5.2, M3-TOOL-01 #172). The first four are the
 * actuator's on-device crew; {@link #SESSION_EXTERNAL} is the session app (or anything outside the
 * actuator process) and is ALWAYS refused: the session reaches tools only through an owner goal,
 * never by calling this surface directly.
 */
public enum CrewRole {
    OPERATOR,
    DUPLEX,
    FILES,
    ANNOUNCER,
    SESSION_EXTERNAL
}
