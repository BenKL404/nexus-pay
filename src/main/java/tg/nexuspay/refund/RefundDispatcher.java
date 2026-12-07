package tg.nexuspay.refund;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tg.nexuspay.audit.AuditService;
import tg.nexuspay.notification.NotificationService;
import tg.nexuspay.outbox.OutboxProperties;
import tg.nexuspay.payment.Payment;
import tg.nexuspay.payment.PaymentRepository;
import tg.nexuspay.provider.ProviderException;
import tg.nexuspay.provider.ProviderRegistry;

/**
 * Envoie les remboursements à l'opérateur. Calqué <b>exactement</b> sur {@code OutboxDispatcher} (duplication
 * assumée, comme pour les notifications) : réclamer (transaction courte), appeler l'opérateur <b>hors
 * transaction</b>, conclure (transaction courte) ; UPDATE conditionnels, bail et jeton de clôture
 * ({@code attempts}), threads virtuels. Mêmes réglages que l'outbox ({@code nexuspay.outbox.*} : lot, bail,
 * reprises), donc même contrôle au démarrage du bail face au délai des opérateurs.
 * <p>
 * Garantie « au moins une fois » : l'opérateur peut recevoir deux fois la même demande, avec la même clé
 * d'idempotence (l'id du remboursement). Refus explicite ({@code ProviderException.Rejected}) : échec dès la 1re
 * tentative ; autre erreur : reprise, puis échec après {@code max-attempts}. Un échec libère le montant engagé.
 */
@Component
public class RefundDispatcher {

    private static final Logger log = LoggerFactory.getLogger(RefundDispatcher.class);
    private static final int MAX_ERROR_LENGTH = 500;

    /** Ce qu'il est advenu d'un remboursement lors d'un passage ; sert d'étiquette de métrique. */
    public enum Issue {
        REMBOURSE("succeeded"), REPRISE("retry_scheduled"), ECHEC("failed"), NON_RECLAME("not_claimed"),
        DEPASSE("superseded"), PLANTAGE("crashed");

        private final String etiquette;

        Issue(String etiquette) {
            this.etiquette = etiquette;
        }
    }

    public record Resultat(UUID refundId, Issue issue) {
    }

    private record Claim(int attempt, Refund refund, Payment payment) {
    }

    private final RefundRepository refunds;
    private final PaymentRepository payments;
    private final ProviderRegistry providers;
    private final AuditService audit;
    private final NotificationService notifications;
    private final TransactionTemplate tx;
    private final OutboxProperties properties;
    private final MeterRegistry metrics;
    private final Clock clock;

    public RefundDispatcher(RefundRepository refunds, PaymentRepository payments, ProviderRegistry providers,
                            AuditService audit, NotificationService notifications, TransactionTemplate tx,
                            OutboxProperties properties, MeterRegistry metrics, Clock clock) {
        this.refunds = refunds;
        this.payments = payments;
        this.providers = providers;
        this.audit = audit;
        this.notifications = notifications;
        this.tx = tx;
        this.properties = properties;
        this.metrics = metrics;
        this.clock = clock;
    }

