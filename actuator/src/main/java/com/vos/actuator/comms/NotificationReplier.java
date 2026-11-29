package com.vos.actuator.comms;

import com.vos.actuator.FastTools;
import com.vos.actuator.trust.CanonicalArgs;
import com.vos.actuator.trust.TrustedPath;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import org.json.JSONObject;

/**
 * Rung-4 {@code comms.reply} through a notification's {@code RemoteInput} (M2-REPLY-01 #157, S-18
 * #28): "Reply to Sam: on my way".
 *
 * <p>Flow (every step fails closed):
 * <ol>
 *   <li>Resolve the sender against active notifications that carry a {@code RemoteInput}. 0 matches
 *       or more than one distinct (sender, app) pair returns {@link TrustedPath.Status#FAILED} with
 *       the candidates and acts on nothing.</li>
 *   <li>Freeze the resolved args ({@code recipient_name}, {@code app_package}, {@code body}) and
 *       run them through {@link TrustedPath#execute}: origin gate, announcement, guard window,
 *       presence and the hash-bound dispatch audit line. This class never fires a reply on any
 *       other path.</li>
 *   <li>{@link #dispatcher()} (wired as the {@code TrustedPath}'s dispatcher) re-resolves the
 *       notification strictly from the frozen canonical args, fires the {@code RemoteInput}, then
 *       polls {@link NotificationPlatform#findNotificationByKey} for up to
 *       {@link #DEFAULT_ORACLE_TIMEOUT_MS}. It reports {@link FastTools.Status#VERIFIED} only when
 *       the notification visibly reflects the reply (the reply body appears one more time in the
 *       MessagingStyle history, or the notification re-posted with the reply in its text) or the
 *       messaging app removed the notification after the reply. Otherwise
 *       {@link FastTools.Status#UNVERIFIED} (P3: oracle over confession).</li>
 * </ol>
 *
 * <p>Audit lines never hold the reply body or notification content; the body appears only in the
 * {@code TrustedPath}'s own announcement line, by design of §5.5.
 */
public final class NotificationReplier {
    public static final String TOOL = "comms.reply";
    public static final long DEFAULT_ORACLE_TIMEOUT_MS = 2_000L;
    public static final long DEFAULT_POLL_INTERVAL_MS = 100L;
    /** Bodies longer than the announcement's spoken bound are refused, never sent unannounced. */
    public static final int MAX_BODY_CHARS = CanonicalArgs.MAX_PAYLOAD_SPEAK_CHARS;

    static final String ARG_RECIPIENT = "recipient_name";
    static final String ARG_PACKAGE = "app_package";
    static final String ARG_BODY = "body";

    /** A candidate surfaced on ambiguity: display name and app only, never content. */
    public record Candidate(String sender, String appLabel, String pkg) { }

    public record ReplyResult(
            TrustedPath.Status status,
            String detail,
            List<Candidate> candidates,
            TrustedPath.Outcome trustedPathOutcome) { }

    private final NotificationPlatform platform;
    private final FastTools.AuditGate auditGate;
    private final Consumer<Map<String, Object>> audit;
    private final long oracleTimeoutMs;
    private final long pollIntervalMs;

    public NotificationReplier(
            NotificationPlatform platform,
            FastTools.AuditGate auditGate,
            Consumer<Map<String, Object>> audit) {
        this(platform, auditGate, audit, DEFAULT_ORACLE_TIMEOUT_MS, DEFAULT_POLL_INTERVAL_MS);
    }

    public NotificationReplier(
            NotificationPlatform platform,
            FastTools.AuditGate auditGate,
            Consumer<Map<String, Object>> audit,
            long oracleTimeoutMs,
            long pollIntervalMs) {
        this.platform = Objects.requireNonNull(platform, "platform");
        this.auditGate = Objects.requireNonNull(auditGate, "auditGate");
        this.audit = Objects.requireNonNull(audit, "audit");
        if (oracleTimeoutMs <= 0 || pollIntervalMs <= 0) {
            throw new IllegalArgumentException("oracle timeout and poll interval must be positive");
        }
        this.oracleTimeoutMs = oracleTimeoutMs;
        this.pollIntervalMs = pollIntervalMs;
    }

    /**
     * The {@link TrustedPath.Dispatcher} that performs {@code comms.reply}. Wire it into the
     * actuator's {@code TrustedPath}; it refuses any other tool.
     */
    public TrustedPath.Dispatcher dispatcher() {
        return this::dispatchFrozen;
    }

