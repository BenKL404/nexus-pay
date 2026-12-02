package tg.nexuspay.exercices;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import io.micrometer.core.instrument.Counter;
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
import tg.nexuspay.outbox.OutboxDispatcher;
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
}