    /** Un passage : au plus {@code batch-size} remboursements échus, en parallèle. */
    public List<Resultat> dispatchDue() {
        List<UUID> dus = tx.execute(s -> refunds.findDue(clock.instant(), Limit.of(properties.batchSize())));
        if (dus == null || dus.isEmpty()) {
            return List.of();
        }
        List<Callable<Resultat>> travaux = dus.stream().map(id -> (Callable<Resultat>) () -> process(id)).toList();
        List<Future<Resultat>> futurs;
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            futurs = executor.invokeAll(travaux);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        }
        List<Resultat> resultats = new ArrayList<>(futurs.size());
        for (int i = 0; i < futurs.size(); i++) {
            Resultat r = resultat(dus.get(i), futurs.get(i));
            resultats.add(r);
            Counter.builder("nexuspay.refund.outcomes")
                    .description("Résultats des tentatives de remboursement, par type")
                    .tag("outcome", r.issue().etiquette)
                    .register(metrics)
                    .increment();
        }
        return resultats;
    }

    private static Resultat resultat(UUID id, Future<Resultat> futur) {
        try {
            return futur.get();
        } catch (ExecutionException e) {
            return new Resultat(id, Issue.PLANTAGE);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Resultat(id, Issue.PLANTAGE);
        }
    }

    Resultat process(UUID id) {
        try {
            Instant now = clock.instant();
            Claim claim = tx.execute(s -> {
                if (refunds.claim(id, now, now.plus(properties.lease())) == 0) {
                    return null;
                }
                Refund r = refunds.findById(id).orElseThrow();
                return new Claim(r.getAttempts(), r, payments.findById(r.getPaymentId()).orElseThrow());
            });
            if (claim == null) {
                return new Resultat(id, Issue.NON_RECLAME);
            }

            // Appel réseau, HORS de toute transaction.
            String reference;
            try {
                reference = providers.get(claim.payment().getProvider()).refund(claim.payment(), claim.refund());
            } catch (RuntimeException e) {
                return tx.execute(s -> onFailure(claim, e));
            }
            return tx.execute(s -> onSuccess(claim, reference));
        } catch (RuntimeException e) {
            log.error("Remboursement {} : erreur inattendue, reprise à l'expiration du bail", id, e);
            return new Resultat(id, Issue.PLANTAGE);
        }
    }

    private Resultat onSuccess(Claim c, String reference) {
        UUID id = c.refund().getId();
        if (refunds.succeed(id, c.attempt(), reference, clock.instant()) == 0) {
            log.warn("Remboursement {} : tentative {} dépassée par une autre, référence {} ignorée", id, c.attempt(), reference);
            return new Resultat(id, Issue.DEPASSE);
        }
        Refund r = refunds.findById(id).orElseThrow();
        audit.record("REFUND_SUCCEEDED", r.getPaymentId(), "refund=" + id + " amount=" + r.getAmount()
                + " XOF reference=" + reference + " tentative=" + c.attempt());
        notifications.remboursementTermine(r);
        termine(c.payment(), RefundStatus.SUCCESS);
        return new Resultat(id, Issue.REMBOURSE);
    }

    private Resultat onFailure(Claim c, RuntimeException cause) {
        UUID id = c.refund().getId();
        String error = tronquer(cause.toString());
        Instant now = clock.instant();
        boolean refus = cause instanceof ProviderException.Rejected;
        if (refus || c.attempt() >= properties.maxAttempts()) {
            if (refunds.fail(id, c.attempt(), error, now) == 0) {
                return new Resultat(id, Issue.DEPASSE);
            }
            Refund r = refunds.findById(id).orElseThrow();
            String raison = refus ? "refusé par l'opérateur : " + error
                    : "abandonné après " + c.attempt() + " tentatives : " + error;
            audit.record("REFUND_FAILED", r.getPaymentId(), tronquer("refund=" + id + " " + raison));
            notifications.remboursementTermine(r);
            termine(c.payment(), RefundStatus.FAILED);
            log.error("Remboursement {} du paiement {} : {}", id, r.getPaymentId(), raison);
            return new Resultat(id, Issue.ECHEC);
        }
        Instant next = now.plus(properties.backoff(c.attempt()));
        if (refunds.scheduleRetry(id, c.attempt(), next, error, now) == 0) {
            return new Resultat(id, Issue.DEPASSE);
        }
        audit.record("REFUND_ATTEMPT_FAILED", c.refund().getPaymentId(),
                tronquer("refund=" + id + " tentative=" + c.attempt() + " reprise=" + next + " erreur=" + error));
        log.warn("Remboursement {} : tentative {} échouée, reprise à {} : {}", id, c.attempt(), next, error);
        return new Resultat(id, Issue.REPRISE);
    }

    /** Compté après le commit seulement, comme {@code PaymentMetrics.termine}. */
    private void termine(Payment payment, RefundStatus statut) {
        Runnable compter = () -> Counter.builder("nexuspay.refunds.completed")
                .description("Remboursements arrivés à leur statut final")
                .tag("provider", payment.getProvider().name())
                .tag("status", statut.name())
                .register(metrics)
                .increment();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                compter.run();
            }
        });
    }

    private static String tronquer(String s) {
        return s.length() <= MAX_ERROR_LENGTH ? s : s.substring(0, MAX_ERROR_LENGTH);
    }
}
