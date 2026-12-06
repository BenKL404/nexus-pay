package tg.nexuspay.exercices;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tg.nexuspay.api.CreatePaymentRequest;
import tg.nexuspay.audit.AuditEvent;
import tg.nexuspay.audit.AuditEventRepository;
import tg.nexuspay.outbox.OutboxDispatcher;
import tg.nexuspay.outbox.OutboxDispatcher.Outcome;
import tg.nexuspay.payment.PaymentRepository;
import tg.nexuspay.payment.PaymentService;
import tg.nexuspay.payment.PaymentStatus;
import tg.nexuspay.provider.HttpPaymentProvider;
import tg.nexuspay.provider.MockFloozProvider;
import tg.nexuspay.provider.ProviderCode;
import tg.nexuspay.provider.ProviderRegistry;

/**
 * Le parcours complet avec le vrai client HTTP : création → outbox → {@link HttpPaymentProvider} →
 * faux opérateur sur un vrai port.
 * <p>
 * {@code @DynamicPropertySource} : l'URL du faux opérateur n'est connue qu'à l'exécution (port
 * aléatoire). Le serveur doit donc démarrer <em>avant</em> le contexte Spring, d'où l'initialisation
 * statique.
 */
@SpringBootTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class Exercice6IntegrationTest {

    private static final FauxOperateur OPERATEUR = demarrer();

    private static FauxOperateur demarrer() {
        try {
            return new FauxOperateur();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void operateur(DynamicPropertyRegistry proprietes) {
        proprietes.add("nexuspay.operators.tmoney.mode", () -> "http");
        proprietes.add("nexuspay.operators.tmoney.base-url", () -> OPERATEUR.url().toString());
        proprietes.add("nexuspay.operators.tmoney.deadline", () -> "PT2S");
    }

    @AfterAll
    static void arreter() {
        OPERATEUR.close();
    }

    @Autowired
    PaymentService paymentService;

    @Autowired
    OutboxDispatcher dispatcher;

    @Autowired
    PaymentRepository payments;

    @Autowired
    AuditEventRepository auditEvents;

    @Autowired
    ProviderRegistry providers;

    private UUID nouveauPaiement() {
        return paymentService.create(tg.nexuspay.MarchandsDeTest.A, UUID.randomUUID().toString(), new CreatePaymentRequest(
                5000L, ProviderCode.TMONEY, "+22890123456", "HTTP-" + UUID.randomUUID())).payment().getId();
    }

    private List<Outcome> passage(UUID id) {
        List<Outcome> miens = new ArrayList<>();
        List<Outcome> lot;
        while (!(lot = dispatcher.dispatchDue()).isEmpty()) {
            lot.stream().filter(o -> o.paymentId().equals(id)).forEach(miens::add);
        }
        return miens;
    }

    @Test
    void leModeHttpRemplaceLeSimulateurPourCeSeulOperateur() {
        assertThat(providers.get(ProviderCode.TMONEY)).isInstanceOf(HttpPaymentProvider.class);
        assertThat(providers.get(ProviderCode.FLOOZ)).isInstanceOf(MockFloozProvider.class);
    }

    @Test
    void leDispatcherAppelleLOperateurParHttpEtEnregistreSaReference() {
        UUID id = nouveauPaiement();
        OPERATEUR.pour(id.toString(), FauxOperateur.accepte("TM-HTTP-77"));

        assertThat(passage(id)).singleElement().isInstanceOf(Outcome.Initiated.class);

        assertThat(payments.findById(id).orElseThrow().getProviderReference()).isEqualTo("TM-HTTP-77");
        assertThat(OPERATEUR.recuesPour(id.toString())).hasSize(1);
    }

    @Test
    void uneErreurTemporaireDeLOperateurDonneUneReprise() {
        UUID id = nouveauPaiement();
        OPERATEUR.pour(id.toString(), FauxOperateur.repond(503, ""));

        assertThat(passage(id)).singleElement().isInstanceOfSatisfying(Outcome.RetryScheduled.class,
                r -> assertThat(r.error()).contains("HTTP 503"));
        assertThat(payments.findById(id).orElseThrow().getStatus()).isEqualTo(PaymentStatus.PENDING);
    }

    /** Un refus explicite est définitif : abandon dès la 1re tentative, sans attendre les 4 reprises. */
    @Test
    void unRefusDeLOperateurFaitEchouerLePaiementDesLaPremiereTentative() {
        UUID id = nouveauPaiement();
        OPERATEUR.pour(id.toString(), FauxOperateur.repond(422, "{\"error\":\"numéro inconnu\"}"));

        assertThat(passage(id)).singleElement().isInstanceOfSatisfying(Outcome.Abandoned.class,
                a -> assertThat(a.attempt()).isEqualTo(1));

        assertThat(payments.findById(id).orElseThrow().getStatus()).isEqualTo(PaymentStatus.FAILED);
        List<AuditEvent> audit = auditEvents.findByPaymentIdOrderByIdAsc(id);
        assertThat(audit.getLast().getAction()).isEqualTo("PAYMENT_FAILED");
        assertThat(audit.getLast().getDetails()).contains("refusée par l'opérateur");
        assertThat(OPERATEUR.recuesPour(id.toString())).hasSize(1);
    }
}
