package tg.nexuspay.exercices;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tg.nexuspay.outbox.OutboxDispatcher;
import tg.nexuspay.payment.Payment;
import tg.nexuspay.provider.MockTMoneyProvider;

/**
 * Chantier 4 — prouver l'idempotence sous concurrence réelle.
 * <p>
 * Vrai serveur HTTP ({@code RANDOM_PORT}), vraies transactions, vraies requêtes simultanées envoyées
 * par {@link HttpClient} depuis des threads virtuels.
 * <p>
 * <b>Pourquoi l'espion sur l'opérateur est l'assertion décisive.</b> Au chantier 4, quand l'opérateur
 * était appelé dans la transaction de création, remplacer {@code saveAndFlush} par {@code save} dans
 * {@code PaymentService.create} laissait les statuts HTTP à {@code {200=10, 201=1, 409=9}} et la base à
 * un paiement — mais l'opérateur était appelé <b>10 fois</b>. Seul le compte des appels à
 * {@code initiate} détectait ce bug.
 * <p>
 * <b>Depuis le chantier 5 (outbox)</b>, la création n'appelle plus l'opérateur : elle écrit une tâche,
 * dans la même transaction que le paiement. Un perdant de la course voit sa transaction entière
 * annulée, tâche comprise, avant que quiconque ait appelé l'opérateur. Le test vérifie donc qu'une
 * seule tâche existe, puis fait passer le dispatcher et compte les appels.
 * <p>
 * Les vérifications de l'espion filtrent sur la référence marchande du test : le dispatcher traite
 * <em>toutes</em> les tâches échues de la base, y compris celles laissées par d'autres tests.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public class Exercice4ConcurrenceTest {

    private static final int REQUETES = 20;

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    OutboxDispatcher dispatcher;

    /** Espion sur l'opérateur : chaque appel à {@code initiate} = une demande de débit au client. */
    @MockitoSpyBean
    MockTMoneyProvider tmoney;

    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    private HttpRequest creation(String cle, String reference) {
        String corps = """
                {"amount": 5000, "provider": "TMONEY", "payerPhone": "+22890123456", "merchantReference": "%s"}
                """.formatted(reference);
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/payments"))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", cle)
                .header("Authorization", tg.nexuspay.MarchandsDeTest.bearer(tg.nexuspay.MarchandsDeTest.CLE_A))
                .POST(HttpRequest.BodyPublishers.ofString(corps))
                .build();
    }

    /**
     * Envoie toutes les requêtes <em>au même instant</em>, et renvoie le statut HTTP de chacune.
     * <p>
     * Le piège d'un test de concurrence naïf : lancer 20 tâches dans une boucle ne les rend pas
     * simultanées. La première peut avoir fini avant que la vingtième démarre, et le test ne prouve
     * alors rien. D'où deux {@link CountDownLatch} :
     * <ul>
     *   <li>{@code prets} : chaque tâche le décrémente quand elle est démarrée et prête à tirer ;</li>
     *   <li>{@code depart} : la ligne de départ. Toutes les tâches attendent dessus, et le thread
     *       principal ne l'ouvre qu'une fois {@code prets} à zéro.</li>
     * </ul>
     * {@link Executors#newVirtualThreadPerTaskExecutor()} : un thread virtuel par tâche. Un thread
     * virtuel bloqué sur une E/S réseau ne bloque pas de thread système — on pourrait en lancer
     * 100 000 sans épuiser la machine. Le {@code try}-with-resources est important : {@code close()}
     * attend la fin de toutes les tâches.
     */
    private List<Integer> envoyerSimultanement(List<HttpRequest> requetes) throws Exception {
        CountDownLatch prets = new CountDownLatch(requetes.size());
        CountDownLatch depart = new CountDownLatch(1);
        List<Future<Integer>> futurs = new ArrayList<>();

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (HttpRequest requete : requetes) {
                futurs.add(executor.submit(() -> {
                    prets.countDown();
                    depart.await();
                    return client.send(requete, HttpResponse.BodyHandlers.discarding()).statusCode();
                }));
            }
            prets.await();
            depart.countDown();
        }

        List<Integer> statuts = new ArrayList<>();
        for (Future<Integer> futur : futurs) {
            statuts.add(futur.get()); // relance l'exception de la tâche si elle a échoué
        }
        return statuts;
    }

    private static Map<Integer, Long> repartition(List<Integer> statuts) {
        return statuts.stream().collect(
                Collectors.groupingBy(Function.identity(), TreeMap::new, Collectors.counting()));
    }

    private long paiementsPour(String reference) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE merchant_reference = ?", Long.class, reference);
    }

    private long tachesOutboxPour(String reference) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM outbox_tasks t JOIN payments p ON p.id = t.payment_id"
                + " WHERE p.merchant_reference = ?", Long.class, reference);
    }

    /**
     * Un passage du dispatcher ne traite que {@code batch-size} tâches, les plus anciennes d'abord. La
     * base étant partagée avec d'autres tests, on boucle jusqu'à ce qu'il n'y ait plus rien d'échu.
     * La boucle termine : une tâche traitée est soit finie, soit reprogrammée dans le futur.
     */
    private void toutDispatcher() {
        while (!dispatcher.dispatchDue().isEmpty()) {
            // on continue
        }
    }

    private static Payment deReference(String reference) {
        return argThat(p -> p != null && reference.equals(p.getMerchantReference()));
    }

    @Test
    void vingtRequetesSimultaneesAvecLaMemeCleNeDebitentQuUneFois() throws Exception {
        String cle = UUID.randomUUID().toString();
        String reference = "CONC-" + cle;
        List<HttpRequest> requetes = new ArrayList<>();
        for (int i = 0; i < REQUETES; i++) {
            requetes.add(creation(cle, reference));
        }

        List<Integer> statuts = envoyerSimultanement(requetes);
        Map<Integer, Long> parStatut = repartition(statuts);
        System.out.println("[chantier 4] meme cle x" + REQUETES + " -> statuts HTTP : " + parStatut);

        // Exactement un gagnant, les autres rejoués (200) ou refusés le temps du traitement (409).
        assertThat(parStatut).as("répartition des statuts").containsEntry(201, 1L);
        assertThat(parStatut.keySet()).as("statuts autorisés").isSubsetOf(201, 200, 409);
        // Une seule ligne en base, une seule tâche d'outbox...
        assertThat(paiementsPour(reference)).isEqualTo(1);
        assertThat(tachesOutboxPour(reference)).isEqualTo(1);
        // ...et surtout, une fois le dispatcher passé, un seul appel à l'opérateur.
        toutDispatcher();
        verify(tmoney, times(1)).initiate(deReference(reference));
    }

    /**
     * Le test inverse : des clés différentes ne doivent pas se gêner. Sans lui, un « correctif » qui
     * sérialiserait toutes les créations derrière un verrou global passerait le test précédent.
     */
    @Test
    void desClesDifferentesSimultaneesCreentChacuneLeurPaiement() throws Exception {
        String reference = "CONC-MULTI-" + UUID.randomUUID();
        List<HttpRequest> requetes = new ArrayList<>();
        for (int i = 0; i < REQUETES; i++) {
            requetes.add(creation(UUID.randomUUID().toString(), reference));
        }

        List<Integer> statuts = envoyerSimultanement(requetes);
        System.out.println("[chantier 4] cles distinctes x" + REQUETES + " -> statuts HTTP : " + repartition(statuts));

        assertThat(statuts).containsOnly(201);
        assertThat(paiementsPour(reference)).isEqualTo(REQUETES);
        assertThat(tachesOutboxPour(reference)).isEqualTo(REQUETES);
        toutDispatcher();
        verify(tmoney, times(REQUETES)).initiate(deReference(reference));
    }
}
