package tg.nexuspay.webhook;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Réglages de la boîte d'attente des webhooks ({@code nexuspay.webhook-inbox.*}).
 *
 * @param orphanAfter au-delà de cette durée sans paiement portant sa référence, un webhook mis de côté est
 *                    archivé comme orphelin (voir {@link WebhookOrphans}). Doit dépasser la fenêtre de reprise
 *                    de l'outbox : vérifié au démarrage
 * @param batchSize   orphelins archivés au plus par passage
 */
@ConfigurationProperties(prefix = "nexuspay.webhook-inbox")
public record WebhookInboxProperties(
        @DefaultValue("PT1H") Duration orphanAfter,
        @DefaultValue("100") int batchSize) {

    public WebhookInboxProperties {
        if (orphanAfter == null || orphanAfter.isNegative() || orphanAfter.isZero()) {
            throw new IllegalArgumentException("nexuspay.webhook-inbox.orphan-after doit être une durée positive : " + orphanAfter);
        }
        if (batchSize < 1) {
            throw new IllegalArgumentException("nexuspay.webhook-inbox.batch-size doit être au moins 1 : " + batchSize);
        }
    }
}
