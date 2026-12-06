package tg.nexuspay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import tg.nexuspay.common.BusinessException;
import tg.nexuspay.payment.Payment;
import tg.nexuspay.payment.PaymentStatus;
import tg.nexuspay.provider.ProviderCode;

class PaymentTest {

    /** Une horloge figée suffit ici : aucun de ces tests n'a besoin que le temps avance. */
    private static final Clock HORLOGE =
            Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);

    @Test
    void nouveauPaiementEstEnAttenteEnXof() {
        Payment p = Payment.create(java.util.UUID.fromString("11111111-1111-1111-1111-111111111111"), 5000, ProviderCode.TMONEY, "+22890123456", "CMD-1", HORLOGE);
        assertThat(p.getStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(p.getCurrency()).isEqualTo("XOF");
    }

    @Test
    void montantNulOuNegatifRefuse() {
        assertThatThrownBy(() -> Payment.create(java.util.UUID.fromString("11111111-1111-1111-1111-111111111111"), 0, ProviderCode.FLOOZ, "+22896123456", "CMD-1", HORLOGE))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> Payment.create(java.util.UUID.fromString("11111111-1111-1111-1111-111111111111"), -100, ProviderCode.FLOOZ, "+22896123456", "CMD-1", HORLOGE))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void unStatutFinalNeChangePlus() {
        Payment p = Payment.create(java.util.UUID.fromString("11111111-1111-1111-1111-111111111111"), 5000, ProviderCode.TMONEY, "+22890123456", "CMD-1", HORLOGE);
        p.complete(PaymentStatus.SUCCESS, HORLOGE);
        assertThatThrownBy(() -> p.complete(PaymentStatus.FAILED, HORLOGE))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void onNeRevientPasAPending() {
        Payment p = Payment.create(java.util.UUID.fromString("11111111-1111-1111-1111-111111111111"), 5000, ProviderCode.TMONEY, "+22890123456", "CMD-1", HORLOGE);
        assertThatThrownBy(() -> p.complete(PaymentStatus.PENDING, HORLOGE))
                .isInstanceOf(BusinessException.class);
    }
}
