package com.vos.vtb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

/** M5-VTB-08 (#214): preferredModelClass is an allowlisted hint; owner policy wins. */
public class VtbModelClassTest {
    @Test
    public void knownClassesAccepted() {
        for (String ok : new String[] {"fast_text", "reasoning", "vision_step",
                "vision_step:large", "llm_text:small", null}) {
            assertTrue(String.valueOf(ok), VtbModelClass.isValid(ok));
        }
    }

    @Test
    public void vendorUrlAndInjectionRefused() {
        for (String bad : new String[] {"gpt-5", "https://evil.example/model",
                "vision_step:huge", "vision_step:large:extra", "unknown_class", "",
                "vision_step\n", "VISION_STEP ", "grok:latest", "../../etc"}) {
            assertFalse(bad, VtbModelClass.isValid(bad));
            try {
                new VtbToolSpec("notes.create", "x", VtbEffectClass.REVERSIBLE, bad, true);
                fail("accepted " + bad);
            } catch (IllegalArgumentException expected) {
                // ok
            }
        }
    }

    @Test
    public void specStoresExactHintAndRefusesSloppyOnes() {
        VtbToolSpec s = new VtbToolSpec("notes.search", "x", VtbEffectClass.READ, "fast_text",
                false);
        assertEquals("fast_text", s.preferredModelClass());
        assertFalse(VtbModelClass.isValid(" fast_text "));
        assertFalse(VtbModelClass.isValid("Fast_Text"));
    }

    @Test
    public void ownerCapWinsAndIsAudited() {
        RecordingAudit audit = new RecordingAudit();
        assertNull(VtbModelClass.applyOwnerCap("p.q", "maps.look", "vision_step:large", 1,
                audit));
        RecordingAudit.Event e = audit.last(VtbAudit.MODEL_HINT);
        assertEquals("owner_cap", e.fields.get("reason"));
        assertEquals("vision_step:large", e.fields.get("hint"));

        audit.events.clear();
        assertEquals("fast_text:small",
                VtbModelClass.applyOwnerCap("p.q", "t.u", "fast_text:small", 1, audit));
        assertTrue(audit.events.isEmpty());
        assertNull(VtbModelClass.applyOwnerCap("p.q", "t.u", "http://x", 3, audit));
        assertEquals("<invalid>", audit.last(VtbAudit.MODEL_HINT).fields.get("hint"));
    }
}
