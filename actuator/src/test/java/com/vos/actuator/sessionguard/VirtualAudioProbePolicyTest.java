package com.vos.actuator.sessionguard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.sessionguard.VirtualAudioProbePolicy.OsTier;
import com.vos.actuator.sessionguard.VirtualAudioProbePolicy.ProbeInput;
import com.vos.actuator.sessionguard.VirtualAudioProbePolicy.ProbeResult;
import com.vos.actuator.sessionguard.VirtualAudioProbePolicy.Status;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

public class VirtualAudioProbePolicyTest {
    private final List<Map<String, Object>> audits = new ArrayList<>();
    private final VirtualAudioProbePolicy policy = new VirtualAudioProbePolicy(audits::add);

    private ProbeResult eval(OsTier tier, boolean vdm, boolean perm, String mode, boolean call) {
        return policy.evaluate(new ProbeInput(tier, vdm, perm, mode, call));
    }

    @Test
    public void tierFWithVdmAndPermissionIsAvailable() {
        ProbeResult r = eval(OsTier.TIER_F, true, true, "full", false);
        assertEquals(Status.AVAILABLE_VIRTUAL_AUDIO, r.status());
        assertTrue(r.supportsComputerControlAudio());
        assertNull(r.honestNotice());
        assertEquals("available", r.auditFields().get("reason"));
    }

    @Test
    public void tierSAndPFallBackWithHonestNotice() {
        for (OsTier tier : new OsTier[] {OsTier.TIER_S, OsTier.TIER_P}) {
            ProbeResult r = eval(tier, true, true, "full", false);
            assertEquals(Status.FALLBACK_SPEAKER_PATH, r.status());
            assertFalse(r.supportsComputerControlAudio());
            assertEquals(VirtualAudioProbePolicy.NOTICE_TIER_UNSUPPORTED, r.honestNotice());
            assertTrue(r.honestNotice().contains("isn't available"));
            assertTrue(r.honestNotice().contains("speaker"));
            assertEquals(tier.name(), r.auditFields().get("os_tier"));
        }
    }

    @Test
    public void nullTierFallsBack() {
        ProbeResult r = eval(null, true, true, "full", false);
        assertEquals(Status.FALLBACK_SPEAKER_PATH, r.status());
        assertEquals("unknown_tier", r.auditFields().get("reason"));
    }

    @Test
    public void tierFMissingVdmFallsBack() {
        ProbeResult r = eval(OsTier.TIER_F, false, true, "full", false);
        assertEquals(Status.FALLBACK_SPEAKER_PATH, r.status());
        assertEquals(VirtualAudioProbePolicy.NOTICE_NO_VDM, r.honestNotice());
    }

    @Test
    public void tierFMissingPermissionFallsBack() {
        ProbeResult r = eval(OsTier.TIER_F, true, false, "full", false);
        assertEquals(Status.FALLBACK_SPEAKER_PATH, r.status());
        assertEquals(VirtualAudioProbePolicy.NOTICE_NO_PERMISSION, r.honestNotice());
    }

    @Test
    public void activeCallIsRefusedEvenWhenFullyCapable() {
        ProbeResult r = eval(OsTier.TIER_F, true, true, "full", true);
        assertEquals(Status.REFUSED_IN_CALL, r.status());
        assertFalse(r.supportsComputerControlAudio());
        assertEquals(VirtualAudioProbePolicy.NOTICE_IN_CALL, r.honestNotice());
        assertEquals(false, r.auditFields().get("injects_into_call"));
    }

    @Test
    public void activeCallBeatsTierFallback() {
        assertEquals(Status.REFUSED_IN_CALL, eval(OsTier.TIER_S, false, false, "full", true).status());
    }

    @Test
    public void quietPausedAndUnknownModesAreRestricted() {
        for (String mode : new String[] {"quiet", "paused", "PAUSED", "nonsense", null}) {
            ProbeResult r = eval(OsTier.TIER_F, true, true, mode, false);
            assertEquals(Status.REFUSED_MODE_RESTRICTED, r.status());
            assertFalse(r.supportsComputerControlAudio());
            assertEquals(VirtualAudioProbePolicy.NOTICE_MODE_RESTRICTED, r.honestNotice());
        }
    }

    @Test
    public void modeRestrictionBeatsActiveCall() {
        assertEquals(Status.REFUSED_MODE_RESTRICTED, eval(OsTier.TIER_F, true, true, "paused", true).status());
    }

    @Test
    public void onlyAvailableEverSupportsComputerControlAudio() {
        for (OsTier tier : new OsTier[] {OsTier.TIER_S, OsTier.TIER_P, OsTier.TIER_F, null}) {
            for (boolean vdm : new boolean[] {true, false}) {
                for (boolean perm : new boolean[] {true, false}) {
                    for (String mode : new String[] {"full", "quiet", "paused", null}) {
                        for (boolean call : new boolean[] {true, false}) {
                            ProbeResult r = eval(tier, vdm, perm, mode, call);
                            boolean expectAvailable = tier == OsTier.TIER_F && vdm && perm
                                    && "full".equals(mode) && !call;
                            assertEquals(expectAvailable, r.supportsComputerControlAudio());
                            assertEquals(expectAvailable, r.status() == Status.AVAILABLE_VIRTUAL_AUDIO);
                            if (!expectAvailable) {
                                assertNotNull(r.honestNotice());
                            }
                            if (call) {
                                assertTrue(r.status() == Status.REFUSED_IN_CALL
                                        || r.status() == Status.REFUSED_MODE_RESTRICTED);
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    public void everyEvaluationIsAuditedWithSameFields() {
        ProbeResult r = eval(OsTier.TIER_P, false, false, "full", false);
        assertEquals(1, audits.size());
        assertSame(r.auditFields(), audits.get(0));
        Map<String, Object> a = audits.get(0);
        assertEquals(VirtualAudioProbePolicy.AUDIT_EVENT, a.get("event"));
        assertEquals("FALLBACK_SPEAKER_PATH", a.get("status"));
        assertEquals("full", a.get("agent_mode"));
        assertEquals(false, a.get("vdm_available"));
        assertEquals(false, a.get("audio_injection_permission"));
        assertEquals(false, a.get("active_voice_call"));
    }

    @Test(expected = UnsupportedOperationException.class)
    public void auditFieldsAreImmutable() {
        eval(OsTier.TIER_F, true, true, "full", false).auditFields().put("x", 1);
    }

    @Test(expected = IllegalArgumentException.class)
    public void resultRejectsSupportWithoutAvailableStatus() {
        new ProbeResult(Status.FALLBACK_SPEAKER_PATH, true, "notice", new HashMap<>());
    }

    @Test(expected = IllegalArgumentException.class)
    public void resultRejectsMissingNoticeOnFallback() {
        new ProbeResult(Status.FALLBACK_SPEAKER_PATH, false, " ", new HashMap<>());
    }

    @Test(expected = NullPointerException.class)
    public void rejectsNullInput() {
        policy.evaluate(null);
    }
}
