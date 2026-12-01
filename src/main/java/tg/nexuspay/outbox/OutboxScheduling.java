package tg.nexuspay.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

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

    public OutboxScheduling(OutboxDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    @Scheduled(fixedDelayString = "${nexuspay.outbox.poll-interval:PT1S}")
    public void run() {
        try {
            dispatcher.dispatchDue();
        } catch (RuntimeException e) {
            // Une exception non rattrapée est journalisée par Spring et le planificateur continue,
            // mais on préfère un message qui dit de quoi il s'agit.
            log.error("Passage du dispatcher d'outbox en échec", e);
        }
    }
}
