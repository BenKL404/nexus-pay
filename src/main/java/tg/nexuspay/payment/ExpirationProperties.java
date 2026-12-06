package tg.nexuspay.payment;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Expiration des paiements restés PENDING ({@code nexuspay.expiration.*}).
 *
 * @param delay     durée après la création au-delà de laquelle un paiement transmis mais non validé expire.
 *                  Volontairement large (30 min) : le délai de validation côté opérateur n'est pas documenté,
 *                  et plus il est court, plus une validation tardive du client devient probable
 * @param batchSize paiements expirés au plus par passage
 */
@ConfigurationProperties(prefix = "nexuspay.expiration")
public record ExpirationProperties(
        @DefaultValue("PT30M") Duration delay,
        @DefaultValue("100") int batchSize) {

    public ExpirationProperties {
        if (delay.isNegative() || delay.isZero()) {
            throw new IllegalArgumentException("nexuspay.expiration.delay doit être positif : " + delay);
        }
    }
}
