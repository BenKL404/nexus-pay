package tg.nexuspay.webhook;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tg.nexuspay.audit.AuditService;
import tg.nexuspay.common.BusinessError;
import tg.nexuspay.common.BusinessException;
import tg.nexuspay.common.Hashing;
import tg.nexuspay.payment.Payment;
import tg.nexuspay.notification.NotificationService;
import tg.nexuspay.payment.LateSuccessRecorder;
import tg.nexuspay.payment.PaymentMetrics;
import tg.nexuspay.payment.PaymentRepository;
import tg.nexuspay.payment.PaymentStatus;
import tg.nexuspay.provider.ProviderCode;

@Service
public class WebhookService {

    private static final Logger log = LoggerFactory.getLogger(WebhookService.class);
    private static final int LOT_RECONCILIATION = 100;

    private final WebhookProperties properties;
    private final PaymentRepository payments;
    private final AuditService audit;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final WebhookInbox inbox;
    private final TransactionTemplate tx;
    private final PaymentMetrics metriques;
    private final NotificationService notificationsMarchands;
    private final LateSuccessRecorder succesTardifs;

    public WebhookService(WebhookProperties properties, PaymentRepository payments,
                          AuditService audit, ObjectMapper objectMapper, Clock clock,
                          WebhookInbox inbox, TransactionTemplate tx, PaymentMetrics metriques,
                          NotificationService notificationsMarchands, LateSuccessRecorder succesTardifs) {
        this.properties = properties;
        this.payments = payments;
        this.audit = audit;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.inbox = inbox;
        this.tx = tx;
        this.metriques = metriques;
        this.notificationsMarchands = notificationsMarchands;
        this.succesTardifs = succesTardifs;
    }

    /** Ce qu'il est advenu d'une notification. */
    public sealed interface Resultat {

        /** Statut appliqué au paiement (ou notification rejouée, sans effet). */
        record Applique(Payment payment) implements Resultat {
        }

        /** Référence encore inconnue : notification mise de côté, appliquée plus tard. */
        record MiseDeCote(String providerReference) implements Resultat {
        }
    }

    /**
     * Traite une notification d'opérateur.
     * <ol>
     *   <li>Vérifie la signature HMAC-SHA256 du corps brut avec le secret de l'opérateur.</li>
     *   <li>Retrouve le paiement par la référence opérateur.</li>
     *   <li>Trouvé : applique le statut final. Une notification rejouée avec le même statut est ignorée.</li>
     *   <li>Pas trouvé : la référence n'est peut-être pas <em>encore</em> connue (voir {@link WebhookInbox}).
     *       La notification, authentifiée par sa signature, est mise de côté, et
     *       {@link #reconcilierAnticipes()} l'appliquera dès que la référence apparaîtra.</li>
     * </ol>
     */
    @Transactional
    public Resultat handle(ProviderCode provider, byte[] rawBody, String signature) {
        String expected = Hashing.hmacSha256Hex(properties.secretFor(provider), rawBody);
        if (!Hashing.constantTimeEquals(expected, signature)) {
            throw new InvalidSignatureException();
        }

        WebhookNotification notification = parse(rawBody);
        Optional<Payment> trouve = payments.findByProviderReference(notification.providerReference())
                .filter(p -> p.getProvider() == provider);
        if (trouve.isEmpty()) {
            return mettreDeCote(provider, notification);
        }

        Payment payment = trouve.get();
        if (payment.getStatus() == notification.status()) {
            return new Resultat.Applique(payment); // notification rejouée : rien à faire
        }
        if (payment.getStatus().isFinal()) {
            if (payment.termineSansOperateur() && notification.status() == PaymentStatus.SUCCESS) {
                succesTardifs.signaler(payment, provider);
            }
            log.warn("Webhook en conflit pour le paiement {} : statut actuel={}, reçu={}",
                    payment.getId(), payment.getStatus(), notification.status());
            throw new BusinessException(
                    new BusinessError.WebhookStatusConflict(payment.getStatus(), notification.status()));
        }

        payment.complete(notification.status(), clock);
        audit.record("PAYMENT_" + notification.status(), payment.getId(), "via webhook " + provider);
        metriques.termine(provider, notification.status(), PaymentMetrics.Origine.WEBHOOK);
        notificationsMarchands.paiementTermine(payment);
        return new Resultat.Applique(payment);
    }

