package tg.nexuspay.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import tg.nexuspay.notification.NotificationDispatcher;
import tg.nexuspay.payment.ExpirationService;
import tg.nexuspay.webhook.WebhookOrphans;
import tg.nexuspay.webhook.WebhookService;

/**
 * Lance le dispatcher à intervalle régulier.
 * <p>
 * Séparé du dispatcher pour pouvoir être désactivé ({@code nexuspay.outbox.scheduling-enabled=false})
 * sans le désactiver lui : les tests l'appellent directement, au moment qu'ils choisissent.
 * <p>
 * {@code fixedDelay} et non {@code fixedRate} : le passage suivant démarre un intervalle après la
 * <em>fin</em> du précédent. Deux passages ne se chevauchent donc jamais au sein d'une instance.
 * Entre instances, c'est le {@code claim} conditionnel qui arbitre.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(prefix = "nexuspay.outbox", name = "scheduling-enabled", havingValue = "true",
        matchIfMissing = true)
public class OutboxScheduling {

    private static final Logger log = LoggerFactory.getLogger(OutboxScheduling.class);

    private final OutboxDispatcher dispatcher;
    private final WebhookService webhooks;
    private final NotificationDispatcher notifications;
    private final ExpirationService expirations;
    private final WebhookOrphans orphelins;
    private final tg.nexuspay.refund.RefundDispatcher remboursements;

    public OutboxScheduling(OutboxDispatcher dispatcher, WebhookService webhooks, NotificationDispatcher notifications,
                            ExpirationService expirations, WebhookOrphans orphelins,
                            tg.nexuspay.refund.RefundDispatcher remboursements) {
        this.orphelins = orphelins;
        this.remboursements = remboursements;
        this.dispatcher = dispatcher;
        this.webhooks = webhooks;
        this.notifications = notifications;
        this.expirations = expirations;
    }

    /**
     * Six étapes, dans cet ordre : le dispatcher enregistre des références opérateur ; les remboursements en
     * attente partent chez l'opérateur ; la réconciliation
     * applique les webhooks arrivés avant elles ; ceux qui attendent en vain depuis trop longtemps sont
     * archivés comme orphelins ; les paiements non validés à temps expirent ; puis les
     * notifications aux marchands partent, y compris celles que les étapes précédentes viennent de créer. Chacune est protégée séparément : la panne de
     * l'une ne doit pas empêcher les autres.
     */
    @Scheduled(fixedDelayString = "${nexuspay.outbox.poll-interval:PT1S}")
    public void run() {
        try {
            dispatcher.dispatchDue();
        } catch (RuntimeException e) {
            // Une exception non rattrapée est journalisée par Spring et le planificateur continue,
            // mais on préfère un message qui dit de quoi il s'agit.
            log.error("Passage du dispatcher d'outbox en échec", e);
        }
        try {
            remboursements.dispatchDue();
        } catch (RuntimeException e) {
            log.error("Envoi des remboursements en échec", e);
        }
        try {
            webhooks.reconcilierAnticipes();
        } catch (RuntimeException e) {
            log.error("Réconciliation des webhooks anticipés en échec", e);
        }
        try {
            orphelins.archiverOrphelins(); // après la réconciliation : ce qu'elle vient d'appliquer n'est plus en attente
        } catch (RuntimeException e) {
            log.error("Archivage des webhooks orphelins en échec", e);
        }
        try {
            expirations.expirerEchus();
        } catch (RuntimeException e) {
            log.error("Expiration des paiements en échec", e);
        }
        // En dernier : les étapes précédentes peuvent faire passer des paiements en statut final, et
        // donc créer des notifications à envoyer dès ce passage.
        try {
            notifications.dispatchDue();
        } catch (RuntimeException e) {
            log.error("Envoi des notifications aux marchands en échec", e);
        }
    }
}
