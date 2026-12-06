package tg.nexuspay.exercices;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import tg.nexuspay.common.Hashing;
import tg.nexuspay.outbox.OutboxDispatcher;
import tg.nexuspay.payment.PaymentMetrics;
import tg.nexuspay.payment.PaymentStatus;
import tg.nexuspay.provider.ProviderCode;
import tg.nexuspay.outbox.OutboxDispatcher.Outcome;

/**
 * Chantier 8 — métriques Prometheus.
 * <p>
 * {@code @AutoConfigureObservability} : dans un {@code @SpringBootTest}, Spring Boot remplace par défaut
 * les registres d'export (Prometheus…) par un registre en mémoire, et {@code /actuator/prometheus}
 * n'existe pas. Cette annotation rétablit la configuration réelle.
 * <p>
 * <b>Vrai serveur</b> ({@code RANDOM_PORT}) : la supervision est sur un port séparé
 * ({@code management.server.port}), servi par un second serveur que MockMvc ne voit pas. On la lit donc en
 * HTTP. En mode {@code RANDOM_PORT}, Spring Boot tire aussi le port de supervision au hasard dès qu'il
 * diffère de celui de l'API : pas de conflit avec le 8081 de la machine.
 * <p>
 * Le test ne fixe <b>pas</b> lui-même {@code management.server.port} : une première version le faisait, et
 * serait restée verte si la configuration de production avait perdu son port séparé.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@org.springframework.context.annotation.Import(tg.nexuspay.AuthentificationDeTest.class)
@AutoConfigureObservability
class Exercice8MetriquesTest {

    @Autowired
    MockMvc mvc;

    @LocalServerPort
    int portApi;

    @LocalManagementPort
    int portSupervision;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> lire(int port, String chemin) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + chemin)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private String collecte() throws Exception {
        HttpResponse<String> r = lire(portSupervision, "/actuator/prometheus");
        assertThat(r.statusCode()).as("/actuator/prometheus sur le port de supervision").isEqualTo(200);
        return r.body();
    }

    /** La protection elle-même : sur le port de l'API, la supervision n'existe pas. */
    @Test
    void laSupervisionNEstPasServieSurLePortDeLApi() throws Exception {
        assertThat(portSupervision).isNotEqualTo(portApi);
        assertThat(lire(portApi, "/actuator/prometheus").statusCode()).isEqualTo(404);
        assertThat(lire(portApi, "/actuator/health").statusCode()).isEqualTo(404);
        assertThat(lire(portSupervision, "/actuator/health").statusCode()).isEqualTo(200);
    }

    @Autowired
    MeterRegistry metrics;

    @Autowired
    OutboxDispatcher dispatcher;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    PaymentMetrics paymentMetrics;

    @Autowired
    TransactionTemplate tx;

    private double compteur(String nom, String... etiquettes) {
        Counter c = metrics.find(nom).tags(etiquettes).counter();
        return c == null ? 0 : c.count();
    }

    private long chrono(String nom, String... etiquettes) {
        Timer t = metrics.find(nom).tags(etiquettes).timer();
        return t == null ? 0 : t.count();
    }

    private void creer(String cle) throws Exception {
        mvc.perform(post("/api/v1/payments")
                .header("Idempotency-Key", cle)
                .contentType("application/json")
                .content("""
                        {"amount": 5000, "provider": "TMONEY", "payerPhone": "+22890123456", "merchantReference": "MET-%s"}
                        """.formatted(cle)));
    }

    private List<Outcome> toutDispatcher() {
        List<Outcome> tous = new ArrayList<>();
        List<Outcome> lot;
        while (!(lot = dispatcher.dispatchDue()).isEmpty()) {
            tous.addAll(lot);
        }
        return tous;
    }

    @Test
    void uneCreationEstCompteeUneFoisEtUnRejeuJamais() throws Exception {
        double avant = compteur("nexuspay.payments", "provider", "TMONEY");
        String cle = UUID.randomUUID().toString();

        creer(cle);
        creer(cle); // rejeu idempotent

        assertThat(compteur("nexuspay.payments", "provider", "TMONEY")).isEqualTo(avant + 1);
    }

    /**
     * Le dispatcher traite aussi les tâches laissées par d'autres tests. On ne compare donc pas les
     * compteurs à une valeur fixe, mais au nombre exact de résultats qu'il a renvoyés.
     */
    @Test
    void lesResultatsDuDispatcherEtLesAppelsOperateurSontComptes() throws Exception {
        toutDispatcher(); // repartir d'une outbox vide
        double initiesAvant = compteur("nexuspay.outbox.outcomes", "outcome", "initiated");
        long appelsAvant = chrono("nexuspay.provider.calls", "provider", "TMONEY", "result", "success");

        creer(UUID.randomUUID().toString());
        creer(UUID.randomUUID().toString());
        List<Outcome> resultats = toutDispatcher();

        long inities = resultats.stream().filter(o -> o instanceof Outcome.Initiated).count();
        assertThat(inities).isEqualTo(2);
        assertThat(compteur("nexuspay.outbox.outcomes", "outcome", "initiated")).isEqualTo(initiesAvant + inities);
        assertThat(chrono("nexuspay.provider.calls", "provider", "TMONEY", "result", "success"))
                .isEqualTo(appelsAvant + inities);
    }

    /** La jauge doit dire exactement ce que dit la base, au moment où on la lit. */
    @Test
    void laJaugeDArriereCorrespondALaBase() throws Exception {
        creer(UUID.randomUUID().toString());

        long enBase = jdbc.queryForObject(
                "SELECT COUNT(*) FROM outbox_tasks WHERE status IN ('PENDING', 'IN_PROGRESS')", Long.class);
        assertThat(enBase).isPositive();
        assertThat(metrics.get("nexuspay.outbox.backlog").gauge().value()).isEqualTo(enBase);
        assertThat(metrics.get("nexuspay.outbox.oldest.age").gauge().value()).isGreaterThanOrEqualTo(0);
    }

    @Test
    void lePointDeCollecteExposeLesMetriquesAuFormatPrometheus() throws Exception {
        creer(UUID.randomUUID().toString());
        toutDispatcher();

        String collecte = collecte();

        assertThat(collecte)
                .contains("nexuspay_payments_total{provider=\"TMONEY\"}")
                .contains("nexuspay_outbox_outcomes_total{")
                .contains("nexuspay_provider_calls_seconds_count{")
                .contains("nexuspay_outbox_backlog ")
                .contains("nexuspay_outbox_oldest_age_seconds ");
    }

    @Autowired
    org.springframework.core.env.Environment environnement;

    /**
     * Garde-fou : la configuration de production doit être chargée en test. Jusqu'au chantier 8, le
     * fichier de test portait le même nom ({@code application.yml}) et la masquait ; ce test aurait
     * échoué. Vérifié en renommant de nouveau le fichier de test.
     */
    @Test
    void laConfigurationDeProductionEstChargeeEnTest() {
        assertThat(environnement.getProperty("spring.application.name")).isEqualTo("nexus-pay");
        assertThat(environnement.getProperty("nexuspay.outbox.lease")).isEqualTo("PT30S");
        assertThat(environnement.getProperty("nexuspay.outbox.scheduling-enabled")).isEqualTo("false");
    }

    private static final Pattern ETIQUETTE = Pattern.compile("(\\w+)=\"([^\"]*)\"");
    private static final Pattern UUID_ = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-");
    private static final Pattern TELEPHONE = Pattern.compile("\\+?228\\d{6,}|\\b\\d{8}\\b");

    /**
     * Garde-fou de cardinalité et de confidentialité : aucune étiquette d'une métrique {@code nexuspay_*}
     * ne doit contenir un identifiant (UUID) ni un numéro de téléphone. Une étiquette par paiement
     * ferait exploser le nombre de séries chez Prometheus, et un numéro serait une fuite.
     */
    @Test
    void aucuneEtiquetteNeContientDIdentifiantNiDeNumero() throws Exception {
        creer(UUID.randomUUID().toString());
        toutDispatcher();
        String collecte = collecte();

        List<String> fautes = new ArrayList<>();
        int verifiees = 0;
        for (String ligne : collecte.lines().filter(l -> l.startsWith("nexuspay_")).toList()) {
            Matcher m = ETIQUETTE.matcher(ligne);
            while (m.find()) {
                // le / quantile : bornes des histogrammes, valeurs fixes générées par Micrometer
                // (« 0.01258291 » contient 8 chiffres d'affilée et ressemblerait sinon à un numéro).
                if (m.group(1).equals("le") || m.group(1).equals("quantile")) {
                    continue;
                }
                verifiees++;
                String valeur = m.group(2);
                if (UUID_.matcher(valeur).find() || TELEPHONE.matcher(valeur).find()) {
                    fautes.add(ligne);
                }
            }
        }
        assertThat(verifiees).as("étiquettes examinées").isPositive();
        assertThat(fautes).isEmpty();
    }

    // --- Métriques métier ajoutées pour le tableau de bord ----------------------------------------

    private String creerEtLire(String cle, long montant) throws Exception {
        String r = mvc.perform(post("/api/v1/payments")
                        .header("Idempotency-Key", cle)
                        .contentType("application/json")
                        .content("""
                                {"amount": %d, "provider": "TMONEY", "payerPhone": "+22890123456", "merchantReference": "MET-%s"}
                                """.formatted(montant, cle)))
                .andReturn().getResponse().getContentAsString();
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(r).get("id").asText();
    }

    @Test
    void leMontantDesPaiementsCreesEstEnregistre() throws Exception {
        DistributionSummary avant = metrics.find("nexuspay.payments.amount").tag("provider", "TMONEY").summary();
        long nAvant = avant == null ? 0 : avant.count();
        double totalAvant = avant == null ? 0 : avant.totalAmount();

        creerEtLire(UUID.randomUUID().toString(), 12_500);

        DistributionSummary apres = metrics.get("nexuspay.payments.amount").tag("provider", "TMONEY").summary();
        assertThat(apres.count()).isEqualTo(nAvant + 1);
        assertThat(apres.totalAmount()).isEqualTo(totalAvant + 12_500);
    }

    /** Parcours réel : création, envoi à l'opérateur, webhook SUCCESS signé → une issue finale comptée. */
    @Test
    void lIssueFinaleDUnPaiementEstCompteeAuWebhook() throws Exception {
        String id = creerEtLire(UUID.randomUUID().toString(), 3_000);
        toutDispatcher();
        String reference = jdbc.queryForObject("SELECT provider_reference FROM payments WHERE id = ?", String.class,
                UUID.fromString(id));
        double avant = compteur("nexuspay.payments.completed", "provider", "TMONEY", "status", "SUCCESS", "origin", "webhook");

        String corps = "{\"providerReference\": \"" + reference + "\", \"status\": \"SUCCESS\"}";
        mvc.perform(post("/api/v1/webhooks/tmoney")
                .header("X-NexusPay-Signature", Hashing.hmacSha256Hex("test-tmoney-secret", corps.getBytes(StandardCharsets.UTF_8)))
                .contentType("application/json").content(corps));

        assertThat(compteur("nexuspay.payments.completed", "provider", "TMONEY", "status", "SUCCESS", "origin", "webhook"))
                .isEqualTo(avant + 1);
    }

    /**
     * La règle « compter après le commit » : une issue finale enregistrée dans une transaction ensuite
     * annulée ne doit pas être comptée. Vérifié par sabotage : en comptant immédiatement, ce test échoue.
     */
    @Test
    void uneIssueFinaleDansUneTransactionAnnuleeNEstPasComptee() {
        String[] etiquettes = {"provider", "FLOOZ", "status", "FAILED", "origin", "abandon_outbox"};
        double avant = compteur("nexuspay.payments.completed", etiquettes);

        tx.executeWithoutResult(s -> {
            paymentMetrics.termine(ProviderCode.FLOOZ, PaymentStatus.FAILED, PaymentMetrics.Origine.ABANDON_OUTBOX);
            s.setRollbackOnly();
        });
        assertThat(compteur("nexuspay.payments.completed", etiquettes)).as("transaction annulée").isEqualTo(avant);

        tx.executeWithoutResult(s ->
                paymentMetrics.termine(ProviderCode.FLOOZ, PaymentStatus.FAILED, PaymentMetrics.Origine.ABANDON_OUTBOX));
        assertThat(compteur("nexuspay.payments.completed", etiquettes)).as("transaction validée").isEqualTo(avant + 1);
    }

    @Test
    void laJaugeDAttenteDuClientCorrespondALaBase() throws Exception {
        creerEtLire(UUID.randomUUID().toString(), 1_000);
        toutDispatcher();

        long enBase = jdbc.queryForObject("SELECT COUNT(*) FROM payments WHERE status = 'PENDING' AND provider = 'TMONEY'"
                + " AND provider_reference IS NOT NULL", Long.class);
        assertThat(enBase).isPositive();
        assertThat(metrics.get("nexuspay.payments.awaiting.customer").tag("provider", "TMONEY").gauge().value())
                .isEqualTo(enBase);
    }

    /** Sans histogramme, Grafana ne peut afficher qu'une moyenne, qui cache les lenteurs. */
    @Test
    void lesHistogrammesSontPubliesPourLesPercentiles() throws Exception {
        creerEtLire(UUID.randomUUID().toString(), 2_000);
        toutDispatcher();

        assertThat(collecte())
                .contains("nexuspay_provider_calls_seconds_bucket{")
                .contains("http_server_requests_seconds_bucket{")
                .contains("nexuspay_payments_amount_xof_bucket{");
    }
}
