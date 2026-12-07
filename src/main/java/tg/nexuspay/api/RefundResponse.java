package tg.nexuspay.api;

import java.time.Instant;
import java.util.UUID;
import tg.nexuspay.refund.Refund;
import tg.nexuspay.refund.RefundStatus;

/**
 * Un remboursement, tel que l'API le montre. {@code status} vaut {@code PENDING}, {@code SUCCESS} ou {@code FAILED} :
 * l'état interne {@code IN_PROGRESS} (appel opérateur en cours) est montré {@code PENDING}, rien ne change pour le
 * marchand entre les deux.
 */
public record RefundResponse(
        UUID id,
        UUID paymentId,
        long amount,
        String currency,
        String reason,
        String providerReference,
        RefundStatus status,
        Instant createdAt,
        Instant updatedAt,
        Instant completedAt) {

    public static RefundResponse from(Refund r) {
        RefundStatus visible = r.getStatus() == RefundStatus.IN_PROGRESS ? RefundStatus.PENDING : r.getStatus();
        return new RefundResponse(r.getId(), r.getPaymentId(), r.getAmount(), "XOF", r.getReason(),
                r.getProviderReference(), visible, r.getCreatedAt(), r.getUpdatedAt(), r.getCompletedAt());
    }
}
