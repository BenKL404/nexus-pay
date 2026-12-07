package tg.nexuspay.refund;

import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tg.nexuspay.api.CreateRefundRequest;
import tg.nexuspay.audit.AuditService;
import tg.nexuspay.common.BusinessError;
import tg.nexuspay.common.BusinessException;
import tg.nexuspay.common.Hashing;
import tg.nexuspay.common.NotFoundException;
import tg.nexuspay.payment.Payment;
import tg.nexuspay.payment.PaymentRepository;
import tg.nexuspay.payment.PaymentStatus;

/**
 * Demandes de remboursement. Comme la création d'un paiement : une transaction, <b>sans appel opérateur</b> ;
 * {@link RefundDispatcher} appelle l'opérateur ensuite, hors transaction.
 * <p>
 * <b>Jamais plus que le montant du paiement.</b> La somme des remboursements non échoués (réussis ou en cours) plus
 * la demande ne peut dépasser le montant payé. Le paiement est <b>verrouillé</b> ({@code SELECT … FOR UPDATE}) avant
 * la lecture de cette somme : deux demandes simultanées sur le même paiement passent l'une après l'autre, la seconde
 * voit la première. Un remboursement échoué libère son montant.
 * <p>
 * <b>Idempotence</b> : clé par marchand, propre aux remboursements (une clé déjà utilisée pour créer un paiement
 * peut resservir ici). Même clé et même demande : le remboursement existant est renvoyé. Même clé, autre demande :
 * {@code IDEMPOTENCY_KEY_REUSED}. Le verrou étant pris avant la recherche de la clé, deux rejeux simultanés sur un
 * même paiement ne créent qu'un remboursement ; sur deux paiements différents, la contrainte d'unicité tranche
 * ({@code 409 CONCURRENT_REQUEST}).
 */
@Service
public class RefundService {

    private final RefundRepository refunds;
    private final PaymentRepository payments;
    private final AuditService audit;
    private final Clock clock;

    public RefundService(RefundRepository refunds, PaymentRepository payments, AuditService audit, Clock clock) {
        this.refunds = refunds;
        this.payments = payments;
        this.audit = audit;
        this.clock = clock;
    }

    public record CreateResult(Refund refund, boolean replayed) {
    }

    @Transactional
    public CreateResult create(UUID merchantId, UUID paymentId, String idempotencyKey, CreateRefundRequest request) {
        Payment payment = payments.findLockedById(paymentId)
                .filter(p -> merchantId.equals(p.getMerchantId()))
                .orElseThrow(() -> new NotFoundException("Paiement introuvable : " + paymentId));

        String requestHash = Hashing.sha256Hex(request.fingerprint(paymentId));
        Optional<Refund> existant = refunds.findByMerchantIdAndIdempotencyKey(merchantId, idempotencyKey);
        if (existant.isPresent()) {
            if (!existant.get().getRequestHash().equals(requestHash)) {
                throw new BusinessException(new BusinessError.IdempotencyKeyReused(idempotencyKey));
            }
            return new CreateResult(existant.get(), true);
        }

        if (payment.getStatus() != PaymentStatus.SUCCESS) {
            throw new BusinessException(new BusinessError.RefundNotAllowed(payment.getStatus()));
        }
        long remboursable = payment.getAmount() - refunds.montantEngage(paymentId);
        if (request.amount() > remboursable) {
            throw new BusinessException(new BusinessError.RefundAmountExceeded(request.amount(), remboursable));
        }

        Refund refund = Refund.create(paymentId, merchantId, request.amount(), request.reason(), idempotencyKey,
                requestHash, clock);
        refunds.saveAndFlush(refund);
        // Le motif n'est pas recopié : texte libre du marchand, il peut contenir n'importe quoi.
        audit.record("REFUND_REQUESTED", paymentId, "refund=" + refund.getId() + " amount=" + refund.getAmount()
                + " XOF restant=" + (remboursable - refund.getAmount()));
        return new CreateResult(refund, false);
    }

    @Transactional(readOnly = true)
    public List<Refund> list(UUID merchantId, UUID paymentId) {
        paiementDuMarchand(merchantId, paymentId);
        return refunds.findByPaymentIdOrderByCreatedAtAsc(paymentId);
    }

    @Transactional(readOnly = true)
    public Refund get(UUID merchantId, UUID paymentId, UUID refundId) {
        paiementDuMarchand(merchantId, paymentId);
        return refunds.findById(refundId)
                .filter(r -> r.getPaymentId().equals(paymentId))
                .orElseThrow(() -> new NotFoundException("Remboursement introuvable : " + refundId));
    }

    /** 404 identique pour un paiement inexistant ou d'un autre marchand (jamais 403). */
    private void paiementDuMarchand(UUID merchantId, UUID paymentId) {
        payments.findById(paymentId)
                .filter(p -> merchantId.equals(p.getMerchantId()))
                .orElseThrow(() -> new NotFoundException("Paiement introuvable : " + paymentId));
    }
}
