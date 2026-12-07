package tg.nexuspay.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import tg.nexuspay.payment.Payment;
import tg.nexuspay.payment.PaymentStatus;
import tg.nexuspay.provider.ProviderCode;

/** La comparaison seule, sans base : un cas par type d'écart, plus le passage de minuit. */
class RapprocheurTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2030-01-10T12:00:00Z"), ZoneOffset.UTC);

    private static Payment paiement(String reference, PaymentStatus statut, long montant) {
        Payment p = Payment.create(null, montant, ProviderCode.TMONEY, "+22890123456", "R", CLOCK);
        p.attachProviderReference(reference, CLOCK);
        if (statut != PaymentStatus.PENDING) {
            p.complete(statut, CLOCK);
        }
        return p;
    }

    private static LigneReleve ligne(String reference, PaymentStatus statut, long montant) {
        return new LigneReleve(reference, statut, montant, Instant.parse("2030-01-10T12:00:00Z"));
    }

    private static Function<String, Optional<Payment>> index(Payment... paiements) {
        Map<String, Payment> parRef = Stream.of(paiements).collect(Collectors.toMap(Payment::getProviderReference, p -> p));
        return r -> Optional.ofNullable(parRef.get(r));
    }

    @Test
    void releveIdentiqueNeDonneAucunEcart() {
        Payment p = paiement("R1", PaymentStatus.SUCCESS, 5000);
        assertThat(Rapprocheur.comparer(List.of(p), List.of(ligne("R1", PaymentStatus.SUCCESS, 5000)), List.of(), index(p)))
                .isEmpty();
    }

    @Test
    void chaqueTypeDEcartEstDetecte() {
        Payment statut = paiement("STATUT", PaymentStatus.SUCCESS, 5000);
        Payment montant = paiement("MONTANT", PaymentStatus.SUCCESS, 5000);
        Payment absent = paiement("ABSENT", PaymentStatus.FAILED, 7000);
        Payment doublon = paiement("DOUBLON", PaymentStatus.SUCCESS, 1000);

        List<Ecart> ecarts = Rapprocheur.comparer(List.of(statut, montant, absent, doublon), List.of(
                ligne("STATUT", PaymentStatus.FAILED, 5000),
                ligne("MONTANT", PaymentStatus.SUCCESS, 4000),
                ligne("INCONNUE", PaymentStatus.SUCCESS, 2500),
                ligne("DOUBLON", PaymentStatus.SUCCESS, 1000),
                ligne("DOUBLON", PaymentStatus.SUCCESS, 1000)), List.of(), index(statut, montant, absent, doublon));

        assertThat(ecarts).containsExactlyInAnyOrder(
                new Ecart(Ecart.Type.STATUT_DIFFERENT, "STATUT", statut.getId(), PaymentStatus.SUCCESS, PaymentStatus.FAILED, null, null),
                new Ecart(Ecart.Type.MONTANT_DIFFERENT, "MONTANT", montant.getId(), null, null, 5000L, 4000L),
                new Ecart(Ecart.Type.ABSENT_CHEZ_NOUS, "INCONNUE", null, null, PaymentStatus.SUCCESS, null, 2500L),
                new Ecart(Ecart.Type.ABSENT_CHEZ_OPERATEUR, "ABSENT", absent.getId(), PaymentStatus.FAILED, null, 7000L, null),
                new Ecart(Ecart.Type.DOUBLON_RELEVE, "DOUBLON", doublon.getId(), null, PaymentStatus.SUCCESS, null, 1000L));
    }

    @Test
    void passageDeMinuitNEstPasUnEcart() {
        // Créé le jour J à 23 h 59, porté au relevé de J+1.
        Payment tardif = paiement("TARDIF", PaymentStatus.SUCCESS, 5000);
        // Créé la veille au soir, porté au relevé de J : trouvé par la recherche toutes dates confondues.
        Payment veille = paiement("VEILLE", PaymentStatus.SUCCESS, 3000);

        assertThat(Rapprocheur.comparer(List.of(tardif), List.of(ligne("VEILLE", PaymentStatus.SUCCESS, 3000)),
                List.of(ligne("TARDIF", PaymentStatus.SUCCESS, 5000)), index(tardif, veille))).isEmpty();
    }
}
