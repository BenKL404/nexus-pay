package tg.nexuspay.exercices;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import tg.nexuspay.payment.Payment;
import tg.nexuspay.payment.PaymentStatus;
import tg.nexuspay.provider.ProviderCode;

/**
 * Chantier 1 — le temps est devenu une dépendance explicite.
 * <p>
 * Plus un seul {@code Instant.now()} dans {@code src/main} : le temps entre par une {@link Clock}
 * passée en paramètre, ce qui permet à ces tests de le piloter à la milliseconde.
 */
class Exercice1ClockTest {

    private static final Instant T0 = Instant.parse("2026-12-01T10:00:00Z");

    private static Payment unPaiement(Clock horloge) {
        return Payment.create(java.util.UUID.fromString("11111111-1111-1111-1111-111111111111"), 5000, ProviderCode.TMONEY, "+22890123456", "CMD-1", horloge);
    }

    @Test
    void lesHorodatagesViennentDeLHorlogeInjectee() {
        Payment p = unPaiement(TestClock.at(T0));

        assertThat(p.getCreatedAt()).isEqualTo(T0);
        assertThat(p.getUpdatedAt()).isEqualTo(T0);
    }

    @Test
    void completeMetAJourUpdatedAtSansToucherACreatedAt() {
        TestClock horloge = TestClock.at(T0);
        Payment p = unPaiement(horloge);

        horloge.avance(Duration.ofMinutes(5));
        p.complete(PaymentStatus.SUCCESS, horloge);

        assertThat(p.getCreatedAt()).isEqualTo(T0);
        assertThat(p.getUpdatedAt()).isEqualTo(T0.plus(Duration.ofMinutes(5)));
    }

    @Test
    void attachProviderReferenceHorodateAussi() {
        TestClock horloge = TestClock.at(T0);
        Payment p = unPaiement(horloge);

        horloge.avance(Duration.ofSeconds(2));
        p.attachProviderReference("TM-test", horloge);

        assertThat(p.getUpdatedAt()).isEqualTo(T0.plusSeconds(2));
    }

    /**
     * Le contrat de {@link Clock#withZone(ZoneId)} : renvoyer une horloge équivalente dans une autre
     * zone, <em>sans modifier l'originale</em>. Une Clock doit être sûre à partager entre threads.
     */
    @Test
    void withZoneNeModifiePasLHorlogeDOrigine() {
        TestClock horloge = TestClock.at(T0);

        Clock autreZone = horloge.withZone(ZoneId.of("Africa/Lome"));

        assertThat(horloge.getZone()).isEqualTo(ZoneOffset.UTC);
        assertThat(autreZone.getZone()).isEqualTo(ZoneId.of("Africa/Lome"));
        assertThat(autreZone.instant()).isEqualTo(T0);
        assertThat(autreZone).isNotSameAs(horloge);
    }

    /**
     * Bonus — à toi de choisir le comportement, puis de rendre ce test cohérent avec ton choix
     * (le garder, ou l'inverser en documentant pourquoi).
     */
    @Test
    void leTempsNeRemontePas() {
        TestClock horloge = TestClock.at(T0);

        assertThatThrownBy(() -> horloge.avance(Duration.ofMinutes(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
