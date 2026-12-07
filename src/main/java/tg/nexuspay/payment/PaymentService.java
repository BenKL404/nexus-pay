package tg.nexuspay.payment;

import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tg.nexuspay.api.CreatePaymentRequest;
import tg.nexuspay.audit.AuditService;
import tg.nexuspay.common.BusinessError;
import tg.nexuspay.common.BusinessException;
import tg.nexuspay.common.Hashing;
import tg.nexuspay.common.NotFoundException;
import tg.nexuspay.idempotency.IdempotencyRecord;
import tg.nexuspay.idempotency.IdempotencyRecordRepository;
import tg.nexuspay.outbox.OutboxTask;
import tg.nexuspay.outbox.OutboxTaskRepository;
import tg.nexuspay.provider.ProviderRegistry;

@Service
public class PaymentService {

    private final PaymentRepository payments;
    private final IdempotencyRecordRepository idempotencyRecords;
    private final ProviderRegistry providers;
    private final OutboxTaskRepository outbox;
    private final AuditService audit;
    private final Clock clock;
    private final PaymentMetrics metriques;
    private final tg.nexuspay.notification.NotificationService notifications;

    public PaymentService(PaymentRepository payments, IdempotencyRecordRepository idempotencyRecords,
                          ProviderRegistry providers, OutboxTaskRepository outbox, AuditService audit,
                          Clock clock, PaymentMetrics metriques,
                          tg.nexuspay.notification.NotificationService notifications) {
        this.metriques = metriques;
        this.notifications = notifications;
        this.payments = payments;
        this.idempotencyRecords = idempotencyRecords;
        this.providers = providers;
        this.outbox = outbox;
        this.audit = audit;
        this.clock = clock;
    }

    public record CreateResult(Payment payment, boolean replayed) {
    }

    /**
     * Crée un paiement de façon idempotente.
     * <ul>
     *   <li>Clé inconnue : on crée le paiement et on mémorise la clé.</li>
     *   <li>Clé connue, même requête : on renvoie le paiement existant, sans rien recréer.</li>
     *   <li>Clé connue, requête différente : refus (la clé a été réutilisée par erreur).</li>
     * </ul>
     * Deux requêtes simultanées avec la même clé : la contrainte de clé primaire fait échouer la seconde.
     * <p>
     * L'opérateur n'est <b>pas</b> appelé ici. La transaction écrit le paiement et une tâche d'outbox ;
     * {@code OutboxDispatcher} appellera l'opérateur ensuite, hors transaction. Les deux écritures étant
     * dans la même transaction, il n'existe jamais de paiement sans tâche, ni de tâche sans paiement.
     * Le paiement renvoyé n'a donc pas encore de {@code providerReference}.
     */
    @Transactional
    public CreateResult create(UUID merchantId, String idempotencyKey, CreatePaymentRequest request) {
        String requestHash = Hashing.sha256Hex(request.fingerprint());

        Optional<IdempotencyRecord> existing =
                idempotencyRecords.findById(new IdempotencyRecord.Cle(merchantId, idempotencyKey));
        if (existing.isPresent()) {
            IdempotencyRecord record = existing.get();
            if (!record.getRequestHash().equals(requestHash)) {
                throw new BusinessException(new BusinessError.IdempotencyKeyReused(idempotencyKey));
            }
            return new CreateResult(get(record.getPaymentId()), true);
        }

        // Échec immédiat si aucun adaptateur n'existe pour cet opérateur : simple recherche en mémoire,
        // inutile d'attendre cinq tentatives d'outbox pour découvrir une erreur de configuration.
        providers.get(request.provider());

        Payment payment = Payment.create(merchantId, request.amount(), request.provider(),
                request.payerPhone(), request.merchantReference(), clock);
        payments.save(payment);
        idempotencyRecords.saveAndFlush(
                new IdempotencyRecord(merchantId, idempotencyKey, requestHash, payment.getId(), clock));

        outbox.save(OutboxTask.forPayment(payment.getId(), clock));

        audit.record("PAYMENT_CREATED", payment.getId(),
                "merchant=" + merchantId + " provider=" + payment.getProvider()
                        + " amount=" + payment.getAmount() + " " + payment.getCurrency());
        return new CreateResult(payment, false);
    }

