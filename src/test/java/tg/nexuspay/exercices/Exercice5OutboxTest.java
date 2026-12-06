package tg.nexuspay.exercices;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;
import tg.nexuspay.api.CreatePaymentRequest;
import tg.nexuspay.audit.AuditEvent;
import tg.nexuspay.audit.AuditEventRepository;
import tg.nexuspay.outbox.OutboxDispatcher;
import tg.nexuspay.outbox.OutboxDispatcher.Outcome;
import tg.nexuspay.outbox.OutboxDispatcher.Outcome.Abandoned;
import tg.nexuspay.outbox.OutboxDispatcher.Outcome.Initiated;
import tg.nexuspay.outbox.OutboxDispatcher.Outcome.RetryScheduled;
import tg.nexuspay.outbox.OutboxProperties;
import tg.nexuspay.outbox.OutboxStatus;
import tg.nexuspay.outbox.OutboxTask;
import tg.nexuspay.outbox.OutboxTaskRepository;
import tg.nexuspay.payment.Payment;
import tg.nexuspay.payment.PaymentRepository;
import tg.nexuspay.payment.PaymentService;
import tg.nexuspay.payment.PaymentStatus;
import tg.nexuspay.provider.MockTMoneyProvider;
import tg.nexuspay.provider.ProviderCode;

/**
 * Chantier 5 — outbox : appel opérateur hors transaction, reprise avec backoff, bail, jeton de clôture.
 * <p>
 * Le bean {@code Clock} est remplacé par la {@link TestClock} du chantier 1 ({@code @TestBean}) : les
 * délais de reprise (2 s, 4 s…) et le bail (30 s) se testent en avançant l'horloge, sans attendre.
 * L'horloge est statique, donc partagée par les tests de cette classe ; chacun raisonne en relatif
 * par rapport à l'instant où il commence.
 * <p>
 * Le dispatcher traite toutes les tâches échues de la base, y compris celles d'autres tests. Chaque
 * test ne regarde donc que les résultats et les appels concernant <em>son</em> paiement.
 */
@SpringBootTest
public class Exercice5OutboxTest {

    private static final TestClock HORLOGE = TestClock.at(Instant.parse("2027-01-01T00:00:00Z"));
    private static final String PANNE = "java.lang.IllegalStateException: opérateur indisponible";

    /** Remplace le bean {@code Clock} ; la méthode fabrique porte le même nom que le champ. */
    @TestBean
    Clock clock;

    static Clock clock() {
        return HORLOGE;
    }

    @MockitoSpyBean
    MockTMoneyProvider tmoney;

    @Autowired
    PaymentService paymentService;

    @Autowired
    OutboxDispatcher dispatcher;

    @Autowired
    OutboxTaskRepository tasks;

    @Autowired
    PaymentRepository payments;

    @Autowired
    AuditEventRepository auditEvents;

    @Autowired
    OutboxProperties properties;

    @Autowired
    TransactionTemplate tx;

    private UUID nouveauPaiement() {
        CreatePaymentRequest requete = new CreatePaymentRequest(
                5000L, ProviderCode.TMONEY, "+22890123456", "OUTBOX-" + UUID.randomUUID());
        return paymentService.create(tg.nexuspay.MarchandsDeTest.A, UUID.randomUUID().toString(), requete).payment().getId();
    }

    /** Passe le dispatcher jusqu'à ce que plus rien ne soit échu ; renvoie les résultats de ce paiement. */
    private List<Outcome> passage(UUID id) {
        List<Outcome> miens = new ArrayList<>();
        List<Outcome> lot;
        while (!(lot = dispatcher.dispatchDue()).isEmpty()) {
            lot.stream().filter(o -> o.paymentId().equals(id)).forEach(miens::add);
        }
        return miens;
    }

    private static Payment paiement(UUID id) {
        return argThat(p -> p != null && id.equals(p.getId()));
    }

    /**
     * Réclame la tâche comme le ferait un worker, sans rien faire ensuite.
     * <p>
     * Pourquoi une méthode qui renvoie {@code int} au lieu d'appeler {@code tx.execute(...)} dans
     * {@code assertThat(...)} ? {@code execute} est générique, son type de retour se déduit de la
     * lambda ; au milieu des dizaines de surcharges d'{@code assertThat}, javac ne sait plus lequel
     * choisir (« reference to assertThat is ambiguous »). Fixer le type ici lève l'ambiguïté.
     */
    private int reclamer(UUID id) {
        Instant now = HORLOGE.instant();
        Integer lignes = tx.execute(s -> tasks.claim(id, now, now.plus(properties.lease())));
        return lignes;
    }

