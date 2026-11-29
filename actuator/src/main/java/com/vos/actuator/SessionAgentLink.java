package com.vos.actuator;

import android.content.Context;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import com.vos.ipc.AgentMsg;
import com.vos.ipc.AgentMsgWire;
import com.vos.ipc.AgentTeamBus;
import com.vos.ipc.IVosSession;
import com.vos.ipc.Ipc;
import com.vos.ipc.PeerLink;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * The actuator's cross-UID link to {@code SessionService.sendAgentMsg} (protocol v8, §3.4, §3.7).
 * Uses {@link PeerLink} for signature/protocol handshake and death watch (§5.3), enforces
 * actuator → session UID direction and zero-egress before sending, refuses synchronous Binder calls
 * on the main looper (both cold and hot), invokes bind/unbind strictly outside its monitor, and
 * authenticates any returned reply through {@link AgentMsgWire#parseResponse(String, AgentMsg)}.
 */
final class SessionAgentLink {
    private static final long DEFAULT_BIND_TIMEOUT_MS = 2_000L;

    /** Minimal transport seam so lifecycle edge cases can be verified cleanly on the JVM. */
    interface Backend {
        /** Starts binding; returns null on bind attempt started, else failure description. */
        String bind();

        void unbind();

        boolean isMainLooper();
    }

    /** Minimal RPC seam for sending a raw JSON envelope to a connected session peer. */
    interface Peer {
        String sendAgentMsg(String msgJson) throws RemoteException;
    }

    private final Backend backend;
    private final long bindTimeoutMs;
    private final Queue<CompletableFuture<Peer>> waiting = new ArrayDeque<>();
    private Peer session;
    private boolean binding;
    private int generation;

    SessionAgentLink(Context context) {
        this.bindTimeoutMs = DEFAULT_BIND_TIMEOUT_MS;
        PeerLink link = new PeerLink(context, Ipc.sessionIntent(), Ipc.sessionHandshake(), new PeerLink.Listener() {
            @Override
            public void onPeerUp(IBinder binder) {
                IVosSession iface = IVosSession.Stub.asInterface(binder);
                onConnected(iface::sendAgentMsg);
            }

            @Override
            public void onPeerDown(String why) {
                onDisconnected(why);
            }
        });
        this.backend = new Backend() {
            @Override
            public String bind() {
                return SessionBind.start(link);
            }

            @Override
            public void unbind() {
                link.unbind();
            }

            @Override
            public boolean isMainLooper() {
                return Looper.myLooper() == Looper.getMainLooper();
            }
        };
    }

    /** Package-private test constructor with injectable backend and timeout. */
    SessionAgentLink(Backend backend, long bindTimeoutMs) {
        this.backend = backend;
        this.bindTimeoutMs = bindTimeoutMs;
    }

    /** Sends one validated cross-UID actuator → session {@link AgentMsg} over protocol v8 Binder. */
    AgentMsgWire.WireResponse sendAgentMsg(AgentMsg msg) {
        if (msg == null || msg.from == null || msg.to == null || !msg.from.actuator || msg.to.actuator) {
            return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                    AgentMsgWire.VERDICT_REFUSED_UID_SPOOF,
                    "must send from an actuator role to a session role", null);
        }
        String bad = msg.check();
        if (bad != null) {
            return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                    AgentTeamBus.VERDICT_REFUSED, bad, null);
        }
        if (AgentTeamBus.attemptsEgress(msg.payload)) {
            return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                    AgentTeamBus.VERDICT_ACTUATOR_EGRESS,
                    "an actuator role never reaches a cloud backend or egress", null);
        }
        if (backend.isMainLooper()) {
            return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                    AgentMsgWire.VERDICT_REFUSED_WIRE,
                    "cannot run synchronous cross-UID send on main looper", null);
        }
        String wire = msg.toJson();
        if (wire.length() > AgentMsgWire.MAX_WIRE_CHARS) {
            return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                    AgentMsgWire.VERDICT_REFUSED_WIRE, "agent message exceeds wire size cap", null);
        }
        CompletableFuture<Peer> ready = acquireSession();
        try {
            Peer peer = ready.get(bindTimeoutMs, TimeUnit.MILLISECONDS);
            return AgentMsgWire.parseResponse(peer.sendAgentMsg(wire), msg);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            onWaitFailed(ready);
            return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                    AgentMsgWire.VERDICT_REFUSED_WIRE, "the session could not be reached", null);
        } catch (Exception e) {
            onWaitFailed(ready);
            return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                    AgentMsgWire.VERDICT_REFUSED_WIRE, "the session could not be reached", null);
        }
    }

    /**
     * Enqueues the waiter BEFORE initiating {@code backend.bind()} outside this monitor so inline
     * {@link #onConnected} / {@link #onDisconnected} callbacks see the queued waiter and never
     * deadlock or invert locks with {@link PeerLink}.
     */
    private CompletableFuture<Peer> acquireSession() {
        CompletableFuture<Peer> future;
        boolean needBind;
        int bindGen;
        synchronized (this) {
            if (session != null) {
                return CompletableFuture.completedFuture(session);
            }
            future = new CompletableFuture<>();
            waiting.add(future);
            needBind = !binding;
            if (needBind) {
                binding = true;
            }
            bindGen = generation;
        }
        if (needBind) {
            String bindErr;
            try {
                bindErr = backend.bind();
            } catch (RuntimeException e) {
                bindErr = e.getClass().getSimpleName();
            }
            if (bindErr != null) {
                List<CompletableFuture<Peer>> toFail = new ArrayList<>();
                synchronized (this) {
                    if (generation == bindGen && session == null) {
                        binding = false;
                        generation++;
                        drainInto(toFail);
                    }
                }
                IllegalStateException err = new IllegalStateException(bindErr);
                for (CompletableFuture<Peer> f : toFail) {
                    f.completeExceptionally(err);
                }
            }
        }
        return future;
    }

    private void onWaitFailed(CompletableFuture<Peer> future) {
        boolean shouldUnbind = false;
        synchronized (this) {
            waiting.remove(future);
            if (session == null && binding && waiting.isEmpty()) {
                binding = false;
                generation++;
                shouldUnbind = true;
            }
        }
        if (shouldUnbind) {
            safeUnbind();
        }
    }

    void onConnected(Peer peer) {
        List<CompletableFuture<Peer>> toComplete = new ArrayList<>();
        synchronized (this) {
            session = peer;
            binding = true;
            drainInto(toComplete);
        }
        for (CompletableFuture<Peer> f : toComplete) {
            f.complete(peer);
        }
    }

    void onDisconnected(String why) {
        List<CompletableFuture<Peer>> toFail = new ArrayList<>();
        boolean shouldUnbind;
        synchronized (this) {
            session = null;
            shouldUnbind = binding;
            binding = false;
            generation++;
            drainInto(toFail);
        }
        IllegalStateException err = new IllegalStateException(why == null ? "session down" : why);
        for (CompletableFuture<Peer> f : toFail) {
            f.completeExceptionally(err);
        }
        if (shouldUnbind) {
            safeUnbind();
        }
    }

    private void drainInto(List<CompletableFuture<Peer>> out) {
        for (CompletableFuture<Peer> f; (f = waiting.poll()) != null; ) {
            out.add(f);
        }
    }

    private void safeUnbind() {
        try {
            backend.unbind();
        } catch (RuntimeException ignored) {
            // PeerLink.unbind() is idempotent; never let teardown crash callers.
        }
    }
}
