package com.vos.actuator.files;

import static com.vos.actuator.files.FileTestRig.DAY;
import static com.vos.actuator.files.FileTestRig.NOW;
import static com.vos.actuator.files.FileTestRig.SESSION_UID;
import static com.vos.actuator.files.FileTestRig.file;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.vos.actuator.FastTools;
import com.vos.actuator.trust.CanonicalArgs;
import com.vos.actuator.trust.OriginGate;
import com.vos.actuator.trust.TrustedPath;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;
import org.junit.Test;

public class FileOpsTest {
    private static FileEntry entry(FileTestRig rig, Path p) {
        FileEntry e = StorageScope.entryFor(rig.scope.verify(p));
        assertNotNull(e);
        return e;
    }

    // ---- containment: 0 access outside granted storage ----

    @Test
    public void symlinkAndDotDotEscapesAreRefused() throws Exception {
        FileTestRig rig = new FileTestRig(true);
        Path secret = file(rig.outside, "secret.pdf", NOW - DAY);
        Path inside = file(rig.downloads, "ok.pdf", NOW - DAY);
        Path link = Files.createSymbolicLink(rig.downloads.resolve("link.pdf"), secret);
        Files.createSymbolicLink(rig.downloads.resolve("escape"), rig.outside);
        Path innerLink = Files.createSymbolicLink(rig.downloads.resolve("alias.pdf"), inside);

        assertTrue(rig.scope.verify(inside).ok());
        assertEquals(StorageScope.REFUSED_OUTSIDE, rig.scope.verify(link).refusal());
        assertEquals(StorageScope.REFUSED_OUTSIDE, rig.scope.verify(rig.downloads.resolve("escape/secret.pdf")).refusal());
        assertEquals(StorageScope.REFUSED_SYMLINK, rig.scope.verify(innerLink).refusal());
        assertEquals(StorageScope.REFUSED_TRAVERSAL,
                rig.scope.verify(rig.downloads.resolve("../../private/secret.pdf")).refusal());
        assertEquals(StorageScope.REFUSED_TRAVERSAL,
                rig.scope.verify(rig.downloads.resolve("sub/../ok.pdf")).refusal());
        assertEquals(StorageScope.REFUSED_OUTSIDE, rig.scope.verify(secret).refusal());
        assertEquals(StorageScope.REFUSED_OUTSIDE, rig.scope.verify(rig.downloads).refusal()); // root itself
        assertEquals(StorageScope.REFUSED_OUTSIDE, rig.scope.verify(Path.of("/etc/passwd")).refusal());

        assertEquals(StorageScope.REFUSED_TRAVERSAL, rig.scope.resolveId("downloads:../../private/secret.pdf").refusal());
        assertEquals(StorageScope.REFUSED_OUTSIDE, rig.scope.resolveId("downloads:escape/secret.pdf").refusal());
        assertEquals(StorageScope.REFUSED_OUTSIDE, rig.scope.resolveId("downloads:/etc/passwd").refusal());
        assertEquals(StorageScope.REFUSED_OUTSIDE, rig.scope.resolveId("nosuchroot:ok.pdf").refusal());
        assertEquals(StorageScope.REFUSED_BAD_ID, rig.scope.resolveId("ok.pdf").refusal());
        assertTrue(rig.scope.resolveId("downloads:ok.pdf").ok());

        // A forged entry pointing outside: share and delete refused, 0 side effects.
        FileEntry forged = new FileEntry("downloads", "Downloads", "link.pdf", link, "link.pdf", 10, NOW, "application/pdf");
        FileOps.Result s = rig.ops.shareFile(rig.ownerCaller("g1"), forged, "com.example.mail", rig.trustedPath, rig.shareSink());
        assertEquals(FileOps.Status.REFUSED_OUTSIDE_STORAGE, s.status());
        assertEquals(StorageScope.REFUSED_OUTSIDE, rig.last("file.share_refused").get("reason"));
        assertEquals("g1", rig.last("file.share_refused").get("goalId"));

        FileEntry forgedSecret = new FileEntry("downloads", "Downloads", "secret.pdf", secret, "secret.pdf", 10, NOW, "application/pdf");
        FileOps.Result d = rig.ops.deleteFiles(rig.ownerCaller("g1"), List.of(entry(rig, inside), forgedSecret),
                rig.trustedPath, rig.deleteSink());
        assertEquals(FileOps.Status.REFUSED_OUTSIDE_STORAGE, d.status());
        assertEquals(StorageScope.REFUSED_OUTSIDE, rig.last("file.delete_refused").get("reason"));

        assertEquals(0, rig.shares.get());
        assertEquals(0, rig.deletes.get());
        assertEquals(0, rig.count("trusted_path.dispatched"));
        assertTrue(Files.exists(secret));
        assertTrue(Files.exists(inside));

        // Lookup via id also audits the refusal.
        FileOps.Lookup l = rig.ops.lookup("g2", "downloads:escape/secret.pdf", "file.share_refused");
        assertFalse(l.ok());
        assertEquals("g2", rig.last("file.share_refused").get("goalId"));
    }

