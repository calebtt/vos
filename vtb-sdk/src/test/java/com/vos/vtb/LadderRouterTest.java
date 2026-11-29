package com.vos.vtb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** M5-LAD-01 (#216): "Make a note: milk" with and without a provider installed. */
public class LadderRouterTest {
    private final RecordingAudit audit = new RecordingAudit();
    private final VtbRegistry registry = new VtbRegistry(VtbAudit.NONE);
    private final LadderRouter router = new LadderRouter(registry, audit);

    @Test
    public void withProviderRoutesToVtbRung() {
        registry.register(VtbFixtures.notesProvider());
        LadderRouter.Decision d = router.route("notes.create");
        assertEquals(LadderRouter.Rung.RUNG_2_VTB, d.rung());
        assertEquals(VtbFixtures.NOTES_PKG, d.providerPackage());
        assertEquals(VtbEffectClass.REVERSIBLE, d.effectiveClass());
        assertEquals("RUNG_2_VTB", audit.last(VtbAudit.LADDER).fields.get("rung"));
    }

    @Test
    public void withoutProviderFallsBackToUiLoop() {
        LadderRouter.Decision d = router.route("notes.create");
        assertEquals(LadderRouter.Rung.RUNG_8_UI_LOOP, d.rung());
        assertNull(d.providerPackage());
        assertEquals(VtbEffectClass.REVERSIBLE, d.effectiveClass());
    }

    @Test
    public void uninstallFallsBackAndReinstallReturns() {
        registry.register(VtbFixtures.notesProvider());
        registry.unregister(VtbFixtures.NOTES_PKG);
        assertEquals(LadderRouter.Rung.RUNG_8_UI_LOOP, router.route("notes.create").rung());
        registry.register(VtbFixtures.notesProvider());
        assertEquals(LadderRouter.Rung.RUNG_2_VTB, router.route("notes.create").rung());
    }

    @Test
    public void refusedProviderDoesNotWinRung2() {
        registry.register(new VtbProviderManifest(VtbFixtures.HOSTILE_PKG, "bad",
                VtbContract.PERMISSION_BIND_PROVIDER, java.util.Collections.singletonList(
                        new VtbToolSpec("notes.create", "x", VtbEffectClass.REVERSIBLE))));
        assertEquals(LadderRouter.Rung.RUNG_8_UI_LOOP, router.route("notes.create").rung());
    }

    @Test
    public void uiFallbackKeepsOsFloor() {
        assertEquals(VtbEffectClass.IRREVERSIBLE, router.route("messages.send").effectiveClass());
    }
}
