package tg.nexuspay.notification;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tg.nexuspay.api.PaymentResponse;
import tg.nexuspay.merchant.Merchant;
import tg.nexuspay.merchant.MerchantRepository;
import tg.nexuspay.payment.Payment;
import tg.nexuspay.payment.PaymentStatus;

/**
 * Enregistre la notification à envoyer quand un paiement atteint son statut final.
 * <p>
 * {@code Propagation.MANDATORY}, comme l'audit : la notification doit être écrite dans <em>la même
 * transaction</em> que le changement de statut. Si ce changement est annulé, la notification l'est aussi ;
 * s'il est validé, elle existe forcément. C'est ce qui garantit qu'aucun paiement terminé n'est oublié et
 * qu'aucune notification ne part pour un statut qui n'a pas eu lieu.
 */
@Service
public class NotificationService {

    public static final String PAIEMENT_REUSSI = "payment.succeeded";
    public static final String PAIEMENT_ECHOUE = "payment.failed";
    public static final String REMBOURSEMENT_REUSSI = "refund.succeeded";
    public static final String REMBOURSEMENT_ECHOUE = "refund.failed";

    private final MerchantNotificationRepository notifications;
    private final MerchantRepository merchants;
    private final ObjectMapper json;
    private final Clock clock;

    public NotificationService(MerchantNotificationRepository notifications, MerchantRepository merchants,
                               ObjectMapper json, Clock clock) {
        this.notifications = notifications;
        this.merchants = merchants;
        this.json = json;
        this.clock = clock;
    }

    /**
     * À appeler juste après {@code payment.complete(...)}. Ne fait rien si le paiement n'a pas de marchand
     * (paiement antérieur aux comptes) ou si le marchand n'a pas d'URL de notification.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void paiementTermine(Payment payment) {
        if (payment.getMerchantId() == null || !payment.getStatus().isFinal()) {
            return;
        }
        Merchant marchand = merchants.findById(payment.getMerchantId()).orElse(null);
        if (marchand == null || marchand.getNotificationUrl() == null) {
            return;
        }
        String type = payment.getStatus() == PaymentStatus.SUCCESS ? PAIEMENT_REUSSI : PAIEMENT_ECHOUE;
        if (notifications.existsBySubjectIdAndEventType(payment.getId(), type)) {
            return;
        }
        UUID evenement = UUID.randomUUID();
        notifications.save(MerchantNotification.create(evenement, marchand.getId(), payment.getId(), payment.getId(),
                type, corps(evenement, type, PaymentResponse.from(payment)), clock));
    }

    /**
     * À appeler quand un remboursement devient {@code SUCCESS} ou {@code FAILED}, dans la même transaction.
     * {@code data} a le format de {@code GET /api/v1/payments/{id}/refunds/{refundId}}. Mêmes règles que
     * {@link #paiementTermine} : rien sans URL, au plus une notification par remboursement et par type.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void remboursementTermine(tg.nexuspay.refund.Refund refund) {
        if (!refund.getStatus().isFinal()) {
            return;
        }
        Merchant marchand = merchants.findById(refund.getMerchantId()).orElse(null);
        if (marchand == null || marchand.getNotificationUrl() == null) {
            return;
        }
        String type = refund.getStatus() == tg.nexuspay.refund.RefundStatus.SUCCESS ? REMBOURSEMENT_REUSSI : REMBOURSEMENT_ECHOUE;
        if (notifications.existsBySubjectIdAndEventType(refund.getId(), type)) {
            return;
        }
        UUID evenement = UUID.randomUUID();
        notifications.save(MerchantNotification.create(evenement, marchand.getId(), refund.getPaymentId(), refund.getId(),
                type, corps(evenement, type, tg.nexuspay.api.RefundResponse.from(refund)), clock));
    }

    /**
     * Le corps est figé ici, une fois : chaque tentative renvoie exactement les mêmes octets, et la
     * signature porte sur eux. {@code data} a le même format que {@code GET /api/v1/payments/{id}}.
     */
    private String corps(UUID evenement, String type, Object data) {
        ObjectNode racine = json.createObjectNode();
        racine.put("id", evenement.toString());
        racine.put("type", type);
        racine.put("createdAt", clock.instant().toString());
        racine.set("data", json.valueToTree(data));
        try {
            return json.writeValueAsString(racine);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Sérialisation de la notification impossible", e);
        }
    }
}