    /** Resolves {@code senderQuery}, then routes the reply through {@code trustedPath}. */
    public ReplyResult replyToSender(
            String turnId,
            int callingUid,
            String senderQuery,
            String replyBody,
            TrustedPath trustedPath) {
        if (trustedPath == null) {
            return refuse(turnId, "trusted_path_missing", "no trusted path (fail closed)", List.of());
        }
        if (!auditGate.writable()) {
            return new ReplyResult(TrustedPath.Status.FAILED, "audit log cannot be written (fail closed)",
                    List.of(), null);
        }
        String query = normalizeName(senderQuery);
        if (query.isEmpty()) {
            return refuse(turnId, "empty_sender", "no sender given", List.of());
        }
        if (replyBody == null || replyBody.isBlank()) {
            return refuse(turnId, "empty_body", "no reply body given", List.of());
        }
        if (replyBody.length() > MAX_BODY_CHARS) {
            return refuse(turnId, "body_too_long", "reply body exceeds " + MAX_BODY_CHARS + " characters", List.of());
        }
        List<NotificationSnapshot> active = platform.listActiveNotifications();
        if (active == null) {
            return refuse(turnId, "listener_unavailable", "notification listener unavailable", List.of());
        }

        List<NotificationSnapshot> matches = matchSender(active, query);
        if (matches.isEmpty()) {
            return refuse(turnId, "no_match", "no reply-capable notification from that sender", List.of());
        }
        List<Candidate> distinct = distinctCandidates(matches);
        if (distinct.size() > 1) {
            return refuse(turnId, "ambiguous_sender", "more than one sender matches; ask which one", distinct);
        }
        NotificationSnapshot target = mostRecent(matches);

        JSONObject args = new JSONObject();
        try {
            args.put(ARG_RECIPIENT, displayName(target));
            args.put(ARG_PACKAGE, target.pkg());
            args.put(ARG_BODY, replyBody);
        } catch (Exception e) {
            return refuse(turnId, "args_error", "could not build reply args", List.of());
        }

        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "comms.reply.resolved");
        line.put("turn_id", turnId == null ? "" : turnId);
        line.put("match_count", matches.size());
        audit.accept(line);

