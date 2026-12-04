package com.vos.actuator.comms.resend;

/**
 * Platform seams for {@link FailedTextResendManager} ({@code docs/design/failed-text-resend.md},
 * ADR-0004). Kept pure-JVM so tests, emulator runs, and Phone B run against a fixture
 * {@code comms.send} sink while future {@code sim_phone} carrier wiring plugs into the same
 * state machine with zero external Gradle dependencies.
 */
public final class ResendPlatform {
    private ResendPlatform() { }

    public enum RowStatus {
        FAILED,
        QUEUED,
        OUTBOX,
        SENT,
        DELETED
    }

    /** Verified read-only snapshot of a {@code Telephony.Sms} provider row. */
    public record ProviderRow(
            long rowId,
            String address,
            String body,
            long dateMs,
            RowStatus status,
            boolean hasMmsAttachment) {
        public String bodySha256() {
            return ResendRecord.sha256Hex(body == null ? "" : body);
        }
    }

    /** Read-only SMS provider access (ADR-0004 #7: never mutates another app's rows). */
    public interface SmsProviderReader {
        ProviderRow readById(long rowId);

        boolean hasSentCopy(String address, String bodySha256, long minDateMs);

        /**
         * Attempts to match an untrusted "Not sent" notification to a verified SMS provider row.
         * Must return {@code null} when no verified provider row matches (e.g. RCS, Signal,
         * WhatsApp, or spoofed notifications — P4 / M2-INJ-01).
         */
        ProviderRow matchNotification(String sourceApp, String title, String text);

        SmsProviderReader EMPTY = new SmsProviderReader() {
            @Override
            public ProviderRow readById(long rowId) {
                return null;
            }

            @Override
            public boolean hasSentCopy(String address, String bodySha256, long minDateMs) {
                return false;
            }

            @Override
            public ProviderRow matchNotification(String sourceApp, String title, String text) {
                return null;
            }
        };
    }

    /** Cellular telephony service-state check (SMS requires cellular service, not Wi-Fi alone). */
    public interface ServiceStateReader {
        boolean isCellularInService();

        ServiceStateReader OUT_OF_SERVICE = () -> false;
    }

    /** Platform {@code JobScheduler} persisted job scheduling seam. */
    public interface JobSchedulerPort {
        boolean schedulePersistedJob(String resendId, long expiresAtMs);

        void cancelJob(String resendId);

        JobSchedulerPort NOOP = new JobSchedulerPort() {
            @Override
            public boolean schedulePersistedJob(String resendId, long expiresAtMs) {
                return true;
            }

            @Override
            public void cancelJob(String resendId) {
            }
        };
    }

    /**
     * Actuator-owned owner notification / card seam.
     *
     * <p><b>Lock-screen privacy:</b> {@link #showProactiveAsk} receives the message text so the
     * unlocked owner can verify it; Android implementations MUST set
     * {@code Notification.VISIBILITY_PRIVATE} so message content is never shown on a locked screen.
     */
    public interface OwnerNotifier {
        void showProactiveAsk(String candidateId, String askText);

        void notifyFailureOnly(String sourceApp, String message);

        void notifyOutcome(String resendId, String outcomeCode, String message);

        OwnerNotifier NOOP = new OwnerNotifier() {
            @Override
            public void showProactiveAsk(String candidateId, String askText) {
            }

            @Override
            public void notifyFailureOnly(String sourceApp, String message) {
            }

            @Override
            public void notifyOutcome(String resendId, String outcomeCode, String message) {
            }
        };
    }

    /** Result of dispatching a single resend to the fixture sink or {@code SmsManager}. */
    public record SendResult(boolean ok, String detail) { }

    /** Dispatches the approved SMS strictly from frozen canonical args. */
    public interface SendSink {
        SendResult sendSms(String recipientAddress, String body, boolean multipart, String resendId);

        SendSink DISABLED = (recipient, body, multipart, resendId) ->
                new SendResult(false, "carrier_send_sink_not_bound");
    }
}
