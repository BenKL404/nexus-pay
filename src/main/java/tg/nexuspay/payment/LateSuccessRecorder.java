package tg.nexuspay.payment;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tg.nexuspay.audit.AuditEventRepository;
import tg.nexuspay.audit.AuditService;
import tg.nexuspay.provider.ProviderCode;

/**
 * Anomalie : l'opérateur confirme un paiement que Nexus Pay a déjà fait expirer, ou que le marchand a annulé.
 * <p>
 * Le client a donc été débité, mais le paiement reste FAILED : un statut final ne change jamais (promesse
 * faite aux intégrateurs), et le marchand a peut-être déjà annulé la commande. Le client doit être
 * remboursé par l'équipe Nexus Pay, l'API ne sachant pas rembourser. Ce composant rend l'anomalie
 * impossible à manquer : trace d'audit, compteur {@code nexuspay_payments_late_success_total}, journal ERROR.
 * <p>
 * <b>Transaction séparée</b> ({@code REQUIRES_NEW}) : l'appelant répond 409 à l'opérateur en levant une
 * exception, qui annule sa transaction. Écrite dans la même, la trace d'anomalie serait annulée avec elle.
 * La trace n'est écrite qu'une fois par paiement, même si l'opérateur renvoie le webhook.
 */
@Component
public class LateSuccessRecorder {

    public static final String ACTION = "LATE_SUCCESS_AFTER_EXPIRY";
    public static final String ACTION_ANNULATION = "LATE_SUCCESS_AFTER_CANCELLATION";

    private static final Logger log = LoggerFactory.getLogger(LateSuccessRecorder.class);

    private final AuditService audit;
    private final AuditEventRepository auditEvents;
    private final MeterRegistry metrics;
    private final TransactionTemplate nouvelleTransaction;

    public LateSuccessRecorder(AuditService audit, AuditEventRepository auditEvents, MeterRegistry metrics,
                               PlatformTransactionManager transactions) {
        this.audit = audit;
        this.auditEvents = auditEvents;
        this.metrics = metrics;
        this.nouvelleTransaction = new TransactionTemplate(transactions);
        this.nouvelleTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public void signaler(Payment payment, ProviderCode provider) {
        Boolean premiereFois = nouvelleTransaction.execute(s -> {
            boolean expire = payment.getExpiredAt() != null;
            String action = expire ? ACTION : ACTION_ANNULATION;
            if (auditEvents.existsByPaymentIdAndAction(payment.getId(), action)) {
                return false;
            }
            audit.record(action, payment.getId(), "SUCCESS reçu de " + provider + " après "
                    + (expire ? "expiration le " + payment.getExpiredAt() : "annulation le " + payment.getCancelledAt())
                    + " : client débité, paiement maintenu FAILED, remboursement manuel nécessaire");
            return true;
        });
        if (Boolean.TRUE.equals(premiereFois)) {
            Counter.builder("nexuspay.payments.late.success")
                    .description("Paiements confirmés par l'opérateur après leur expiration ou annulation (remboursement manuel)")
                    .tag("provider", provider.name())
                    .register(metrics)
                    .increment();
            log.error("Paiement {} confirmé par {} après son {} : client débité, paiement FAILED. "
                    + "Remboursement manuel nécessaire.", payment.getId(), provider,
                    payment.getExpiredAt() != null ? "expiration" : "annulation");
        }
    }
}
