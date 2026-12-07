package tg.nexuspay.payment;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tg.nexuspay.provider.ProviderCode;

/**
 * Métriques métier des paiements : montants, issue finale, attente du client.
 * <p>
 * <b>Compter après le commit.</b> Un paiement devient final à trois endroits (webhook, webhook anticipé,
 * abandon par l'outbox), tous à l'intérieur d'une transaction. Si elle est annulée ensuite, le compteur
 * ne doit pas avoir bougé. {@link #termine} enregistre donc l'incrément comme une action
 * {@code afterCommit} : Spring l'exécute seulement si la transaction est validée. Hors transaction, il
 * compte tout de suite.
 * <p>
 * Étiquettes à valeurs fixes uniquement (opérateur, statut, origine) : jamais d'identifiant.
 */
@Component
public class PaymentMetrics implements MeterBinder {

    private static final Logger log = LoggerFactory.getLogger(PaymentMetrics.class);

    /** D'où vient le statut final d'un paiement. */
    public enum Origine {
        WEBHOOK("webhook"),
        WEBHOOK_ANTICIPE("webhook_anticipe"),
        ABANDON_OUTBOX("abandon_outbox"),
        EXPIRATION("expiration"),
        ANNULATION("annulation");

        private final String etiquette;

        Origine(String etiquette) {
            this.etiquette = etiquette;
        }
    }

    private final MeterRegistry registry;
    private final PaymentRepository payments;

    public PaymentMetrics(MeterRegistry registry, PaymentRepository payments) {
        this.registry = registry;
        this.payments = payments;
    }

    /** Montant d'un paiement créé. Appelé après le commit (par le contrôleur). */
    public void cree(ProviderCode provider, long montant) {
        DistributionSummary.builder("nexuspay.payments.amount")
                .description("Montant des paiements créés, en francs CFA")
                .baseUnit("xof")
                .tag("provider", provider.name())
                // Histogramme : permet la médiane et les percentiles des montants dans Grafana.
                .publishPercentileHistogram()
                .minimumExpectedValue(100.0)
                .maximumExpectedValue(5_000_000.0)
                .register(registry)
                .record(montant);
    }

    /** Un paiement vient de passer en SUCCESS ou FAILED. Compté seulement si la transaction est validée. */
    public void termine(ProviderCode provider, PaymentStatus statut, Origine origine) {
        Runnable compter = () -> Counter.builder("nexuspay.payments.completed")
                .description("Paiements arrivés à leur statut final")
                .tag("provider", provider.name())
                .tag("status", statut.name())
                .tag("origin", origine.etiquette)
                .register(registry)
                .increment();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    compter.run();
                }
            });
        } else {
            compter.run();
        }
    }

    /**
     * Paiements transmis à l'opérateur mais pas encore validés par le client : la demande est sur son
     * téléphone. Une valeur qui grandit signale des clients qui ne valident pas (ou des webhooks perdus).
     */
    @Override
    public void bindTo(MeterRegistry registry) {
        for (ProviderCode provider : ProviderCode.values()) {
            Gauge.builder("nexuspay.payments.awaiting.customer", this, m -> m.enAttenteClient(provider))
                    .description("Paiements transmis à l'opérateur, en attente de validation par le client")
                    .tag("provider", provider.name())
                    .register(registry);
        }
    }

    double enAttenteClient(ProviderCode provider) {
        try {
            return payments.countAwaitingCustomer(provider);
        } catch (RuntimeException e) {
            log.warn("Jauge nexuspay.payments.awaiting.customer indisponible : {}", e.toString());
            return Double.NaN;
        }
    }
}