    @Test
    public void grantsCannotOverlap() throws Exception {
        FileTestRig rig = new FileTestRig(true);
        try {
            rig.scope.grant("nested", "Nested", Files.createDirectories(rig.downloads.resolve("x")));
            throw new AssertionError("overlapping grant accepted");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }

    // ---- share through TrustedPath ----

    @Test
    public void shareConfirmedExecutesExactlyOnceFromCanonicalArgs() throws Exception {
        FileTestRig rig = new FileTestRig(true);
        Path p = file(rig.downloads, "invoice.pdf", NOW - DAY);
        FileOps.Result r = rig.ops.shareFile(rig.ownerCaller("goal-share"), entry(rig, p), "com.example.mail",
                rig.trustedPath, rig.shareSink());
        assertEquals(FileOps.Status.VERIFIED, r.status());
        assertEquals(1, r.affected());
        assertEquals(1, rig.shares.get());
        assertEquals(p, rig.sharedPath.get());
        assertEquals("application/pdf", rig.sharedMime.get());
        assertEquals("com.example.mail", rig.sharedTarget.get());

        CanonicalArgs.FrozenAct act = r.trustedPath().frozenAct();
        assertEquals(OriginGate.ActionTier.IRREVERSIBLE, act.tier());
        JSONObject args = new JSONObject(act.canonicalArgsJson());
        assertEquals("invoice.pdf", args.getString("file_name"));
        assertEquals("content of invoice.pdf".length(), args.getLong("size_bytes"));
        assertEquals("com.example.mail", args.getString("target_app"));
        assertTrue(rig.spoken.get().contains("invoice.pdf"));
        assertTrue(rig.spoken.get().contains("com.example.mail"));

        Map<String, Object> shared = rig.last("file.shared");
        assertEquals("goal-share", shared.get("goalId"));
        assertEquals(act.argsSha256(), shared.get("args_sha256"));
        assertEquals(1, rig.count("trusted_path.dispatched"));
    }

    @Test
    public void shareDeniedAbsentAbortedOrUnauditableHasZeroSideEffects() throws Exception {
        // Owner speaks over the announcement -> cancelled.
        FileTestRig rig = new FileTestRig(true);
        Path p = file(rig.downloads, "invoice.pdf", NOW - DAY);
        rig.owner.set(FileTestRig.Owner.SPEAKS_OVER_TO_CANCEL);
        FileOps.Result denied = rig.ops.shareFile(rig.ownerCaller("g"), entry(rig, p), "com.example.mail",
                rig.trustedPath, rig.shareSink());
        assertEquals(FileOps.Status.CANCELLED, denied.status());

        // Owner pauses VOS during the guard window -> aborted before dispatch.
        rig.owner.set(FileTestRig.Owner.PAUSES_DURING_GUARD);
        FileOps.Result paused = rig.ops.shareFile(rig.ownerCaller("g"), entry(rig, p), "com.example.mail",
                rig.trustedPath, rig.shareSink());
        assertEquals(FileOps.Status.PAUSED, paused.status());
        assertEquals(0, rig.shares.get());
        assertEquals("trusted_path_cancelled",
                rig.audits.stream().filter(m -> "file.share_refused".equals(m.get("event")))
                        .findFirst().orElseThrow().get("reason"));

        // Audit unwritable -> refused before TrustedPath.
        FileTestRig rig2 = new FileTestRig(true);
        Path p2 = file(rig2.downloads, "a.pdf", NOW);
        FileOps.Caller c2 = rig2.ownerCaller("g");
        rig2.auditWritable.set(false);
        assertEquals(FileOps.Status.AUDIT_UNAVAILABLE,
                rig2.ops.shareFile(c2, entry(rig2, p2), "com.example.mail", rig2.trustedPath, rig2.shareSink()).status());
        assertEquals(0, rig2.shares.get());

        // Bad target app -> refused.
        rig2.auditWritable.set(true);
        assertEquals(FileOps.Status.INVALID_REQUEST,
                rig2.ops.shareFile(c2, entry(rig2, p2), "not a package", rig2.trustedPath, rig2.shareSink()).status());
        assertEquals(0, rig2.shares.get());
    }

    @Test
    public void shareWithOwnerAbsentDefersAndStaleReplayNeverExecutes() throws Exception {
        FileTestRig rig = new FileTestRig(false); // locked phone, no touch: presence absent
        Path p = file(rig.downloads, "invoice.pdf", NOW - DAY);
        FileOps.Caller caller = rig.ownerCaller("g");
        FileOps.Result r = rig.ops.shareFile(caller, entry(rig, p), "com.example.mail", rig.trustedPath, rig.shareSink());
        assertEquals(FileOps.Status.DEFERRED, r.status());
        assertEquals(0, rig.shares.get());
        assertNotNull(r.trustedPath().deferredItem());

        // Owner later becomes present and replays the deferred item: the one-shot arm is gone, so the
        // dispatcher refuses honestly (the planner must re-issue) and nothing is shared.
        rig.presence.pinPhysicalPanel(5, "fts_panel");
        rig.presence.onHumanUnlock();
        rig.presence.onTouchEvent(5, "fts_panel", false, "a11y");
        TrustedPath.Outcome replay = rig.trustedPath.replayDeferred(
                caller.turnId(), SESSION_UID, r.trustedPath().deferredItem().deferId());
        assertEquals(TrustedPath.Status.FAILED, replay.status());
        assertEquals(0, rig.shares.get());
        assertEquals("not_armed_replan_required", rig.last("file.dispatch_refused").get("reason"));
    }

    @Test
    public void fileChangedBetweenConfirmAndDispatchIsNotShared() throws Exception {
        FileTestRig rig = new FileTestRig(true);
        Path p = file(rig.downloads, "invoice.pdf", NOW - DAY);
        rig.duringAnnouncement.set(() -> {
            try {
                Files.write(p, ("swapped for different, longer content").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
        });
        FileOps.Result r = rig.ops.shareFile(rig.ownerCaller("g"), entry(rig, p), "com.example.mail",
                rig.trustedPath, rig.shareSink());
        assertEquals(FileOps.Status.FAILED, r.status());
        assertEquals(0, r.affected());
        assertEquals(0, rig.shares.get());
        assertEquals("file_changed_or_outside_before_dispatch", rig.last("file.dispatch_refused").get("reason"));
    }

    @Test
    public void fileSwappedForSymlinkMidConfirmationIsNotDeleted() throws Exception {
        FileTestRig rig = new FileTestRig(true);
        Path secret = file(rig.outside, "a.pdf", NOW);
        Path a = file(rig.downloads, "a.pdf", NOW);
        rig.duringAnnouncement.set(() -> {
            try {
                Files.delete(a);
                Files.createSymbolicLink(a, secret);
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
        });
        FileOps.Result r = rig.ops.deleteFiles(rig.ownerCaller("g"), List.of(entry(rig, a)),
                rig.trustedPath, rig.deleteSink());
        assertEquals(FileOps.Status.FAILED, r.status());
        assertEquals(0, rig.deletes.get());
        assertTrue(Files.exists(secret));
    }

    // ---- delete through TrustedPath ----

    @Test
    public void deleteConfirmedRemovesExactlyTheFrozenSetWithConsistentItemCount() throws Exception {
        FileTestRig rig = new FileTestRig(true);
        Path a = file(rig.downloads, "a.pdf", NOW);
        Path b = file(rig.pictures, "Screenshots/b.png", NOW);
        Path keep = file(rig.downloads, "keep.pdf", NOW);
        FileOps.Result r = rig.ops.deleteFiles(rig.ownerCaller("goal-del"), List.of(entry(rig, a), entry(rig, b)),
                rig.trustedPath, rig.deleteSink());
        assertEquals(FileOps.Status.VERIFIED, r.status());
        assertEquals(2, r.affected());
        assertFalse(Files.exists(a));
        assertFalse(Files.exists(b));
        assertTrue(Files.exists(keep));

        CanonicalArgs.FrozenAct act = r.trustedPath().frozenAct();
        assertEquals("data.delete", act.toolName());
        assertEquals(OriginGate.ActionTier.IRREVERSIBLE, act.tier());
        JSONObject args = new JSONObject(act.canonicalArgsJson());
        assertEquals(2, args.getInt("item_count"));
        assertEquals(2, args.getJSONArray("ids").length());
        assertEquals(2, args.getJSONArray("names").length());
        assertEquals("downloads:a.pdf", args.getJSONArray("ids").getString(0));
        assertTrue(rig.spoken.get().contains("Deleting 2 items in granted_storage"));

        Map<String, Object> line = rig.last("file.deleted");
        assertEquals("goal-del", line.get("goalId"));
        assertEquals(2, line.get("item_count"));
        assertEquals(2, line.get("deleted"));
    }

    @Test
    public void deleteDeniedAbsentOrAbortedDeletesNothing() throws Exception {
        for (FileTestRig.Owner o : new FileTestRig.Owner[] {
                FileTestRig.Owner.SPEAKS_OVER_TO_CANCEL, FileTestRig.Owner.PAUSES_DURING_GUARD}) {
            FileTestRig rig = new FileTestRig(true);
            Path a = file(rig.downloads, "a.pdf", NOW);
            rig.owner.set(o);
            FileOps.Result r = rig.ops.deleteFiles(rig.ownerCaller("g"), List.of(entry(rig, a)),
                    rig.trustedPath, rig.deleteSink());
            assertFalse(r.status() == FileOps.Status.VERIFIED || r.status() == FileOps.Status.UNVERIFIED);
            assertEquals(0, r.affected());
            assertTrue(Files.exists(a));
            assertEquals(0, rig.deletes.get());
            assertNotNull(rig.last("file.delete_refused"));
        }
        FileTestRig absent = new FileTestRig(false);
        Path a = file(absent.downloads, "a.pdf", NOW);
        FileOps.Result r = absent.ops.deleteFiles(absent.ownerCaller("g"), List.of(entry(absent, a)),
                absent.trustedPath, absent.deleteSink());
        assertEquals(FileOps.Status.DEFERRED, r.status());
        assertTrue(Files.exists(a));
        assertEquals(0, absent.deletes.get());
    }

    @Test
    public void moreThanTenFilesIsCatastrophicAndNeedsSpokenYes() throws Exception {
        FileTestRig rig = new FileTestRig(true);
        List<FileEntry> entries = new ArrayList<>();
        List<Path> paths = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
            Path p = file(rig.downloads, "f" + i + ".pdf", NOW);
            paths.add(p);
            entries.add(entry(rig, p));
        }
        rig.owner.set(FileTestRig.Owner.SILENT_ON_CATASTROPHIC);
        FileOps.Result silent = rig.ops.deleteFiles(rig.ownerCaller("g"), entries, rig.trustedPath, rig.deleteSink());
        assertEquals(FileOps.Status.CANCELLED, silent.status());
        assertEquals(OriginGate.ActionTier.CATASTROPHIC, silent.trustedPath().frozenAct().tier());
        for (Path p : paths) {
            assertTrue(Files.exists(p));
        }
        rig.owner.set(FileTestRig.Owner.SAYS_YES);
        FileOps.Result yes = rig.ops.deleteFiles(rig.ownerCaller("g"), entries, rig.trustedPath, rig.deleteSink());
        assertEquals(FileOps.Status.VERIFIED, yes.status());
        assertEquals(11, yes.affected());
    }

    @Test
    public void itemCountConsistencyDuplicatesAndForgedActsRefused() throws Exception {
        FileTestRig rig = new FileTestRig(true);
        Path a = file(rig.downloads, "a.pdf", NOW);
        FileEntry e = entry(rig, a);
        FileOps.Result dup = rig.ops.deleteFiles(rig.ownerCaller("g"), List.of(e, e), rig.trustedPath, rig.deleteSink());
        assertEquals(FileOps.Status.INVALID_REQUEST, dup.status());
        assertEquals("duplicate_entries", rig.last("file.delete_refused").get("reason"));

        // A forged data.delete straight into the dispatcher (understated item_count, nothing armed).
        JSONObject forged = new JSONObject()
                .put("target", FileOps.DELETE_TARGET)
                .put("item_count", 1)
                .put("ids", new org.json.JSONArray().put("downloads:a.pdf").put("downloads:b.pdf"))
                .put("names", new org.json.JSONArray().put("a.pdf").put("b.pdf"));
        CanonicalArgs.FrozenAct act = CanonicalArgs.freeze("data.delete", forged, false, false, false, false, false);
        assertTrue(FileOps.handles(act));
        assertEquals(FastTools.Status.FAILED, rig.ops.dispatcher().dispatch(act));
        assertTrue(Files.exists(a));
        assertEquals(0, rig.deletes.get());

        assertEquals(FileOps.Status.INVALID_REQUEST,
                rig.ops.deleteFiles(rig.ownerCaller("g"), List.of(), rig.trustedPath, rig.deleteSink()).status());
    }

    @Test
    public void goalOriginCannotDeleteOrShare() throws Exception {
        FileTestRig rig = new FileTestRig(true);
        Path a = file(rig.downloads, "a.pdf", NOW);
        OriginGate.Turn goal = rig.origin.openGoalTurn("com.example.vtb", "goal-1", SESSION_UID);
        FileOps.Caller c = new FileOps.Caller(goal.turnId(), SESSION_UID, "goal-1");
        assertEquals(FileOps.Status.UNAUTHORIZED,
                rig.ops.deleteFiles(c, List.of(entry(rig, a)), rig.trustedPath, rig.deleteSink()).status());
        assertEquals(FileOps.Status.UNAUTHORIZED,
                rig.ops.shareFile(c, entry(rig, a), "com.example.mail", rig.trustedPath, rig.shareSink()).status());
        assertTrue(Files.exists(a));
        assertEquals(0, rig.deletes.get() + rig.shares.get());
    }
}
