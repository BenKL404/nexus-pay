package tg.nexuspay.provider;

import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tg.nexuspay.payment.Payment;

/**
 * Simulateur T-Money : renvoie une référence sans appeler de vraie API.
 * À remplacer par un vrai client HTTP quand les accès sandbox seront disponibles.
 */
@Component
@ConditionalOnProperty(prefix = "nexuspay.operators.tmoney", name = "mode", havingValue = "mock",
        matchIfMissing = true)
public class MockTMoneyProvider implements PaymentProvider {

    @Override
    public ProviderCode code() {
        return ProviderCode.TMONEY;
    }

    @Override
    public String initiate(Payment payment) {
        return "TM-" + UUID.randomUUID();
    }

    @Override
    public String refund(Payment payment, tg.nexuspay.refund.Refund refund) {
        return "TMR-" + UUID.randomUUID();
    }
}