    private int conclure(UUID id, int attempt) {
        Integer lignes = tx.execute(s -> tasks.complete(id, attempt, HORLOGE.instant()));
        return lignes;
    }

    private OutboxTask tache(UUID id) {
        return tasks.findById(id).orElseThrow();
    }

    private List<String> actionsAudit(UUID id) {
        return auditEvents.findByPaymentIdOrderByIdAsc(id).stream().map(AuditEvent::getAction).toList();
    }

    @Test
    void laCreationNAppellePasLOperateurEtEcritUneTache() {
        UUID id = nouveauPaiement();

        verify(tmoney, never()).initiate(paiement(id));
        assertThat(payments.findById(id).orElseThrow().getProviderReference()).isNull();
        assertThat(tache(id).getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(tache(id).getAttempts()).isZero();
    }

    @Test
    void unPassageInitieLePaiementUneSeuleFois() {
        UUID id = nouveauPaiement();

        List<Outcome> resultats = passage(id);

        assertThat(resultats).singleElement().isInstanceOfSatisfying(Initiated.class, i -> {
            assertThat(i.attempt()).isEqualTo(1);
            assertThat(i.providerReference()).startsWith("TM-");
        });
        assertThat(payments.findById(id).orElseThrow().getProviderReference()).startsWith("TM-");
        assertThat(tache(id).getStatus()).isEqualTo(OutboxStatus.DONE);
        assertThat(actionsAudit(id)).containsExactly("PAYMENT_CREATED", "PROVIDER_INITIATED");

        // Un second passage ne trouve plus rien : la tâche est terminée.
        assertThat(passage(id)).isEmpty();
        verify(tmoney, times(1)).initiate(paiement(id));
    }

    /**
     * Deux pannes, puis succès. Les délais doublent : 2 s après la 1re, 4 s après la 2e. Avant
     * l'échéance, la tâche est ignorée ; à l'échéance exacte, elle est reprise.
     */
    @Test
    void uneTacheEnEchecEstRepriseAvecUnDelaiQuiDouble() {
        UUID id = nouveauPaiement();
        doThrow(new IllegalStateException("opérateur indisponible"))
                .doThrow(new IllegalStateException("opérateur indisponible"))
                .doCallRealMethod()
                .when(tmoney).initiate(paiement(id));
        Instant t0 = HORLOGE.instant();

        assertThat(passage(id)).containsExactly(
                new RetryScheduled(id, 1, t0.plusSeconds(2), PANNE));
        assertThat(passage(id)).as("pas encore échue").isEmpty();

        HORLOGE.avance(Duration.ofSeconds(2));
        assertThat(passage(id)).containsExactly(
                new RetryScheduled(id, 2, t0.plusSeconds(2 + 4), PANNE));

        HORLOGE.avance(Duration.ofSeconds(3));
        assertThat(passage(id)).as("une seconde trop tôt").isEmpty();

        HORLOGE.avance(Duration.ofSeconds(1));
        assertThat(passage(id)).singleElement().isInstanceOf(Initiated.class);

        verify(tmoney, times(3)).initiate(paiement(id));
        assertThat(actionsAudit(id)).containsExactly("PAYMENT_CREATED",
                "PROVIDER_INITIATION_FAILED", "PROVIDER_INITIATION_FAILED", "PROVIDER_INITIATED");
    }

    @Test
    void apresLeNombreMaximalDeTentativesLePaiementEchoue() {
        UUID id = nouveauPaiement();
        doThrow(new IllegalStateException("opérateur indisponible")).when(tmoney).initiate(paiement(id));

        List<Outcome> tous = new ArrayList<>();
        for (int i = 0; i < properties.maxAttempts(); i++) {
            tous.addAll(passage(id));
            HORLOGE.avance(properties.maxDelay());
        }

        assertThat(tous).hasSize(properties.maxAttempts());
        assertThat(tous.subList(0, tous.size() - 1)).allMatch(o -> o instanceof RetryScheduled);
        assertThat(tous.getLast()).isEqualTo(new Abandoned(id, properties.maxAttempts(), PANNE));

        assertThat(tache(id).getStatus()).isEqualTo(OutboxStatus.FAILED);
        assertThat(payments.findById(id).orElseThrow().getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(actionsAudit(id)).last().isEqualTo("PAYMENT_FAILED");

        // Abandonnée, la tâche n'est plus jamais reprise.
        HORLOGE.avance(Duration.ofDays(1));
        assertThat(passage(id)).isEmpty();
        verify(tmoney, times(properties.maxAttempts())).initiate(paiement(id));
    }

    /**
     * Un worker réclame la tâche puis meurt sans rien conclure (simulé : on réclame à la main et on
     * s'arrête là). Tant que son bail court, personne ne touche à la tâche ; à son expiration, un
     * autre passage la reprend.
     */
    @Test
    void uneTacheDontLeWorkerEstMortEstRepriseALExpirationDuBail() {
        UUID id = nouveauPaiement();
        reclamer(id);

        assertThat(passage(id)).as("bail en cours").isEmpty();
        verify(tmoney, never()).initiate(paiement(id));

        HORLOGE.avance(properties.lease());
        assertThat(passage(id)).singleElement().isInstanceOfSatisfying(Initiated.class,
                i -> assertThat(i.attempt()).as("2e tentative : la 1re est celle du worker mort").isEqualTo(2));
    }

    /**
     * Le jeton de clôture. Le worker A réclame la tentative 1 et part appeler l'opérateur ; son bail
     * expire ; le worker B réclame la tentative 2 et part à son tour. A revient le premier avec sa
     * réponse : la tâche est toujours {@code IN_PROGRESS}, seul le numéro de tentative peut refuser
     * l'écriture de A.
     * <p>
     * Une première version de ce test faisait revenir A <em>après</em> que B avait terminé. Elle passait
     * même sans jeton de clôture — la condition sur le statut {@code DONE} suffisait à refuser A — et ne
     * prouvait donc rien. Vérifié en retirant la condition {@code attempts = :attempt} : l'ancienne
     * version restait verte, celle-ci échoue.
     */
    @Test
    void unWorkerDontLeBailAExpireNePeutPlusConclure() {
        UUID id = nouveauPaiement();
        assertThat(reclamer(id)).as("A réclame la tentative 1").isEqualTo(1);

        HORLOGE.avance(properties.lease());
        assertThat(reclamer(id)).as("bail de A expiré : B réclame la tentative 2").isEqualTo(1);

        assertThat(conclure(id, 1)).as("A, tentative 1, ne peut plus conclure").isZero();
        assertThat(tache(id).getStatus()).isEqualTo(OutboxStatus.IN_PROGRESS);

        assertThat(conclure(id, 2)).as("B, tentative 2, conclut").isEqualTo(1);
        assertThat(tache(id).getStatus()).isEqualTo(OutboxStatus.DONE);
    }

    /**
     * Le cas multi-instances : plusieurs dispatchers voient la même tâche échue au même instant et
     * tentent tous de la réclamer. Un seul doit réussir. 20 threads virtuels, ligne de départ commune,
     * comme au chantier 4.
     */
    @Test
    void vingtWorkersSimultanesUnSeulReclameLaTache() throws Exception {
        UUID id = nouveauPaiement();
        java.util.concurrent.CountDownLatch depart = new java.util.concurrent.CountDownLatch(1);
        List<java.util.concurrent.Future<Integer>> futurs = new ArrayList<>();

        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 20; i++) {
                futurs.add(executor.submit(() -> {
                    depart.await();
                    return reclamer(id);
                }));
            }
            depart.countDown();
        }

        int gagnants = 0;
        for (var futur : futurs) {
            gagnants += futur.get();
        }
        assertThat(gagnants).as("réclamations réussies").isEqualTo(1);
        assertThat(tache(id).getAttempts()).isEqualTo(1);
    }

    @Test
    void leBackoffDoubleEtPlafonne() {
        // Réglages par défaut : 2 s de base, plafond à 5 min.
        assertThat(properties.backoff(1)).isEqualTo(Duration.ofSeconds(2));
        assertThat(properties.backoff(2)).isEqualTo(Duration.ofSeconds(4));
        assertThat(properties.backoff(3)).isEqualTo(Duration.ofSeconds(8));
        assertThat(properties.backoff(8)).isEqualTo(Duration.ofSeconds(256));
        assertThat(properties.backoff(9)).isEqualTo(Duration.ofMinutes(5));
        assertThat(properties.backoff(1_000)).as("pas de dépassement").isEqualTo(Duration.ofMinutes(5));
        assertThatThrownBy(() -> properties.backoff(0)).isInstanceOf(IllegalArgumentException.class);
    }
}
