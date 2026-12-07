package tg.nexuspay.webhook;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.time.Clock;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Notifications mises de côté et non encore appliquées.
 * <p>
 * En temps normal, une notification ne reste en attente qu'une seconde ou deux. Une notification qui vieillit
 * désigne une référence qu'aucun paiement ne porte : appel opérateur jamais abouti chez nous, ou erreur de
 * l'opérateur. {@code nexuspay_webhook_inbox_oldest_age_seconds} est le signal à surveiller ; au-delà de
 * {@code nexuspay.webhook-inbox.orphan-after}, {@link WebhookOrphans} les archive pour investigation.
 * <p>
 * Mêmes règles que {@code OutboxMetrics} : la jauge tient ce bean (référence faible), et renvoie {@code NaN}
 * plutôt que de lever.
 */
@Component
public class WebhookInboxMetrics implements MeterBinder {

    private static final Logger log = LoggerFactory.getLogger(WebhookInboxMetrics.class);

    private final WebhookInbox inbox;
    private final Clock clock;

    public WebhookInboxMetrics(WebhookInbox inbox, Clock clock) {
        this.inbox = inbox;
        this.clock = clock;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        Gauge.builder("nexuspay.webhook.inbox", this, WebhookInboxMetrics::taille)
                .description("Webhooks mis de côté, en attente de leur référence")
                .register(registry);
        Gauge.builder("nexuspay.webhook.inbox.oldest.age", this, WebhookInboxMetrics::agePlusAncienne)
                .description("Âge du plus ancien webhook mis de côté")
                .baseUnit("seconds")
                .register(registry);
    }

    double taille() {
        try {
            return inbox.taille();
        } catch (RuntimeException e) {
            log.warn("Jauge nexuspay.webhook.inbox indisponible : {}", e.toString());
            return Double.NaN;
        }
    }

    double agePlusAncienne() {
        try {
            return inbox.plusAncienne()
                    .map(t -> Math.max(0, Duration.between(t, clock.instant()).toMillis() / 1000.0))
                    .orElse(0.0);
        } catch (RuntimeException e) {
            log.warn("Jauge nexuspay.webhook.inbox.oldest.age indisponible : {}", e.toString());
            return Double.NaN;
        }
    }
}
