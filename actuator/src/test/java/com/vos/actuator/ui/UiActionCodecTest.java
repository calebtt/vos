package com.vos.actuator.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.vault.VaultEntry;
import java.util.List;
import java.util.Set;
import org.json.JSONObject;
import org.junit.Test;

public class UiActionCodecTest {
    @Test
    public void parsesAllCoreSemanticActions() {
        assertEquals(UiAction.Kind.TAP, UiActionCodec.parseAction("{\"action\":\"tap\",\"id\":\"e1\"}").kind);
        UiAction tog = UiActionCodec.parseAction("{\"action\":\"set_toggle\",\"id\":\"e2\",\"on\":false}");
        assertEquals(UiAction.Kind.SET_TOGGLE, tog.kind);
        assertFalse(tog.wantToggleOn);

        UiAction scr = UiActionCodec.parseAction("{\"action\":\"scroll\",\"id\":\"e3\",\"toward\":\"end\"}");
        assertEquals(UiAction.ScrollToward.END, scr.scrollToward);

        UiAction vf = UiActionCodec.parseAction(
                "{\"action\":\"fill_vault\",\"id\":\"e4\",\"ref\":\"vault://login/a\",\"field\":\"password\"}");
        assertEquals(UiAction.Kind.FILL_VAULT, vf.kind);
        assertEquals("vault://login/a", vf.vaultRef);
        assertEquals("password", vf.vaultField);

        UiAction seq = UiActionCodec.parseAction(
                "{\"action\":\"act_seq\",\"actions\":[{\"action\":\"tap\",\"id\":\"e1\"},{\"action\":\"back\"}]}");
        assertEquals(UiAction.Kind.ACT_SEQ, seq.kind);
        assertEquals(2, seq.batch.size());
    }

    @Test
    public void rejectsRawFingerScrollDirectionsAndOversizedBatches() {
        for (String bad : new String[]{"up", "down", "left", "right"}) {
            IllegalArgumentException e = assertThrows(bad, IllegalArgumentException.class,
                    () -> UiActionCodec.parseAction("{\"action\":\"scroll\",\"toward\":\"" + bad + "\"}"));
            assertTrue(e.getMessage().contains("raw finger direction"));
        }
        assertThrows(IllegalArgumentException.class, () -> UiActionCodec.parseAction(
                "{\"action\":\"act_seq\",\"actions\":["
                        + "{\"action\":\"back\"},{\"action\":\"back\"},{\"action\":\"back\"},"
                        + "{\"action\":\"back\"},{\"action\":\"back\"},{\"action\":\"back\"}]}"));
        assertThrows(IllegalArgumentException.class, () -> UiActionCodec.parseAction("{\"action\":\"rm_rf\"}"));
    }

    @Test
    public void encodesObservationWithRedactedSecretsAndZeroSecretVaultHandles() throws Exception {
        ScreenSnapshot snap = ScreenSnapshot.builder()
                .treeGen(7)
                .foregroundPackage("com.example.shop")
                .pageTitle("Sign in")
                .displaySize(1080, 2400)
                .addNode(UiNode.builder("e1", new UiRect(10, 100, 1000, 220))
                        .windowPkg("com.example.shop").role("edit").editable(true).password(true)
                        .text("TopSecret999").build())
                .build();
        VaultEntry entry = VaultEntry.builder("shop", VaultEntry.Category.LOGIN, "Shop",
                        VaultEntry.Sensitivity.LOGIN_SECRET)
                .bindPackage("com.example.shop")
                .bindDomain("shop.example.com")
                .publicField("username", "owner@example.com")
                .secretField("password", "NeverExposeMe!")
                .secretField("totp_secret", "JBSWY3DPEHPK3PXP")
                .build();
        String json = UiActionCodec.encodeObservation(
                snap, ScreenSettler.State.SETTLED, Set.of("com.example.shop"), null,
                List.of(entry.redactedHandle()));
        assertFalse("password text must never leak into observation", json.contains("TopSecret999"));
        assertFalse("vault secret must never leak into observation", json.contains("NeverExposeMe!"));
        assertFalse("totp seed must never leak into observation", json.contains("JBSWY3DPEHPK3PXP"));
        JSONObject o = new JSONObject(json);
        assertEquals("OK", o.getString("status"));
        assertEquals("SETTLED", o.getString("settled"));
        assertEquals(1, o.getJSONArray("vault_directory").length());
        assertEquals("vault://login/shop", o.getJSONArray("vault_directory").getJSONObject(0).getString("ref"));
    }
}
