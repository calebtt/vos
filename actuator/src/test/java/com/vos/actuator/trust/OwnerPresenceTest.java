package com.vos.actuator.trust;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

public class OwnerPresenceTest {
    @Test
    public void physicalPanelTouchGrantsHandsPresenceFor60sAndRejectsSpoof() {
        AtomicLong clock = new AtomicLong(10_000L);
        List<Map<String, Object>> audits = new ArrayList<>();
        OwnerPresence p = new OwnerPresence(clock::get, audits::add);

        // Fails closed before panel is pinned or phone is unlocked.
        assertFalse(p.hasRecentPhysicalTouch());
        assertFalse(p.pinPhysicalPanel(3, "vos-inject-virtual"));
        assertTrue(p.pinPhysicalPanel(5, "fts_ts_panel_desc"));

        // Touch while locked does not grant presence.
        assertFalse(p.onTouchEvent(5, "fts_ts_panel_desc", false, "a11y"));
        assertFalse(p.hasRecentPhysicalTouch());

        // Human unlock + genuine physical panel touch -> HANDS presence for exactly 60s.
        p.onHumanUnlock();
        assertTrue(p.onTouchEvent(5, "fts_ts_panel_desc", false, "a11y"));
        assertTrue(p.hasRecentPhysicalTouch());
        OwnerPresence.CheckResult ok = p.check(OwnerPresence.SummonSource.PHONE_UNLOCKED, null);
        assertTrue(ok.present());
        assertEquals(OwnerPresence.Leg.HANDS, ok.leg());

        // At 60,000 ms still valid; at 60,001 ms expired.
        clock.addAndGet(60_000L);
        assertTrue(p.hasRecentPhysicalTouch());
        clock.addAndGet(1L);
        assertFalse(p.hasRecentPhysicalTouch());
        assertFalse(p.check(OwnerPresence.SummonSource.PHONE_UNLOCKED, null).present());

        // Spoofed/injected touch claiming pinned deviceId or vos-inject/uinput -> rejected & audited inject_spoof.
        audits.clear();
        assertFalse(p.onTouchEvent(5, "vos-inject", true, "vos-inject"));
        assertFalse(p.onTouchEvent(5, "wrong_descriptor", false, "uinput"));
        assertFalse(p.hasRecentPhysicalTouch());
        assertEquals(2, audits.size());
        assertEquals("inject_spoof", audits.get(0).get("audit_class"));
        assertEquals("inject_spoof", audits.get(1).get("audit_class"));
    }

    @Test
    public void headsetAclRequiresUnbrokenLinkSinceRealHumanUnlockNotTrustAgent() {
        AtomicLong clock = new AtomicLong(1_000L);
        List<Map<String, Object>> audits = new ArrayList<>();
        OwnerPresence p = new OwnerPresence(clock::get, audits::add);
        p.setAllowlistedHeadsets(Set.of("AA:BB:CC:DD:EE:01"));

        // Headset already ACL-connected BEFORE human unlock -> promoted on human unlock.
        p.onAclConnected("aa:bb:cc:dd:ee:01");
        assertFalse(p.hasUnbrokenHeadsetAcl("AA:BB:CC:DD:EE:01")); // still locked!

        // TrustAgent unlock MUST NOT create or renew Leg (a)!
        p.onTrustAgentUnlock();
        assertFalse(p.hasUnbrokenHeadsetAcl("AA:BB:CC:DD:EE:01"));
        assertFalse(p.check(OwnerPresence.SummonSource.HEADSET, "AA:BB:CC:DD:EE:01").present());

        // Real human unlock promotes continuously connected allowlisted headset.
        p.onHumanUnlock();
        assertTrue(p.hasUnbrokenHeadsetAcl("AA:BB:CC:DD:EE:01"));
        OwnerPresence.CheckResult headOk = p.check(OwnerPresence.SummonSource.HEADSET, "AA:BB:CC:DD:EE:01");
        assertTrue(headOk.present());
        assertEquals(OwnerPresence.Leg.HEADSET, headOk.leg());

        // Non-allowlisted headset connecting AFTER unlock does NOT gain Leg (a).
        p.onAclConnected("11:22:33:44:55:66");
        assertFalse(p.check(OwnerPresence.SummonSource.HEADSET, "11:22:33:44:55:66").present());

        // ACL disconnect immediately breaks Leg (a); reconnecting does NOT restore it until fresh human unlock.
        p.onAclDisconnected("AA:BB:CC:DD:EE:01");
        assertFalse(p.hasUnbrokenHeadsetAcl("AA:BB:CC:DD:EE:01"));
        p.onAclConnected("AA:BB:CC:DD:EE:01");
        assertFalse(p.hasUnbrokenHeadsetAcl("AA:BB:CC:DD:EE:01"));
        assertFalse(p.check(OwnerPresence.SummonSource.HEADSET, "AA:BB:CC:DD:EE:01").present());

        // Device lock blocks irreversible check(), while preserving unbroken headset ACL strictly for
        // §5.7 locked private reads until ACL disconnects. Presence never unlocks a locked phone.
        p.onHumanUnlock();
        assertTrue(p.hasUnbrokenHeadsetAcl("AA:BB:CC:DD:EE:01"));
        p.onDeviceLocked();
        assertTrue(p.isLocked());
        assertFalse(p.check(OwnerPresence.SummonSource.PHONE_LOCKED, "AA:BB:CC:DD:EE:01").present());
        assertFalse(p.check(OwnerPresence.SummonSource.HEADSET, "AA:BB:CC:DD:EE:01").present());
        assertTrue(p.checkLockedPrivateRead("AA:BB:CC:DD:EE:01").present());
        p.onAclDisconnected("AA:BB:CC:DD:EE:01");
        assertFalse(p.checkLockedPrivateRead("AA:BB:CC:DD:EE:01").present());
    }
}
