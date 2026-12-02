package tg.nexuspay.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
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

    public OutboxScheduling(OutboxDispatcher dispatcher, WebhookService webhooks) {
        this.dispatcher = dispatcher;
        this.webhooks = webhooks;
    }

    /**
     * Deux étapes, dans cet ordre : le dispatcher enregistre des références opérateur, puis la
     * réconciliation applique les webhooks arrivés avant elles. Chacune est protégée séparément : la panne
     * de l'une ne doit pas empêcher l'autre.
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
            webhooks.reconcilierAnticipes();
        } catch (RuntimeException e) {
            log.error("Réconciliation des webhooks anticipés en échec", e);
        }
    }
}