        TrustedPath.Outcome out = trustedPath.execute(turnId, callingUid, TOOL, args, false, false, false, false);
        return new ReplyResult(out.status(), out.detail(), List.of(), out);
    }

    private FastTools.Status dispatchFrozen(CanonicalArgs.FrozenAct frozen) {
        if (frozen == null || !TOOL.equals(frozen.toolName())) {
            auditDispatch("wrong_tool", 0);
            return FastTools.Status.FAILED;
        }
        if (!auditGate.writable()) {
            return FastTools.Status.FAILED;
        }
        String recipient;
        String pkg;
        String body;
        try {
            JSONObject args = new JSONObject(frozen.canonicalArgsJson());
            recipient = args.optString(ARG_RECIPIENT, "");
            pkg = args.optString(ARG_PACKAGE, "");
            body = args.optString(ARG_BODY, "");
        } catch (Exception e) {
            auditDispatch("bad_frozen_args", 0);
            return FastTools.Status.FAILED;
        }
        if (recipient.isBlank() || pkg.isBlank() || body.isBlank()) {
            auditDispatch("incomplete_frozen_args", 0);
            return FastTools.Status.FAILED;
        }

        // Re-resolve strictly from the frozen, announced args (also covers deferred replays): the
        // exact display name in the exact package, still reply-capable.
        List<NotificationSnapshot> active = platform.listActiveNotifications();
        if (active == null) {
            auditDispatch("listener_unavailable", 0);
            return FastTools.Status.FAILED;
        }
        String wanted = normalizeName(recipient);
        List<NotificationSnapshot> exact = new ArrayList<>();
        for (NotificationSnapshot s : active) {
            if (s != null && s.canDirectReply() && pkg.equals(s.pkg())
                    && normalizeName(displayName(s)).equals(wanted)) {
                exact.add(s);
            }
        }
        if (exact.isEmpty()) {
            auditDispatch("target_gone_before_dispatch", 0);
            return FastTools.Status.FAILED;
        }
        NotificationSnapshot target = mostRecent(exact);

        if (!platform.sendRemoteInputReply(target.key(), target.remoteInputResultKey(), body)) {
            auditDispatch("remote_input_send_failed", 0);
            return FastTools.Status.FAILED;
        }

        String wantBody = normalizeText(body);
        int baselineCount = countReflections(target.messagingStyleHistory(), wantBody);
        long waited = 0L;
        int polls = 0;
        while (true) {
            NotificationSnapshot now = platform.findNotificationByKey(target.key());
            polls++;
            if (now == null) {
                auditDispatch("verified_dismissed_after_reply", polls);
                return FastTools.Status.VERIFIED;
            }
            if (countReflections(now.messagingStyleHistory(), wantBody) > baselineCount) {
                auditDispatch("verified_history_updated", polls);
                return FastTools.Status.VERIFIED;
            }
            if (now.postedAtMs() > target.postedAtMs() && normalizeText(now.text()).contains(wantBody)
                    && !normalizeText(target.text()).contains(wantBody)) {
                auditDispatch("verified_reposted_with_reply", polls);
                return FastTools.Status.VERIFIED;
            }
            if (waited >= oracleTimeoutMs) {
                break;
            }
            long step = Math.min(pollIntervalMs, oracleTimeoutMs - waited);
            platform.sleep(step);
            waited += step;
        }
        auditDispatch("unverified_no_notification_update", polls);
        return FastTools.Status.UNVERIFIED;
    }

    /** Exact (normalized) display-name matches first; otherwise whole-word prefix matches ("Sam" -> "Sam Lee"). */
    static List<NotificationSnapshot> matchSender(List<NotificationSnapshot> active, String query) {
        List<NotificationSnapshot> exact = new ArrayList<>();
        List<NotificationSnapshot> prefix = new ArrayList<>();
        for (NotificationSnapshot s : active) {
            if (s == null || !s.canDirectReply()) {
                continue;
            }
            String name = normalizeName(displayName(s));
            if (name.isEmpty()) {
                continue;
            }
            if (name.equals(query)) {
                exact.add(s);
            } else if (name.startsWith(query + " ")) {
                prefix.add(s);
            }
        }
        return exact.isEmpty() ? prefix : exact;
    }

    private static List<Candidate> distinctCandidates(List<NotificationSnapshot> matches) {
        Map<String, Candidate> byKey = new LinkedHashMap<>();
        for (NotificationSnapshot s : matches) {
            String k = normalizeName(displayName(s)) + "\u0000" + s.pkg();
            byKey.putIfAbsent(k, new Candidate(
                    NotificationReader.neutralize(displayName(s), NotificationReader.MAX_LABEL_CHARS),
                    NotificationReader.neutralize(s.appLabel(), NotificationReader.MAX_LABEL_CHARS),
                    NotificationReader.safePackage(s.pkg())));
        }
        return Collections.unmodifiableList(new ArrayList<>(byKey.values()));
    }

    private static NotificationSnapshot mostRecent(List<NotificationSnapshot> list) {
        NotificationSnapshot best = list.get(0);
        for (NotificationSnapshot s : list) {
            if (s.postedAtMs() > best.postedAtMs()) {
                best = s;
            }
        }
        return best;
    }

    private static String displayName(NotificationSnapshot s) {
        if (s.sender() != null && !s.sender().isBlank()) {
            return s.sender();
        }
        return s.title() == null ? "" : s.title();
    }

    private static int countReflections(List<String> history, String wantBody) {
        int n = 0;
        for (String m : history) {
            String t = normalizeText(m);
            if (t.equals(wantBody) || t.endsWith(": " + wantBody)) {
                n++;
            }
        }
        return n;
    }

    static String normalizeName(String s) {
        return normalizeText(s).toLowerCase(Locale.ROOT);
    }

    private static String normalizeText(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder b = new StringBuilder(s.length());
        boolean pending = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c) || Character.isSpaceChar(c)
                    || Character.getType(c) == Character.FORMAT) {
                pending = b.length() > 0;
                continue;
            }
            if (pending) {
                b.append(' ');
                pending = false;
            }
            b.append(c);
        }
        return b.toString();
    }

    private ReplyResult refuse(String turnId, String reason, String detail, List<Candidate> candidates) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "comms.reply.refused");
        line.put("turn_id", turnId == null ? "" : turnId);
        line.put("reason", reason);
        line.put("candidate_count", candidates.size());
        audit.accept(line);
        return new ReplyResult(TrustedPath.Status.FAILED, detail, candidates, null);
    }

    private void auditDispatch(String outcome, int polls) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("event", "comms.reply.oracle");
        line.put("outcome", outcome);
        line.put("polls", polls);
        audit.accept(line);
    }
}
