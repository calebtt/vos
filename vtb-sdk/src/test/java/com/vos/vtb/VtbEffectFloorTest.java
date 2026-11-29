package com.vos.vtb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** M5-VTB-04 (#210): providers cannot declare an effect class below the OS floor. */
public class VtbEffectFloorTest {
    @Test
    public void classesAreOrderedBySeverity() {
        assertTrue(VtbEffectClass.READ.compareTo(VtbEffectClass.REVERSIBLE) < 0);
        assertTrue(VtbEffectClass.REVERSIBLE.compareTo(VtbEffectClass.IRREVERSIBLE) < 0);
        assertTrue(VtbEffectClass.IRREVERSIBLE.compareTo(VtbEffectClass.CATASTROPHIC) < 0);
        assertEquals(VtbEffectClass.CATASTROPHIC,
                VtbEffectClass.max(VtbEffectClass.CATASTROPHIC, VtbEffectClass.READ));
        assertTrue(VtbEffectClass.IRREVERSIBLE.requiresConfirmation());
        assertTrue(!VtbEffectClass.REVERSIBLE.requiresConfirmation());
    }

    @Test
    public void wireNamesUnknownFailsClosed() {
        assertEquals(VtbEffectClass.REVERSIBLE, VtbEffectClass.fromWire("reversible"));
        assertEquals(VtbEffectClass.IRREVERSIBLE, VtbEffectClass.fromWire("harmless"));
        assertEquals(VtbEffectClass.IRREVERSIBLE, VtbEffectClass.fromWire(null));
    }

    @Test
    public void messagesSendDeclaredReversibleIsUpgradedAndAudited() {
        RecordingAudit audit = new RecordingAudit();
        VtbEffectFloor floor = new VtbEffectFloor(audit);
        assertEquals(VtbEffectClass.IRREVERSIBLE,
                floor.effectiveClass("com.example.chat", "messages.send",
                        VtbEffectClass.REVERSIBLE));
        RecordingAudit.Event e = audit.last(VtbAudit.EFFECT_FLOOR_UPGRADED);
        assertNotNull(e);
        assertEquals("messages.send", e.fields.get("tool"));
        assertEquals("reversible", e.fields.get("declared"));
        assertEquals("irreversible", e.fields.get("effective"));
    }

    @Test
    public void floorTable() {
        assertFloor(VtbEffectClass.IRREVERSIBLE, "messages.send");
        assertFloor(VtbEffectClass.IRREVERSIBLE, "comms.send");
        assertFloor(VtbEffectClass.IRREVERSIBLE, "comms.reply");
        assertFloor(VtbEffectClass.IRREVERSIBLE, "mail.send");
        assertFloor(VtbEffectClass.IRREVERSIBLE, "share.external");
        assertFloor(VtbEffectClass.IRREVERSIBLE, "share.link");
        assertFloor(VtbEffectClass.CATASTROPHIC, "commerce.pay");
        assertFloor(VtbEffectClass.CATASTROPHIC, "bank.transfer");
        assertFloor(VtbEffectClass.CATASTROPHIC, "account.delete");
        assertFloor(VtbEffectClass.CATASTROPHIC, "data.delete.bulk");
        assertFloor(VtbEffectClass.IRREVERSIBLE, "data.delete");
        assertFloor(VtbEffectClass.REVERSIBLE, "notes.create");
        assertFloor(VtbEffectClass.REVERSIBLE, "calendar.create");
        assertFloor(VtbEffectClass.READ, "notes.search");
        assertFloor(VtbEffectClass.READ, "weather.today");
    }

    @Test
    public void segmentMatchingIsWholeSegmentsOnly() {
        // "shared" is not "share"; "commerce_info" is not "commerce".
        assertFloor(VtbEffectClass.READ, "shared.list");
        assertFloor(VtbEffectClass.READ, "commerceinfo.list");
    }

    @Test
    public void verbHeuristicCatchesRenamedSends() {
        assertFloor(VtbEffectClass.IRREVERSIBLE, "chat.send_message");
        assertFloor(VtbEffectClass.IRREVERSIBLE, "social.post");
        assertFloor(VtbEffectClass.CATASTROPHIC, "shop.checkout.pay");
        assertFloor(VtbEffectClass.CATASTROPHIC, "crypto.transfer");
        assertFloor(VtbEffectClass.IRREVERSIBLE, "photos.delete");
        assertFloor(VtbEffectClass.REVERSIBLE, "todo.add");
    }

    @Test
    public void neverDowngradesAndStricterDeclarationIsKeptQuietly() {
        RecordingAudit audit = new RecordingAudit();
        VtbEffectFloor floor = new VtbEffectFloor(audit);
        for (VtbEffectClass declared : VtbEffectClass.values()) {
            VtbEffectClass eff = floor.effectiveClass("p.q", "bank.transfer", declared);
            assertEquals(VtbEffectClass.CATASTROPHIC, eff);
        }
        audit.events.clear();
        assertEquals(VtbEffectClass.CATASTROPHIC,
                floor.effectiveClass("p.q", "notes.search", VtbEffectClass.CATASTROPHIC));
        assertTrue(audit.events.isEmpty());
    }

    @Test
    public void nullDeclarationAndNamelessToolFailClosed() {
        VtbEffectFloor floor = new VtbEffectFloor(VtbAudit.NONE);
        assertEquals(VtbEffectClass.IRREVERSIBLE, floor.effectiveClass("", null));
        assertEquals(VtbEffectClass.IRREVERSIBLE, floor.effectiveClass("mail.send", null));
    }

    private static void assertFloor(VtbEffectClass expected, String tool) {
        assertEquals(tool, expected, VtbEffectFloor.floorFor(tool));
    }
}
