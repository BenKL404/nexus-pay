package tg.nexuspay.payment;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tg.nexuspay.audit.AuditService;
import tg.nexuspay.notification.NotificationService;

/**
 * Fait expirer les paiements transmis à l'opérateur et toujours PENDING après le délai configuré.
 * <p>
 * Un paiement expiré passe en FAILED comme les autres échecs : métrique d'issue (origine
 * {@code expiration}), audit {@code PAYMENT_EXPIRED}, notification {@code payment.failed} au marchand.
 * <p>
 * <b>Concurrence avec un webhook</b> : si l'opérateur confirme au même instant, les deux transactions
 * modifient le même paiement et le verrou optimiste ({@code @Version}) en fait échouer une. Si c'est
 * l'expiration, on passe : le paiement n'est plus PENDING. Si c'est le webhook, l'opérateur reçoit un 409,
 * réessaie, et trouve un paiement expiré : voir {@link LateSuccessRecorder}.
 */
@Service
public class ExpirationService {

    private static final Logger log = LoggerFactory.getLogger(ExpirationService.class);

    private final PaymentRepository payments;
    private final AuditService audit;
    private final PaymentMetrics metriques;
    private final NotificationService notifications;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final ExpirationProperties properties;

    public ExpirationService(PaymentRepository payments, AuditService audit, PaymentMetrics metriques,
                             NotificationService notifications, TransactionTemplate tx, Clock clock,
                             ExpirationProperties properties) {
        this.payments = payments;
        this.audit = audit;
        this.metriques = metriques;
        this.notifications = notifications;
        this.tx = tx;
        this.clock = clock;
        this.properties = properties;
    }

    /** @return le nombre de paiements expirés lors de ce passage */
    public int expirerEchus() {
        Instant limite = clock.instant().minus(properties.delay());
        List<UUID> candidats = tx.execute(s -> payments.findExpirable(limite, Limit.of(properties.batchSize())));
        int expires = 0;
        for (UUID id : candidats == null ? List.<UUID>of() : candidats) {
            try {
                if (Boolean.TRUE.equals(tx.execute(s -> expirer(id, limite)))) {
                    expires++;
                }
            } catch (OptimisticLockingFailureException e) {
                log.info("Paiement {} modifié pendant son expiration (webhook simultané) : expiration abandonnée", id);
            }
        }
        return expires;
    }

    private boolean expirer(UUID id, Instant limite) {
        Payment p = payments.findById(id).orElseThrow();
        // Relu dans la transaction : un webhook a pu le terminer depuis la recherche.
        if (p.getStatus() != PaymentStatus.PENDING || p.getProviderReference() == null || !p.getCreatedAt().isBefore(limite)) {
            return false;
        }
        p.expire(clock);
        audit.record("PAYMENT_EXPIRED", id, "aucune validation du client en " + properties.delay());
        metriques.termine(p.getProvider(), PaymentStatus.FAILED, PaymentMetrics.Origine.EXPIRATION);
        notifications.paiementTermine(p);
        return true;
    }
}
