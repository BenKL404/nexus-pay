package tg.nexuspay.webhook;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tg.nexuspay.audit.AuditService;
import tg.nexuspay.outbox.OutboxProperties;

/**
 * Archive les webhooks restés sans paiement : signés et valides, mais dont aucune référence n'est apparue
 * dans le délai {@code nexuspay.webhook-inbox.orphan-after}.
 * <p>
 * Causes possibles : appel opérateur abandonné par l'outbox alors que l'opérateur l'avait traité (le paiement
 * est {@code FAILED} chez nous, peut-être débité chez lui), ou erreur de l'opérateur. Dans les deux cas,
 * attendre davantage ne sert à rien et un humain doit regarder : audit {@code WEBHOOK_ORPHANED}, compteur
 * {@code nexuspay_webhook_orphans_total}, journal WARN, et la ligne est conservée dans {@code webhook_orphans}
 * pour le rapprochement avec les relevés.
 * <p>
 * Une transaction par webhook. Le {@code DELETE} conditionnel de {@link WebhookInbox#retirer} arbitre entre
 * deux instances, comme pour la réconciliation : seule celle qui le voit réussir archive. Si la référence
 * apparaît pile entre la recherche et l'archivage, la relecture dans la transaction l'écarte.
 * <p>
 * <b>Délai vérifié au démarrage</b> : il doit dépasser la fenêtre pendant laquelle l'outbox peut encore
 * enregistrer une référence (somme des délais de reprise, plus un bail par tentative). En deçà, on archiverait
 * un webhook dont le paiement allait arriver.
 */
@Service
public class WebhookOrphans {

    static final String ACTION = "WEBHOOK_ORPHANED";
    private static final Logger log = LoggerFactory.getLogger(WebhookOrphans.class);

    private final WebhookInbox inbox;
    private final AuditService audit;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final WebhookInboxProperties properties;
    private final MeterRegistry metrics;

    public WebhookOrphans(WebhookInbox inbox, AuditService audit, TransactionTemplate tx, Clock clock,
                          WebhookInboxProperties properties, OutboxProperties outbox, MeterRegistry metrics) {
        Duration fenetre = fenetreDeReprise(outbox);
        if (properties.orphanAfter().compareTo(fenetre) <= 0) {
            throw new IllegalStateException("nexuspay.webhook-inbox.orphan-after (" + properties.orphanAfter()
                    + ") doit dépasser la fenêtre de reprise de l'outbox (" + fenetre + ") : sinon un webhook serait"
                    + " archivé alors que la référence de son paiement peut encore arriver.");
        }
        this.inbox = inbox;
        this.audit = audit;
        this.tx = tx;
        this.clock = clock;
        this.properties = properties;
        this.metrics = metrics;
    }

    /** Durée maximale pendant laquelle l'outbox peut encore enregistrer la référence d'un paiement. */
    static Duration fenetreDeReprise(OutboxProperties outbox) {
        Duration total = outbox.lease().multipliedBy(outbox.maxAttempts());
        for (int tentative = 1; tentative < outbox.maxAttempts(); tentative++) {
            total = total.plus(outbox.backoff(tentative));
        }
        return total;
    }

    /** @return le nombre de webhooks archivés lors de ce passage */
    public int archiverOrphelins() {
        Instant limite = clock.instant().minus(properties.orphanAfter());
        List<WebhookInbox.EnAttente> candidats = tx.execute(s -> inbox.orphelins(limite, properties.batchSize()));
        int archives = 0;
        for (WebhookInbox.EnAttente w : candidats == null ? List.<WebhookInbox.EnAttente>of() : candidats) {
            if (Boolean.TRUE.equals(tx.execute(s -> archiver(w, limite)))) {
                archives++;
                Counter.builder("nexuspay.webhook.orphans")
                        .description("Webhooks archivés faute de paiement portant leur référence")
                        .tag("provider", w.provider().name())
                        .register(metrics)
                        .increment();
                log.warn("Webhook {} {} (status={}, reçu le {}) archivé sans paiement après {} : à investiguer",
                        w.provider(), w.providerReference(), w.status(), w.receivedAt(), properties.orphanAfter());
            }
        }
        return archives;
    }

    private boolean archiver(WebhookInbox.EnAttente w, Instant limite) {
        // Relu dans la transaction : la référence a pu apparaître depuis la recherche.
        if (!inbox.estOrphelin(w.provider(), w.providerReference(), limite)) {
            return false;
        }
        if (!inbox.retirer(w.provider(), w.providerReference())) {
            return false; // une autre instance l'a traité
        }
        inbox.archiverOrphelin(w, clock.instant());
        audit.record(ACTION, null, "webhook " + w.provider() + " reference=" + w.providerReference() + " status="
                + w.status() + " reçu le " + w.receivedAt() + " : aucun paiement après " + properties.orphanAfter());
        return true;
    }
}