    @Transactional(readOnly = true)
    public Payment get(UUID id) {
        return payments.findById(id)
                .orElseThrow(() -> new NotFoundException("Paiement introuvable : " + id));
    }

    /**
     * Paiement d'un marchand donné. Le paiement d'un <em>autre</em> marchand répond exactement comme un
     * paiement inexistant (404, même message) : un 403 révélerait qu'il existe.
     */
    /** Nombre maximal de paiements renvoyés par une recherche par référence. */
    public static final int RECHERCHE_MAX = 100;

    /**
     * Paiements du marchand portant cette référence de commande, du plus récent au plus ancien, au plus
     * {@link #RECHERCHE_MAX}. Plusieurs paiements peuvent partager une référence (nouvelle tentative du client
     * avec une autre clé d'idempotence). Ceux d'un autre marchand n'apparaissent jamais.
     */
    @Transactional(readOnly = true)
    public java.util.List<Payment> findByMerchantReference(UUID merchantId, String merchantReference) {
        return payments.findByMerchantIdAndMerchantReferenceOrderByCreatedAtDesc(
                merchantId, merchantReference, org.springframework.data.domain.Limit.of(RECHERCHE_MAX));
    }

    /**
     * Annulation par le marchand d'un paiement encore {@code PENDING} : FAILED avec {@code cancelledAt}, notification
     * {@code payment.failed}, audit {@code PAYMENT_CANCELLED}.
     * <ul>
     *   <li><b>Idempotente</b> : annuler un paiement déjà annulé le renvoie tel quel, sans rien réécrire.</li>
     *   <li>Paiement déjà final pour une autre raison : 409 {@code INVALID_TRANSITION}.</li>
     *   <li>Paiement encore dans l'outbox : sa tâche en attente est close, l'opérateur ne sera pas appelé. Si
     *       l'appel est <em>en cours</em>, {@code OutboxDispatcher} voit l'annulation en concluant : la référence
     *       éventuelle est enregistrée (pour reconnaître un SUCCESS tardif), aucune reprise n'est programmée.</li>
     *   <li>Course avec un webhook ou l'expiration : le verrou optimiste fait échouer l'une des deux transactions
     *       (409 {@code CONCURRENT_REQUEST} pour le marchand, qui relit le paiement).</li>
     * </ul>
     * Aucun opérateur ne sait retirer une demande déjà envoyée au téléphone du client : une validation après
     * annulation est tracée par {@code LateSuccessRecorder} pour remboursement.
     */
    @Transactional
    public Payment annuler(UUID merchantId, UUID id) {
        Payment p = getForMerchant(merchantId, id);
        if (p.getCancelledAt() != null) {
            return p;
        }
        p.cancel(clock);
        boolean dansOutbox = outbox.annulerEnAttente(id, clock.instant()) == 1;
        audit.record("PAYMENT_CANCELLED", id, p.getProviderReference() == null
                ? (dansOutbox ? "annulé par le marchand avant l'appel opérateur" : "annulé par le marchand pendant l'appel opérateur")
                : "annulé par le marchand ; demande déjà transmise à " + p.getProvider() + ", une validation tardive sera tracée");
        metriques.termine(p.getProvider(), PaymentStatus.FAILED, PaymentMetrics.Origine.ANNULATION);
        notifications.paiementTermine(p);
        return p;
    }

    @Transactional(readOnly = true)
    public Payment getForMerchant(UUID merchantId, UUID id) {
        return payments.findById(id)
                .filter(p -> merchantId.equals(p.getMerchantId()))
                .orElseThrow(() -> new NotFoundException("Paiement introuvable : " + id));
    }
}