    private Resultat mettreDeCote(ProviderCode provider, WebhookNotification n) {
        Optional<PaymentStatus> deja = inbox.statutEnAttente(provider, n.providerReference());
        if (deja.isPresent()) {
            if (deja.get() != n.status()) {
                throw new BusinessException(new BusinessError.WebhookStatusConflict(deja.get(), n.status()));
            }
            return new Resultat.MiseDeCote(n.providerReference()); // rejeu d'une notification déjà gardée
        }
        inbox.ajouter(provider, n.providerReference(), n.status(), clock.instant());
        // Pas de paiement connu, donc pas de paymentId : la trace d'audit le dit en clair.
        audit.record("WEBHOOK_DEFERRED", null, "provider=" + provider + " reference=" + n.providerReference()
                + " status=" + n.status());
        log.info("Webhook {} pour la référence inconnue {} mis de côté", provider, n.providerReference());
        return new Resultat.MiseDeCote(n.providerReference());
    }

    /**
     * Applique les notifications mises de côté dont la référence correspond désormais à un paiement.
     * Appelé à chaque passage de la tâche de fond, <em>après</em> le dispatcher d'outbox.
     * <p>
     * <b>Pourquoi un balayage périodique</b>, et pas une vérification au moment où le dispatcher enregistre
     * la référence : les deux transactions peuvent se croiser. Le webhook ne voit pas encore la référence (pas
     * validée), le dispatcher ne voit pas encore la notification (pas validée) — chacun conclut que l'autre
     * n'existe pas. Le balayage suivant, lui, voit forcément les deux.
     * <p>
     * Chaque notification est traitée dans sa propre transaction : un échec n'empêche pas les autres.
     *
     * @return le nombre de paiements dont le statut a été appliqué
     */
    public int reconcilierAnticipes() {
        List<WebhookInbox.Prete> pretes = tx.execute(s -> inbox.pretes(LOT_RECONCILIATION));
        int appliques = 0;
        for (WebhookInbox.Prete p : pretes == null ? List.<WebhookInbox.Prete>of() : pretes) {
            try {
                if (Boolean.TRUE.equals(tx.execute(s -> reconcilier(p)))) {
                    appliques++;
                }
            } catch (RuntimeException e) {
                log.error("Webhook anticipé {} {} : réconciliation en échec, nouvel essai au prochain passage",
                        p.provider(), p.providerReference(), e);
            }
        }
        return appliques;
    }

    private boolean reconcilier(WebhookInbox.Prete p) {
        // Le DELETE conditionnel arbitre entre deux instances : une seule le voit réussir.
        if (!inbox.retirer(p.provider(), p.providerReference())) {
            return false;
        }
        Payment payment = payments.findById(p.paymentId()).orElseThrow();
        if (payment.getStatus() == p.status()) {
            return false; // déjà appliqué par un webhook arrivé ensuite
        }
        if (payment.getStatus().isFinal()) {
            if (payment.termineSansOperateur() && p.status() == PaymentStatus.SUCCESS) {
                succesTardifs.signaler(payment, p.provider());
            }
            // On ne lève pas : l'exception annulerait aussi le DELETE, et la notification reviendrait à chaque
            // passage. Le conflit est tracé, la notification retirée.
            audit.record("WEBHOOK_CONFLICT", payment.getId(), "webhook anticipé " + p.provider() + " status="
                    + p.status() + " ignoré : paiement déjà " + payment.getStatus());
            log.error("Webhook anticipé en conflit pour le paiement {} : statut actuel={}, reçu={}",
                    payment.getId(), payment.getStatus(), p.status());
            return false;
        }
        payment.complete(p.status(), clock);
        audit.record("PAYMENT_" + p.status(), payment.getId(),
                "via webhook anticipé " + p.provider() + " reçu le " + p.receivedAt());
        metriques.termine(p.provider(), p.status(), PaymentMetrics.Origine.WEBHOOK_ANTICIPE);
        notificationsMarchands.paiementTermine(payment);
        return true;
    }

    private WebhookNotification parse(byte[] rawBody) {
        try {
            WebhookNotification n = objectMapper.readValue(rawBody, WebhookNotification.class);
            if (n.providerReference() == null || n.status() == null) {
                throw new BusinessException(
                        new BusinessError.InvalidWebhook("providerReference et status sont obligatoires."));
            }
            return n;
        } catch (IOException e) {
            throw new BusinessException(new BusinessError.InvalidWebhook("Corps de notification illisible."));
        }
    }
}
