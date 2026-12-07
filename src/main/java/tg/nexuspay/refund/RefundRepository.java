package tg.nexuspay.refund;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

/**
 * Transitions d'un remboursement : uniquement ces UPDATE conditionnels, qui renvoient 0 ou 1. Même modèle que
 * {@code OutboxTaskRepository} : {@code attempts} est le jeton de clôture, un worker ne conclut que la tentative
 * qu'il a réclamée ; en {@code IN_PROGRESS}, {@code nextAttemptAt} est la fin du bail.
 */
public interface RefundRepository extends JpaRepository<Refund, UUID> {

    Optional<Refund> findByMerchantIdAndIdempotencyKey(UUID merchantId, String idempotencyKey);

    List<Refund> findByPaymentIdOrderByCreatedAtAsc(UUID paymentId);

    /** Montant engagé sur ce paiement : remboursements réussis ou encore en cours. Un échec libère son montant. */
    @Query("""
            select coalesce(sum(r.amount), 0) from Refund r
             where r.paymentId = :paymentId and r.status <> tg.nexuspay.refund.RefundStatus.FAILED
            """)
    long montantEngage(UUID paymentId);

    @Query("""
            select r.id from Refund r
             where r.status in (tg.nexuspay.refund.RefundStatus.PENDING, tg.nexuspay.refund.RefundStatus.IN_PROGRESS)
               and r.nextAttemptAt <= :now
             order by r.nextAttemptAt
            """)
    List<UUID> findDue(Instant now, Limit limit);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Refund r
               set r.status = tg.nexuspay.refund.RefundStatus.IN_PROGRESS,
                   r.attempts = r.attempts + 1,
                   r.nextAttemptAt = :leaseEnd,
                   r.updatedAt = :now
             where r.id = :id
               and r.status in (tg.nexuspay.refund.RefundStatus.PENDING, tg.nexuspay.refund.RefundStatus.IN_PROGRESS)
               and r.nextAttemptAt <= :now
            """)
    int claim(UUID id, Instant now, Instant leaseEnd);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Refund r
               set r.status = tg.nexuspay.refund.RefundStatus.SUCCESS,
                   r.providerReference = :reference,
                   r.lastError = null,
                   r.updatedAt = :now,
                   r.completedAt = :now
             where r.id = :id
               and r.status = tg.nexuspay.refund.RefundStatus.IN_PROGRESS
               and r.attempts = :attempt
            """)
    int succeed(UUID id, int attempt, String reference, Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Refund r
               set r.status = tg.nexuspay.refund.RefundStatus.PENDING,
                   r.nextAttemptAt = :next,
                   r.lastError = :error,
                   r.updatedAt = :now
             where r.id = :id
               and r.status = tg.nexuspay.refund.RefundStatus.IN_PROGRESS
               and r.attempts = :attempt
            """)
    int scheduleRetry(UUID id, int attempt, Instant next, String error, Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Refund r
               set r.status = tg.nexuspay.refund.RefundStatus.FAILED,
                   r.lastError = :error,
                   r.updatedAt = :now,
                   r.completedAt = :now
             where r.id = :id
               and r.status = tg.nexuspay.refund.RefundStatus.IN_PROGRESS
               and r.attempts = :attempt
            """)
    int fail(UUID id, int attempt, String error, Instant now);
}
