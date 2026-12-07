package tg.nexuspay.provider;

import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tg.nexuspay.payment.Payment;

/**
 * Simulateur Flooz (Moov Money) : renvoie une référence sans appeler de vraie API.
 */
@Component
@ConditionalOnProperty(prefix = "nexuspay.operators.flooz", name = "mode", havingValue = "mock",
        matchIfMissing = true)
public class MockFloozProvider implements PaymentProvider {

    @Override
    public ProviderCode code() {
        return ProviderCode.FLOOZ;
    }

    @Override
    public String initiate(Payment payment) {
        return "FZ-" + UUID.randomUUID();
    }

    @Override
    public String refund(Payment payment, tg.nexuspay.refund.Refund refund) {
        return "FLR-" + UUID.randomUUID();
    }
}
