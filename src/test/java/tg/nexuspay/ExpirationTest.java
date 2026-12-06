package tg.nexuspay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.ProblemDetail;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;
import tg.nexuspay.api.ApiExceptionHandler;
import tg.nexuspay.api.CreatePaymentRequest;
import tg.nexuspay.audit.AuditEvent;
import tg.nexuspay.audit.AuditEventRepository;
import tg.nexuspay.common.BusinessException;
import tg.nexuspay.common.Hashing;
import tg.nexuspay.exercices.TestClock;
import tg.nexuspay.merchant.MerchantService;
import tg.nexuspay.notification.MerchantNotificationRepository;
import tg.nexuspay.outbox.OutboxDispatcher;
import tg.nexuspay.payment.ExpirationProperties;
import tg.nexuspay.payment.ExpirationService;
import tg.nexuspay.payment.LateSuccessRecorder;
import tg.nexuspay.payment.Payment;
import tg.nexuspay.payment.PaymentRepository;
import tg.nexuspay.payment.PaymentService;
import tg.nexuspay.payment.PaymentStatus;
import tg.nexuspay.provider.ProviderCode;
import tg.nexuspay.webhook.WebhookService;

/**
 * Expiration des paiements restés PENDING, et validation tardive par l'opérateur après expiration.
 * <p>
 * Horloge de test ({@code @TestBean}) : on avance de 30 minutes sans attendre. Elle est réglée en 2027,
 * après tous les paiements créés par les autres classes dans la base partagée : l'expiration les touchera
 * aussi, d'où des assertions qui ne portent que sur les paiements de ce test.
 * <p>
 * Rejoué sur PostgreSQL par {@code ExpirationPostgresTest}.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(AuthentificationDeTest.class)
public class ExpirationTest {

    private static final TestClock HORLOGE = TestClock.at(Instant.parse("2027-06-01T10:00:00Z"));

    @TestBean
    Clock clock;

    static Clock clock() {
        return HORLOGE;
    }

    @Autowired
    PaymentService paymentService;

    @Autowired
    OutboxDispatcher outbox;

    @Autowired
    ExpirationService expiration;

    @Autowired
    ExpirationProperties properties;

    @Autowired
    WebhookService webhookService;

    @Autowired
    PaymentRepository payments;

    @Autowired
    AuditEventRepository auditEvents;

    @Autowired
    MerchantNotificationRepository notifications;

    @Autowired
    MerchantService merchantService;

    @Autowired
    MeterRegistry metrics;

    @Autowired
    MockMvc mvc;

    @Autowired
    org.springframework.transaction.support.TransactionTemplate tx;

    private UUID creer(UUID marchand) {
        return paymentService.create(marchand, UUID.randomUUID().toString(),
                new CreatePaymentRequest(5000L, ProviderCode.TMONEY, "+22890123456", "EXP")).payment().getId();
    }

    /** Créé et transmis à l'opérateur : la demande est sur le téléphone du client. */
    private UUID transmis(UUID marchand) {
        UUID id = creer(marchand);
        while (!outbox.dispatchDue().isEmpty()) {
            // jusqu'à ce que la référence soit enregistrée
        }
        assertThat(paiement(id).getProviderReference()).isNotNull();
        return id;
    }

    /**
     * Un passage n'expire que {@code batch-size} paiements, les plus anciens d'abord. La base étant partagée,
     * ceux des autres classes de test peuvent remplir le lot avant d'atteindre celui du test (constaté quand
     * {@code RechercheParReferenceTest} a créé 101 paiements) : boucler jusqu'à épuisement, comme pour
     * {@code dispatchDue()}.
     */
    private void expirerTout() {
        while (expiration.expirerEchus() > 0) {
            // lot suivant
        }
    }

    private Payment paiement(UUID id) {
        return payments.findById(id).orElseThrow();
    }

    private void webhook(UUID id, PaymentStatus statut) {
        byte[] corps = ("{\"providerReference\": \"" + paiement(id).getProviderReference() + "\", \"status\": \""
                + statut + "\"}").getBytes(StandardCharsets.UTF_8);
        webhookService.handle(ProviderCode.TMONEY, corps, Hashing.hmacSha256Hex("test-tmoney-secret", corps));
    }

    private List<String> audit(UUID id) {
        return auditEvents.findByPaymentIdOrderByIdAsc(id).stream().map(AuditEvent::getAction).toList();
    }

    private double compteur(String nom, String... etiquettes) {
        Counter c = metrics.find(nom).tags(etiquettes).counter();
        return c == null ? 0 : c.count();
    }

    // --- Expiration ----------------------------------------------------------------------------------

    @Test
    void unPaiementNonValideExpireApresLeDelaiEtPasAvant() {
        UUID id = transmis(MarchandsDeTest.A);
        double issuesAvant = compteur("nexuspay.payments.completed", "provider", "TMONEY", "status", "FAILED", "origin", "expiration");

        HORLOGE.avance(properties.delay().minusSeconds(1));
        expirerTout();
        assertThat(paiement(id).getStatus()).as("une seconde avant le délai").isEqualTo(PaymentStatus.PENDING);

        HORLOGE.avance(Duration.ofSeconds(2));
        expirerTout();

        Payment p = paiement(id);
        assertThat(p.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(p.getExpiredAt()).isEqualTo(HORLOGE.instant());
        assertThat(audit(id)).last().isEqualTo("PAYMENT_EXPIRED");
        assertThat(compteur("nexuspay.payments.completed", "provider", "TMONEY", "status", "FAILED", "origin", "expiration"))
                .isEqualTo(issuesAvant + 1);
    }

    /** Encore dans l'outbox : l'expirer risquerait qu'il soit envoyé au client après son expiration. */
    @Test
    void unPaiementPasEncoreTransmisNExpirePas() {
        UUID id = creer(MarchandsDeTest.A);

        HORLOGE.avance(properties.delay().plusMinutes(10));
        expirerTout();

        assertThat(paiement(id).getStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(paiement(id).getExpiredAt()).isNull();
    }

    @Test
    void unPaiementReussiNExpireJamais() {
        UUID id = transmis(MarchandsDeTest.A);
        webhook(id, PaymentStatus.SUCCESS);

        HORLOGE.avance(properties.delay().plusMinutes(10));
        expirerTout();

        assertThat(paiement(id).getStatus()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(paiement(id).getExpiredAt()).isNull();
    }

    @Test
    void leMarchandEstNotifieDeLExpiration() {
        UUID marchand = merchantService.creer("Expiration " + UUID.randomUUID(), "http://127.0.0.1:9/notifications")
                .marchand().getId();
        UUID id = transmis(marchand);

        HORLOGE.avance(properties.delay().plusSeconds(1));
        expirerTout();

        assertThat(notifications.findByPaymentIdOrderByCreatedAt(id)).singleElement()
                .satisfies(n -> assertThat(n.getEventType()).isEqualTo("payment.failed"));
    }

    @Test
    void lApiExposeLaDateDExpiration() throws Exception {
        UUID id = transmis(MarchandsDeTest.A);
        mvc.perform(get("/api/v1/payments/" + id)).andExpect(jsonPath("$.expiredAt").doesNotExist());

        HORLOGE.avance(properties.delay().plusSeconds(1));
        expirerTout();

        mvc.perform(get("/api/v1/payments/" + id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.expiredAt").value(HORLOGE.instant().toString()));
    }

    // --- Validation tardive ----------------------------------------------------------------------------

    /**
     * Le client valide après l'expiration : l'opérateur l'a débité. Le paiement reste FAILED (statut
     * définitif) et l'anomalie est enregistrée une seule fois, <em>malgré</em> le 409 qui annule la transaction
     * du webhook — c'est tout l'objet de la transaction séparée de {@link LateSuccessRecorder}.
     */
    @Test
    void uneValidationTardiveEstRefuseeMaisEnregistreeUneSeuleFois() {
        UUID id = transmis(MarchandsDeTest.A);
        HORLOGE.avance(properties.delay().plusSeconds(1));
        expirerTout();
        double avant = compteur("nexuspay.payments.late.success", "provider", "TMONEY");

        for (int i = 0; i < 3; i++) { // l'opérateur relance son webhook
            assertThatThrownBy(() -> webhook(id, PaymentStatus.SUCCESS))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("déjà FAILED");
        }

        assertThat(paiement(id).getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(audit(id).stream().filter(LateSuccessRecorder.ACTION::equals)).hasSize(1);
        assertThat(compteur("nexuspay.payments.late.success", "provider", "TMONEY")).isEqualTo(avant + 1);
    }

    @Test
    void unRefusTardifEstSimplementIgnore() {
        UUID id = transmis(MarchandsDeTest.A);
        HORLOGE.avance(properties.delay().plusSeconds(1));
        expirerTout();

        webhook(id, PaymentStatus.FAILED);

        assertThat(audit(id)).doesNotContain(LateSuccessRecorder.ACTION);
    }

    /**
     * Croisement forcé, cas 1 : l'expiration a lu le paiement (PENDING) et s'apprête à l'expirer quand le
     * webhook de validation arrive et valide le premier. L'expiration doit échouer sur le verrou optimiste
     * ({@code @Version}) au lieu d'écraser le SUCCESS.
     * <p>
     * Une première version lançait 10 webhooks « en même temps » que l'expiration et vérifiait l'état final.
     * Elle passait toujours, mais ne prouvait rien : les 10 webhooks gagnaient (l'expiration traitait d'abord
     * les paiements plus anciens des autres tests). Ici, l'ordre est imposé par des verrous de test.
     */
    @Test
    void siLaValidationArrivePendantLExpirationLaValidationLEmporte() throws Exception {
        UUID id = transmis(MarchandsDeTest.A);
        HORLOGE.avance(properties.delay().plusSeconds(1));
        CountDownLatch lu = new CountDownLatch(1);
        CountDownLatch reprendre = new CountDownLatch(1);

        Future<Throwable> expirationEnPause;
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            expirationEnPause = executor.submit(() -> {
                try {
                    tx.executeWithoutResult(s -> {
                        Payment p = payments.findById(id).orElseThrow(); // lit la version courante
                        lu.countDown();
                        attendre(reprendre);
                        p.expire(clock);                                 // écrira avec l'ancienne version
                    });
                    return null;
                } catch (Throwable t) {
                    return t;
                }
            });
            lu.await();
            webhook(id, PaymentStatus.SUCCESS); // valide pendant que l'expiration est en pause
            reprendre.countDown();
        }

        assertThat(expirationEnPause.get()).isInstanceOf(OptimisticLockingFailureException.class);
        assertThat(paiement(id).getStatus()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(paiement(id).getExpiredAt()).isNull();
    }

    /**
     * Croisement forcé, cas 2 : une validation a lu le paiement (PENDING) quand l'expiration passe et valide
     * la première. La validation doit échouer sur le verrou optimiste ; l'opérateur, qui reçoit alors un 409,
     * réessaiera et tombera sur un paiement expiré (cas de la validation tardive).
     */
    @Test
    void siLExpirationPassePendantUneValidationLExpirationLEmporte() throws Exception {
        UUID id = transmis(MarchandsDeTest.A);
        HORLOGE.avance(properties.delay().plusSeconds(1));
        CountDownLatch lu = new CountDownLatch(1);
        CountDownLatch reprendre = new CountDownLatch(1);

        Future<Throwable> validationEnPause;
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            validationEnPause = executor.submit(() -> {
                try {
                    tx.executeWithoutResult(s -> {
                        Payment p = payments.findById(id).orElseThrow();
                        lu.countDown();
                        attendre(reprendre);
                        p.complete(PaymentStatus.SUCCESS, clock);
                    });
                    return null;
                } catch (Throwable t) {
                    return t;
                }
            });
            lu.await();
            expirerTout(); // expire pendant que la validation est en pause
            reprendre.countDown();
        }

        assertThat(validationEnPause.get()).isInstanceOf(OptimisticLockingFailureException.class);
        assertThat(paiement(id).getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(paiement(id).getExpiredAt()).isNotNull();
    }

    private static void attendre(CountDownLatch verrou) {
        try {
            if (!verrou.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
                throw new IllegalStateException("le test ne s'est pas débloqué");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    // --- Configuration et erreurs ----------------------------------------------------------------------

    @Test
    void unDelaiNulOuNegatifEstRefuse() {
        assertThatThrownBy(() -> new ExpirationProperties(Duration.ZERO, 100)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ExpirationProperties(Duration.ofMinutes(-1), 100)).isInstanceOf(IllegalArgumentException.class);
    }

    /** Sans gestionnaire, une modification simultanée répondait 500, comme une panne. */
    @Test
    void uneModificationSimultaneeRepond409EtNon500() {
        ProblemDetail pd = new ApiExceptionHandler().concurrentModification(
                new OptimisticLockingFailureException("test"));

        assertThat(pd.getStatus()).isEqualTo(409);
        assertThat(pd.getProperties()).containsEntry("code", "CONCURRENT_REQUEST");
    }
}
