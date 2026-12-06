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
        if (notifications.existsByPaymentIdAndEventType(payment.getId(), type)) {
            return;
        }
        UUID evenement = UUID.randomUUID();
        notifications.save(MerchantNotification.create(evenement, marchand.getId(), payment.getId(), type,
                corps(evenement, type, payment), clock));
    }

    /**
     * Le corps est figé ici, une fois : chaque tentative renvoie exactement les mêmes octets, et la
     * signature porte sur eux. {@code data} a le même format que {@code GET /api/v1/payments/{id}}.
     */
    private String corps(UUID evenement, String type, Payment payment) {
        ObjectNode racine = json.createObjectNode();
        racine.put("id", evenement.toString());
        racine.put("type", type);
        racine.put("createdAt", clock.instant().toString());
        racine.set("data", json.valueToTree(PaymentResponse.from(payment)));
        try {
            return json.writeValueAsString(racine);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Sérialisation de la notification impossible", e);
        }
    }
}
