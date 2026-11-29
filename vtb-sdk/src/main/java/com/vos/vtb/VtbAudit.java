package com.vos.vtb;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Audit sink seam for every VTB security decision. The actuator binds this to its hash-chained
 * audit log; tests bind a recording list. Fields never carry tool arguments or message text.
 */
public interface VtbAudit {
    /** Effect class raised to the OS floor (M5-VTB-04). */
    String EFFECT_FLOOR_UPGRADED = "vtb.effect_floor_upgraded";
    /** Binder caller refused (M5-VTB-03). */
    String AUTH_REFUSED = "vtb.auth_refused";
    /** Binder caller accepted (M5-VTB-03). */
    String AUTH_OK = "vtb.auth_ok";
    /** Provider registered (M5-VTB-01). */
    String PROVIDER_REGISTERED = "vtb.provider_registered";
    /** Provider manifest refused (M5-VTB-01). */
    String PROVIDER_REJECTED = "vtb.provider_rejected";
    /** Provider removed (M5-VTB-01). */
    String PROVIDER_UNREGISTERED = "vtb.provider_unregistered";
    /** A tool call finished, with its status (M5-VTB-02). */
    String DISPATCH = "vtb.dispatch";
    /** Provider said ok but the oracle disagreed or could not look (M5-VTB-02). */
    String ORACLE_MISMATCH = "vtb.oracle_mismatch";
    /** Owner confirmation refused or absent; nothing ran. */
    String CONFIRMATION_REFUSED = "vtb.confirmation_refused";
    /** Inbound goal decision (M5-VTB-05/06). */
    String INBOUND = "vtb.inbound";
    /** Owner blocked or unblocked a provider from asking (M5-VTB-06). */
    String INBOUND_BLOCK_CHANGED = "vtb.inbound_block_changed";
    /** A preferredModelClass hint was refused or capped by owner policy (M5-VTB-08). */
    String MODEL_HINT = "vtb.model_hint";
    /** Capability ladder rung chosen (M5-LAD-01). */
    String LADDER = "vtb.ladder";

    /** Records one event with flat string fields. */
    void record(String event, Map<String, String> fields);

    /** Discards everything. */
    VtbAudit NONE = (event, fields) -> { };

    /** Builds an ordered, unmodifiable field map from key/value pairs. */
    static Map<String, String> fields(String... keyValues) {
        if (keyValues.length % 2 != 0) {
            throw new IllegalArgumentException("odd number of key/value strings");
        }
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            m.put(keyValues[i], keyValues[i + 1] == null ? "" : keyValues[i + 1]);
        }
        return Collections.unmodifiableMap(m);
    }
}
