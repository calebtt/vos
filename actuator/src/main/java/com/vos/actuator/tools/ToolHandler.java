package com.vos.actuator.tools;

/** Executes one catalog tool. Must return an honest {@link ToolResult}; never fake success. */
@FunctionalInterface
public interface ToolHandler {
    ToolResult handle(ToolCall call);
}
