package com.vos.actuator;

import android.content.Context;
import android.os.IBinder;
import android.os.Looper;
import com.vos.ipc.AgentMsg;
import com.vos.ipc.AgentMsgWire;
import com.vos.ipc.AgentTeamBus;
import com.vos.ipc.IVosSession;
import com.vos.ipc.Ipc;
import com.vos.ipc.PeerLink;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * The actuator's cross-UID link to {@code SessionService.sendAgentMsg} (protocol v8, §3.4, §3.7).
 * Uses {@link PeerLink} for signature/protocol handshake and death watch (§5.3), enforces
 * actuator → session UID direction and zero-egress before sending, and authenticates any returned
 * reply through {@link AgentMsgWire#parseResponse(String, AgentMsg)}.
 */
final class SessionAgentLink {
    private static final long BIND_TIMEOUT_SECONDS = 2L;

    private final PeerLink link;
    private final Queue<CompletableFuture<IVosSession>> waiting = new ArrayDeque<>();
    private IVosSession session;
    private boolean bound;

    SessionAgentLink(Context context) {
        link = new PeerLink(context, Ipc.sessionIntent(), Ipc.sessionHandshake(), new PeerLink.Listener() {
            @Override
            public void onPeerUp(IBinder binder) {
                up(IVosSession.Stub.asInterface(binder));
            }

            @Override
            public void onPeerDown(String why) {
                down(why);
            }
        });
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
        String wire = msg.toJson();
        if (wire.length() > AgentMsgWire.MAX_WIRE_CHARS) {
            return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                    AgentMsgWire.VERDICT_REFUSED_WIRE, "agent message exceeds wire size cap", null);
        }
        CompletableFuture<IVosSession> ready = acquireSession();
        if (ready == null) {
            return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                    AgentMsgWire.VERDICT_REFUSED_WIRE,
                    "cannot block main thread awaiting session bind", null);
        }
        try {
            IVosSession peer = ready.get(BIND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return AgentMsgWire.parseResponse(peer.sendAgentMsg(wire), msg);
        } catch (Exception e) {
            removeWaiter(ready);
            return new AgentMsgWire.WireResponse(AgentTeamBus.Outcome.REFUSED,
                    AgentMsgWire.VERDICT_REFUSED_WIRE, "the session could not be reached", null);
        }
    }

    private synchronized void removeWaiter(CompletableFuture<IVosSession> future) {
        waiting.remove(future);
    }

    private synchronized CompletableFuture<IVosSession> acquireSession() {
        if (session != null) {
            return CompletableFuture.completedFuture(session);
        }
        // ServiceConnection.onServiceConnected delivers on the main looper; blocking it would deadlock.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return null;
        }
        CompletableFuture<IVosSession> future = new CompletableFuture<>();
        if (!bound) {
            String bindErr = SessionBind.start(link);
            if (bindErr != null) {
                future.completeExceptionally(new IllegalStateException(bindErr));
                return future;
            }
            bound = true;
        }
        waiting.add(future);
        return future;
    }

    private synchronized void up(IVosSession s) {
        session = s;
        for (CompletableFuture<IVosSession> f; (f = waiting.poll()) != null; ) {
            f.complete(s);
        }
    }

    private synchronized void down(String why) {
        session = null;
        IllegalStateException err = new IllegalStateException(why == null ? "session down" : why);
        for (CompletableFuture<IVosSession> f; (f = waiting.poll()) != null; ) {
            f.completeExceptionally(err);
        }
        if (bound) {
            bound = false;
            link.unbind();
        }
    }
}
