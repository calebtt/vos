package com.vos.actuator.files;

import com.vos.actuator.FastTools;
import com.vos.actuator.trust.DeferQueue;
import com.vos.actuator.trust.OriginGate;
import com.vos.actuator.trust.OwnerPresence;
import com.vos.actuator.trust.TrustedPath;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Shared fixture: a granted storage tree plus a real TrustedPath wired to {@link FileOps#dispatcher()}. */
public final class FileTestRig {
    public static final int SESSION_UID = 10250;
    public static final ZoneId ZONE = ZoneId.of("UTC");
    public static final long NOW = Instant.parse("2026-11-28T15:00:00Z").toEpochMilli();
    public static final long DAY = 86_400_000L;

    /** How the owner responds during the spoken trusted path. */
    public enum Owner { CONFIRM, SPEAKS_OVER_TO_CANCEL, PAUSES_DURING_GUARD, SAYS_YES, SILENT_ON_CATASTROPHIC }

    public final List<Map<String, Object>> audits = new ArrayList<>();
    public final AtomicLong uptime = new AtomicLong(5_000L);
    public final AtomicBoolean auditWritable = new AtomicBoolean(true);
    public final AtomicReference<Owner> owner = new AtomicReference<>(Owner.CONFIRM);
    public final AtomicReference<String> spoken = new AtomicReference<>();
    /** Runs while the house voice is speaking the announcement (simulates concurrent changes). */
    public final AtomicReference<Runnable> duringAnnouncement = new AtomicReference<>();
    public final Path base;
    public final Path downloads;
    public final Path pictures;
    public final Path outside;
    public final StorageScope scope = new StorageScope();
    public final FileCatalog catalog;
    public final FileOps ops;
    public final OriginGate origin;
    public final OwnerPresence presence;
    public final DeferQueue defer;
    public final TrustedPath trustedPath;
    public final AtomicInteger shares = new AtomicInteger();
    public final AtomicInteger deletes = new AtomicInteger();
    public final AtomicReference<String> sharedMime = new AtomicReference<>();
    public final AtomicReference<String> sharedTarget = new AtomicReference<>();
    public final AtomicReference<Path> sharedPath = new AtomicReference<>();

    public FileTestRig(boolean ownerPresent) throws IOException {
        base = Files.createTempDirectory("vos-files-").toRealPath();
        downloads = Files.createDirectories(base.resolve("storage/Download"));
        pictures = Files.createDirectories(base.resolve("storage/Pictures"));
        outside = Files.createDirectories(base.resolve("private"));
        scope.grant("downloads", "Downloads", downloads);
        scope.grant("pictures", "Pictures", pictures);
        FastTools.AuditGate gate = auditWritable::get;
        catalog = new FileCatalog(scope, audits::add);
        ops = new FileOps(scope, gate, audits::add);
        origin = new OriginGate(audits::add);
        presence = new OwnerPresence(uptime::get, audits::add);
        if (ownerPresent) {
            presence.pinPhysicalPanel(5, "fts_panel");
            presence.onHumanUnlock();
            presence.onTouchEvent(5, "fts_panel", false, "a11y");
        }
        defer = new DeferQueue(uptime::get, audits::add);
        trustedPath = new TrustedPath(
                origin, presence, defer, gate, audits::add,
                (text, mon) -> {
                    spoken.set(text);
                    Runnable hook = duringAnnouncement.get();
                    if (hook != null) {
                        hook.run();
                    }
                    return owner.get() == Owner.SPEAKS_OVER_TO_CANCEL
                            ? TrustedPath.SpeakOutcome.INTERRUPTED_BY_SPEECH
                            : TrustedPath.SpeakOutcome.COMPLETED;
                },
                new TrustedPath.SpeechInterruptMonitor() {
                    @Override public boolean isAvailable() {
                        return true;
                    }

                    @Override public boolean awaitGuardWindowInterrupted(long durationMs) {
                        if (owner.get() == Owner.PAUSES_DURING_GUARD) {
                            origin.requestModeChange(OriginGate.AgentMode.PAUSED, false, true, "owner_pause");
                        }
                        return false;
                    }
                },
                timeoutMs -> owner.get() == Owner.SAYS_YES,
                null,
                ops.dispatcher(),
                TrustedPath.VerifiedEarcon.NOOP);
    }

    public FileOps.Caller ownerCaller(String goalId) {
        OriginGate.Turn t = origin.openOwnerTurn(
                OriginGate.TurnChannel.VOICE, false, SESSION_UID, OwnerPresence.SummonSource.PHONE_UNLOCKED, null);
        return new FileOps.Caller(t.turnId(), SESSION_UID, goalId);
    }

    public FileOps.ShareSink shareSink() {
        return (path, mime, target) -> {
            shares.incrementAndGet();
            sharedPath.set(path);
            sharedMime.set(mime);
            sharedTarget.set(target);
            return FastTools.Status.VERIFIED;
        };
    }

    public FileOps.DeleteSink deleteSink() {
        return p -> {
            deletes.incrementAndGet();
            return FileOps.DeleteSink.FILESYSTEM.delete(p);
        };
    }

    public static Path file(Path dir, String name, long modifiedMs) throws IOException {
        Path p = dir.resolve(name);
        Files.createDirectories(p.getParent());
        Files.write(p, ("content of " + name).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.setLastModifiedTime(p, FileTime.fromMillis(modifiedMs));
        return p;
    }

    public long count(String event) {
        return audits.stream().filter(m -> event.equals(m.get("event"))).count();
    }

    public Map<String, Object> last(String event) {
        Map<String, Object> found = null;
        for (Map<String, Object> m : audits) {
            if (event.equals(m.get("event"))) {
                found = m;
            }
        }
        return found;
    }
}
