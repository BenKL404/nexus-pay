package tg.nexuspay.refund;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tg.nexuspay.exercices.FauxOperateur;
import tg.nexuspay.payment.Payment;
import tg.nexuspay.payment.PaymentStatus;
import tg.nexuspay.provider.HttpPaymentProvider;
import tg.nexuspay.provider.ProviderCode;
import tg.nexuspay.provider.ProviderException;

/**
 * Appel de remboursement de l'adaptateur HTTP, contre un {@link FauxOperateur}. Le format reste provisoire (aucune
 * documentation opérateur) ; ce qui est vérifié ne l'est pas : clé d'idempotence = id du remboursement, chemin
 * distinct, montant du remboursement et non du paiement, classement des erreurs partagé avec l'initiation.
 */
class HttpRemboursementTest {

    private static FauxOperateur operateur;
    private static HttpPaymentProvider adaptateur;
    private final ObjectMapper json = new ObjectMapper();

    @BeforeAll
    static void demarrer() throws Exception {
        operateur = new FauxOperateur();
        adaptateur = new HttpPaymentProvider(ProviderCode.TMONEY, operateur.url(), Duration.ofSeconds(1),
                Duration.ofSeconds(2), new ObjectMapper());
    }

    @AfterAll
    static void arreter() {
        operateur.close();
    }

    private static Payment paiementReussi() {
        Payment p = Payment.create(UUID.randomUUID(), 5000, ProviderCode.TMONEY, "+22890123456", "CMD", Clock.systemUTC());
        p.attachProviderReference("TM-" + UUID.randomUUID(), Clock.systemUTC());
        p.complete(PaymentStatus.SUCCESS, Clock.systemUTC());
        return p;
    }

    private static Refund remboursement(Payment p, long montant) {
        return Refund.create(p.getId(), p.getMerchantId(), montant, "motif", UUID.randomUUID().toString(), "h",
                Clock.systemUTC());
    }

    @Test
    void envoieLeRemboursementAvecSaCleDIdempotence() throws Exception {
        Payment p = paiementReussi();
        Refund r = remboursement(p, 1500);
        operateur.pour(r.getId().toString(), FauxOperateur.accepte("TMR-42"));

        assertThat(adaptateur.refund(p, r)).isEqualTo("TMR-42");

        FauxOperateur.Requete requete = operateur.recuesPour(r.getId().toString()).getFirst();
        assertThat(requete.methode()).isEqualTo("POST");
        assertThat(requete.chemin()).isEqualTo("/refunds");
        JsonNode corps = json.readTree(requete.corps());
        assertThat(corps.get("refundId").asText()).isEqualTo(r.getId().toString());
        assertThat(corps.get("paymentId").asText()).isEqualTo(p.getId().toString());
        assertThat(corps.get("providerReference").asText()).isEqualTo(p.getProviderReference());
        assertThat(corps.get("amount").asLong()).isEqualTo(1500);
        // Ni le numéro du payeur ni le motif libre du marchand ne partent chez l'opérateur.
        assertThat(requete.corps()).doesNotContain("22890123456").doesNotContain("motif");
    }

    @Test
    void classementDesErreurs() {
        Payment p = paiementReussi();
        Refund refuse = remboursement(p, 1000);
        Refund indisponible = remboursement(p, 1000);
        operateur.pour(refuse.getId().toString(), FauxOperateur.repond(422, "{\"error\":\"solde insuffisant\"}"));
        operateur.pour(indisponible.getId().toString(), FauxOperateur.repond(503, ""));

        assertThatThrownBy(() -> adaptateur.refund(p, refuse)).isInstanceOf(ProviderException.Rejected.class);
        assertThatThrownBy(() -> adaptateur.refund(p, indisponible)).isInstanceOf(ProviderException.Transient.class);
    }
}
