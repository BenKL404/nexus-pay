package tg.nexuspay.exercices;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tg.nexuspay.payment.Payment;
import tg.nexuspay.provider.HttpPaymentProvider;
import tg.nexuspay.provider.ProviderCode;
import tg.nexuspay.provider.ProviderException;

/**
 * Chantier 6 — client HTTP vers l'opérateur : contrat envoyé, classement des erreurs, délais.
 * <p>
 * Pas de contexte Spring : le client est construit à la main et pointé vers un {@link FauxOperateur}.
 */
class Exercice6ClientHttpTest {

    private static final Duration DELAI = Duration.ofMillis(500);
    private static final Clock HORLOGE = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);
    private static final String TELEPHONE = "+22890123456";

    private FauxOperateur operateur;
    private HttpPaymentProvider client;
    private Payment paiement;
    private String cle;

    @BeforeEach
    void demarrer() throws Exception {
        operateur = new FauxOperateur();
        client = new HttpPaymentProvider(ProviderCode.TMONEY, operateur.url(), Duration.ofMillis(500), DELAI,
                new ObjectMapper());
        paiement = Payment.create(java.util.UUID.fromString("11111111-1111-1111-1111-111111111111"), 5000, ProviderCode.TMONEY, TELEPHONE, "CMD-42", HORLOGE);
        cle = paiement.getId().toString();
    }

    @AfterEach
    void arreter() {
        operateur.close();
    }

    @Test
    void envoieLeContratAttenduEtRenvoieLaReference() throws Exception {
        operateur.pour(cle, FauxOperateur.accepte("TM-OK-1"));

        assertThat(client.initiate(paiement)).isEqualTo("TM-OK-1");

        FauxOperateur.Requete recue = operateur.recuesPour(cle).getFirst();
        assertThat(recue.methode()).isEqualTo("POST");
        assertThat(recue.chemin()).isEqualTo("/payments");
        assertThat(recue.entete("Content-Type")).isEqualTo("application/json");
        JsonNode corps = new ObjectMapper().readTree(recue.corps());
        assertThat(corps.get("paymentId").asText()).isEqualTo(cle);
        assertThat(corps.get("amount").asLong()).isEqualTo(5000);
        assertThat(corps.get("currency").asText()).isEqualTo("XOF");
        assertThat(corps.get("merchantReference").asText()).isEqualTo("CMD-42");
    }

    /** La promesse du chantier 5 : l'id du paiement voyage comme clé d'idempotence, à chaque tentative. */
    @Test
    void chaqueTentativeEnvoieLaMemeCleDIdempotence() {
        operateur.pour(cle, FauxOperateur.repond(503, ""));

        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> client.initiate(paiement)).isInstanceOf(ProviderException.Transient.class);
        }

        assertThat(operateur.recuesPour(cle)).hasSize(3)
                .allSatisfy(r -> assertThat(r.entete("Idempotency-Key")).isEqualTo(cle));
    }

    @ParameterizedTest(name = "HTTP {0} -> à réessayer")
    @ValueSource(ints = {500, 502, 503, 504, 429, 408, 401, 403})
    void lesErreursTemporairesSontAReessayer(int statut) {
        operateur.pour(cle, FauxOperateur.repond(statut, "{}"));

        assertThatThrownBy(() -> client.initiate(paiement))
                .isInstanceOf(ProviderException.Transient.class)
                .hasMessageContaining(String.valueOf(statut));
    }

    @ParameterizedTest(name = "HTTP {0} -> refus définitif")
    @ValueSource(ints = {400, 404, 409, 422, 302})
    void lesRefusSontDefinitifs(int statut) {
        operateur.pour(cle, FauxOperateur.repond(statut, "{}"));

        assertThatThrownBy(() -> client.initiate(paiement))
                .isInstanceOf(ProviderException.Rejected.class)
                .hasMessageContaining(String.valueOf(statut));
    }

    @Test
    void uneReponse2xxSansReferenceEstAReessayer() {
        operateur.pour(cle, FauxOperateur.repond(200, "{\"status\":\"ok\"}"));

        assertThatThrownBy(() -> client.initiate(paiement))
                .isInstanceOf(ProviderException.Transient.class)
                .hasMessageContaining("sans référence");
    }

    @Test
    void unOperateurInjoignableEstAReessayer() {
        operateur.close(); // plus personne n'écoute sur ce port

        assertThatThrownBy(() -> client.initiate(paiement)).isInstanceOf(ProviderException.Transient.class);
    }

    @Test
    void unOperateurMuetEstCoupeAuBoutDuDelai() {
        operateur.pour(cle, FauxOperateur.silencieux(3_000));

        long debut = System.nanoTime();
        Throwable erreur = catchThrowable(() -> client.initiate(paiement));
        long ecoule = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - debut);

        assertThat(erreur).isInstanceOf(ProviderException.Transient.class);
        assertThat(ecoule).as("coupé vers 500 ms, pas après 3 s").isLessThan(1_500);
    }

    /**
     * Le cas qui justifie le délai global. Le serveur envoie un octet toutes les 50 ms pendant 4 s :
     * jamais assez de silence pour que {@code HttpRequest.timeout} se déclenche. Seul le
     * {@code get(deadline)} + {@code cancel(true)} coupe l'appel — et le serveur doit voir la coupure.
     */
    @Test
    void unOperateurQuiRepondGoutteAGoutteEstCoupeEtLaConnexionFermee() throws Exception {
        AtomicInteger ecrits = new AtomicInteger();
        operateur.pour(cle, FauxOperateur.goutteAGoutte(80, 50, ecrits));

        long debut = System.nanoTime();
        Throwable erreur = catchThrowable(() -> client.initiate(paiement));
        long ecoule = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - debut);

        assertThat(erreur).isInstanceOf(ProviderException.Transient.class).hasMessageContaining("délai global");
        assertThat(ecoule).as("coupé vers 500 ms, pas après 4 s").isLessThan(1_500);

        Thread.sleep(1_000); // le temps que le serveur tente d'écrire dans la connexion fermée
        int avant = ecrits.get();
        Thread.sleep(500);
        assertThat(ecrits.get()).as("le serveur a cessé d'écrire : connexion réellement fermée").isEqualTo(avant);
        assertThat(avant).as("loin des 80 octets prévus").isLessThan(80);
    }

    /** Les messages d'erreur finissent dans les journaux, l'outbox et l'audit : jamais le numéro du payeur. */
    @Test
    void unMessageDErreurNeRecopiePasLeCorpsDeLaReponse() {
        operateur.pour(cle, FauxOperateur.repond(400,
                "{\"error\":\"numéro " + TELEPHONE + " non abonné\"}"));

        Throwable erreur = catchThrowable(() -> client.initiate(paiement));

        assertThat(erreur).isInstanceOf(ProviderException.Rejected.class);
        assertThat(erreur.getMessage()).doesNotContain(TELEPHONE).doesNotContain("90123456");
    }

    @Test
    void uneBarreFinaleDansLUrlDeBaseNeDoubleLePasChemin() throws Exception {
        HttpPaymentProvider avecBarre = new HttpPaymentProvider(ProviderCode.TMONEY,
                URI.create(operateur.url() + "/"), Duration.ofMillis(500), DELAI, new ObjectMapper());
        operateur.pour(cle, FauxOperateur.accepte("TM-OK-2"));

        avecBarre.initiate(paiement);

        assertThat(operateur.recuesPour(cle).getFirst().chemin()).isEqualTo("/payments");
    }
}
