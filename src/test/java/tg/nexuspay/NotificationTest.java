package tg.nexuspay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.transaction.support.TransactionTemplate;
import tg.nexuspay.api.CreatePaymentRequest;
import tg.nexuspay.audit.AuditEvent;
import tg.nexuspay.audit.AuditEventRepository;
import tg.nexuspay.common.Hashing;
import tg.nexuspay.exercices.FauxOperateur;
import tg.nexuspay.exercices.TestClock;
import tg.nexuspay.merchant.MerchantService;
import tg.nexuspay.notification.MerchantNotification;
import tg.nexuspay.notification.MerchantNotificationRepository;
import tg.nexuspay.notification.NotificationDispatcher;
import tg.nexuspay.notification.NotificationDispatcher.Outcome;
import tg.nexuspay.notification.NotificationProperties;
import tg.nexuspay.notification.NotificationSender;
import tg.nexuspay.notification.NotificationStatus;
import tg.nexuspay.outbox.OutboxDispatcher;
import tg.nexuspay.payment.PaymentRepository;
import tg.nexuspay.payment.PaymentService;
import tg.nexuspay.payment.PaymentStatus;
import tg.nexuspay.provider.ProviderCode;
import tg.nexuspay.webhook.WebhookService;

/**
 * Notifications aux marchands : création dans la transaction du changement de statut, envoi signé,
 * reprises, abandon, doublons, concurrence.
 * <p>
 * Le « marchand » est un {@link FauxOperateur} (serveur HTTP de test du chantier 6) ; chaque test crée son
 * propre compte marchand pointant vers lui. L'horloge est une {@link TestClock} pour tester les reprises
 * sans attendre. Délai d'envoi réduit à 1 s pour le test de silence.
 * <p>
 * Rejoué sur PostgreSQL par {@code NotificationPostgresTest}.
 */
@SpringBootTest(properties = {"nexuspay.notifications.deadline=PT1S", "nexuspay.notifications.lease=PT5S"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public class NotificationTest {

    private static final TestClock HORLOGE = TestClock.at(Instant.parse("2027-03-01T10:00:00Z"));
    private static final FauxOperateur MARCHAND = demarrer();

    /**
     * Fermé à l'arrêt de la JVM, et non par un {@code @AfterAll} : ce champ statique est <em>partagé</em>
     * avec la sous-classe {@code NotificationPostgresTest}. Un {@code @AfterAll} l'avait fermé à la fin des
     * tests H2, et les tests PostgreSQL échouaient ensuite sur {@code ConnectException}.
     */
    private static FauxOperateur demarrer() {
        try {
            FauxOperateur serveur = new FauxOperateur();
            Runtime.getRuntime().addShutdownHook(new Thread(serveur::close));
            return serveur;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @TestBean
    Clock clock;

    static Clock clock() {
        return HORLOGE;
    }

    @Autowired
    MerchantService merchantService;

    @Autowired
    PaymentService paymentService;

    @Autowired
    OutboxDispatcher outbox;

    @Autowired
    WebhookService webhookService;

    @Autowired
    NotificationDispatcher dispatcher;

    @Autowired
    MerchantNotificationRepository notifications;

    @Autowired
    PaymentRepository payments;

    @Autowired
    AuditEventRepository auditEvents;

    @Autowired
    NotificationProperties properties;

    @Autowired
    TransactionTemplate tx;

    @Autowired
    ObjectMapper json;

    private record Contexte(UUID marchand, String secret, UUID paiement, String reference) {
    }

    /** Un marchand (avec ou sans URL), un paiement créé pour lui et transmis à l'opérateur. */
    private Contexte paiementTransmis(boolean avecUrl) {
        MerchantService.NouveauMarchand m = merchantService.creer("Notifications " + UUID.randomUUID(),
                avecUrl ? MARCHAND.url() + "/notifications" : null);
        UUID id = paymentService.create(m.marchand().getId(), UUID.randomUUID().toString(),
                new CreatePaymentRequest(5000L, ProviderCode.TMONEY, "+22890123456", "NOTIF")).payment().getId();
        while (!outbox.dispatchDue().isEmpty()) {
            // jusqu'à ce que la référence soit enregistrée
        }
        String reference = payments.findById(id).orElseThrow().getProviderReference();
        assertThat(reference).isNotNull();
        return new Contexte(m.marchand().getId(), m.secretNotification(), id, reference);
    }

    /** Ce que ferait l'opérateur quand le client valide ou refuse. */
    private void webhookOperateur(String reference, PaymentStatus statut) {
        byte[] corps = ("{\"providerReference\": \"" + reference + "\", \"status\": \"" + statut + "\"}")
                .getBytes(StandardCharsets.UTF_8);
        webhookService.handle(ProviderCode.TMONEY, corps, Hashing.hmacSha256Hex("test-tmoney-secret", corps));
    }

    private MerchantNotification notification(UUID paiement) {
        List<MerchantNotification> liste = notifications.findByPaymentIdOrderByCreatedAt(paiement);
        assertThat(liste).hasSize(1);
        return liste.getFirst();
    }

    /** Passe le dispatcher jusqu'à ce que plus rien ne soit échu ; renvoie les résultats de cette notification. */
    private List<Outcome> passage(UUID notificationId) {
        List<Outcome> mes = new ArrayList<>();
        List<Outcome> lot;
        while (!(lot = dispatcher.dispatchDue()).isEmpty()) {
            lot.stream().filter(o -> o.notificationId().equals(notificationId)).forEach(mes::add);
        }
        return mes;
    }

    private List<String> audit(UUID paiement) {
        return auditEvents.findByPaymentIdOrderByIdAsc(paiement).stream().map(AuditEvent::getAction).toList();
    }

    // --- Création --------------------------------------------------------------------------------------

    @Test
    void unPaiementReussiCreeUneNotificationEnAttente() {
        Contexte c = paiementTransmis(true);
        assertThat(notifications.findByPaymentIdOrderByCreatedAt(c.paiement())).as("pas avant le statut final").isEmpty();

        webhookOperateur(c.reference(), PaymentStatus.SUCCESS);

        MerchantNotification n = notification(c.paiement());
        assertThat(n.getEventType()).isEqualTo("payment.succeeded");
        assertThat(n.getStatus()).isEqualTo(NotificationStatus.PENDING);
        assertThat(n.getMerchantId()).isEqualTo(c.marchand());
    }

    @Test
    void unPaiementEchoueCreeUnEvenementPaymentFailed() {
        Contexte c = paiementTransmis(true);
        webhookOperateur(c.reference(), PaymentStatus.FAILED);

        assertThat(notification(c.paiement()).getEventType()).isEqualTo("payment.failed");
    }

    @Test
    void unWebhookRejoueNeCreePasDeSecondeNotification() {
        Contexte c = paiementTransmis(true);
        webhookOperateur(c.reference(), PaymentStatus.SUCCESS);
        webhookOperateur(c.reference(), PaymentStatus.SUCCESS);

        assertThat(notifications.findByPaymentIdOrderByCreatedAt(c.paiement())).hasSize(1);
    }

    /** Un compte désactivé ne peut plus appeler l'API, mais ses clients ont pu être débités : il est notifié. */
    @Test
    void unMarchandDesactiveEstToujoursNotifieDeSesPaiementsEnCours() {
        Contexte c = paiementTransmis(true);
        merchantService.activer(c.marchand(), false);

        webhookOperateur(c.reference(), PaymentStatus.SUCCESS);
        MerchantNotification n = notification(c.paiement());
        MARCHAND.pour(n.getId().toString(), FauxOperateur.repond(204, ""));

        assertThat(passage(n.getId())).singleElement().isInstanceOf(Outcome.Delivered.class);
    }

    @Test
    void unMarchandSansUrlNeRecoitRien() {
        Contexte c = paiementTransmis(false);
        webhookOperateur(c.reference(), PaymentStatus.SUCCESS);

        assertThat(notifications.findByPaymentIdOrderByCreatedAt(c.paiement())).isEmpty();
    }

    // --- Envoi -----------------------------------------------------------------------------------------

    /** Le contrat complet vu par le marchand : chemin, en-têtes, signature vérifiable, corps. */
    @Test
    void laNotificationEstEnvoyeeSigneeEtVerifiableParLeMarchand() throws Exception {
        Contexte c = paiementTransmis(true);
        webhookOperateur(c.reference(), PaymentStatus.SUCCESS);
        MerchantNotification n = notification(c.paiement());
        String evenement = n.getId().toString();
        MARCHAND.pour(evenement, FauxOperateur.repond(200, ""));

        assertThat(passage(n.getId())).singleElement().isInstanceOf(Outcome.Delivered.class);

        FauxOperateur.Requete recue = MARCHAND.recuesPour(evenement).getFirst();
        assertThat(recue.methode()).isEqualTo("POST");
        assertThat(recue.chemin()).isEqualTo("/notifications");
        assertThat(recue.entete("X-NexusPay-Event-Id")).isEqualTo(evenement);
        assertThat(recue.entete("Idempotency-Key")).isEqualTo(evenement);
        assertThat(recue.entete("X-NexusPay-Event-Type")).isEqualTo("payment.succeeded");
        assertThat(recue.entete("Upgrade")).as("pas de proposition de passage en HTTP/2 (h2c)").isNull();

        // Vérification faite exactement comme le marchand la fera, avec SON secret.
        String horodatage = recue.entete("X-NexusPay-Timestamp");
        assertThat(Long.parseLong(horodatage)).isEqualTo(HORLOGE.instant().getEpochSecond());
        String attendue = "v1=" + Hashing.hmacSha256Hex(c.secret(),
                (horodatage + "." + recue.corps()).getBytes(StandardCharsets.UTF_8));
        assertThat(recue.entete("X-NexusPay-Signature")).isEqualTo(attendue);

        JsonNode corps = json.readTree(recue.corps());
        assertThat(corps.get("id").asText()).isEqualTo(evenement);
        assertThat(corps.get("type").asText()).isEqualTo("payment.succeeded");
        assertThat(corps.get("data").get("id").asText()).isEqualTo(c.paiement().toString());
        assertThat(corps.get("data").get("status").asText()).isEqualTo("SUCCESS");
        assertThat(corps.get("data").get("providerReference").asText()).isEqualTo(c.reference());

        assertThat(notifications.findById(n.getId()).orElseThrow().getStatus()).isEqualTo(NotificationStatus.DELIVERED);
        assertThat(audit(c.paiement())).last().isEqualTo("MERCHANT_NOTIFIED");
    }

    /**
     * Le marchand déménage pendant qu'une notification attend sa reprise : l'URL est relue à chaque envoi,
     * la tentative suivante part donc vers la nouvelle adresse, avec le même identifiant.
     */
    @Test
    void apresUnChangementDUrlLaNotificationEnAttentePartVersLaNouvelleAdresse() {
        Contexte c = paiementTransmis(true);
        webhookOperateur(c.reference(), PaymentStatus.SUCCESS);
        MerchantNotification n = notification(c.paiement());
        String evenement = n.getId().toString();
        MARCHAND.pour(evenement, FauxOperateur.repond(503, ""));
        assertThat(passage(n.getId())).singleElement().isInstanceOf(Outcome.RetryScheduled.class);

        merchantService.changerUrlNotification(c.marchand(), MARCHAND.url() + "/nouvelle-adresse");
        MARCHAND.pour(evenement, FauxOperateur.repond(204, ""));
        HORLOGE.avance(properties.backoff(1));

        assertThat(passage(n.getId())).singleElement().isInstanceOf(Outcome.Delivered.class);
        assertThat(MARCHAND.recuesPour(evenement)).extracting(FauxOperateur.Requete::chemin)
                .containsExactly("/notifications", "/nouvelle-adresse");
    }

    /** Signatures reçues par le marchand pour cet événement, à sa dernière réception. */
    private static List<String> signaturesRecues(String evenement) {
        return List.of(MARCHAND.recuesPour(evenement).getLast().entete("X-NexusPay-Signature").split(","));
    }

    private static String signatureAttendue(String secret, FauxOperateur.Requete recue) {
        return NotificationSender.signature(secret, Long.parseLong(recue.entete("X-NexusPay-Timestamp")), recue.corps());
    }

    /**
     * Renouvellement du secret avec transition : la notification déjà en attente de reprise part avec deux
     * signatures (nouveau secret d'abord, puis l'ancien) ; à la fin de la transition, seulement le nouveau.
     */
    @Test
    void pendantLaTransitionLaNotificationPorteLesDeuxSignaturesPuisSeulementLaNouvelle() {
        Contexte c = paiementTransmis(true);
        webhookOperateur(c.reference(), PaymentStatus.SUCCESS);
        MerchantNotification n = notification(c.paiement());
        String evenement = n.getId().toString();
        MARCHAND.pour(evenement, FauxOperateur.repond(503, ""));
        assertThat(passage(n.getId())).singleElement().isInstanceOf(Outcome.RetryScheduled.class);
        assertThat(signaturesRecues(evenement)).as("avant le renouvellement").hasSize(1);

        String nouveau = merchantService.renouvelerSecret(c.marchand(), Duration.ofDays(7)).secret();
        HORLOGE.avance(properties.backoff(1));
        assertThat(passage(n.getId())).singleElement().isInstanceOf(Outcome.RetryScheduled.class);

        FauxOperateur.Requete recue = MARCHAND.recuesPour(evenement).getLast();
        assertThat(signaturesRecues(evenement)).containsExactly(signatureAttendue(nouveau, recue),
                signatureAttendue(c.secret(), recue));

        HORLOGE.avance(Duration.ofDays(7));
        MARCHAND.pour(evenement, FauxOperateur.repond(204, ""));
        assertThat(passage(n.getId())).singleElement().isInstanceOf(Outcome.Delivered.class);
        recue = MARCHAND.recuesPour(evenement).getLast();
        assertThat(signaturesRecues(evenement)).as("transition terminée").containsExactly(signatureAttendue(nouveau, recue));
    }

    @Test
    void sansTransitionLAncienSecretNeSignePlusRien() {
        Contexte c = paiementTransmis(true);
        String nouveau = merchantService.renouvelerSecret(c.marchand(), Duration.ZERO).secret();
        webhookOperateur(c.reference(), PaymentStatus.SUCCESS);
        MerchantNotification n = notification(c.paiement());
        String evenement = n.getId().toString();
        MARCHAND.pour(evenement, FauxOperateur.repond(204, ""));

        assertThat(passage(n.getId())).singleElement().isInstanceOf(Outcome.Delivered.class);
        assertThat(signaturesRecues(evenement)).containsExactly(signatureAttendue(nouveau, MARCHAND.recuesPour(evenement).getLast()));
    }

    /** Deux renouvellements de suite : seuls les deux derniers secrets signent, jamais trois. */
    @Test
    void unSecondRenouvellementRemplaceLeSecretEnTransition() {
        Contexte c = paiementTransmis(true);
        String deuxieme = merchantService.renouvelerSecret(c.marchand(), Duration.ofDays(7)).secret();
        String troisieme = merchantService.renouvelerSecret(c.marchand(), Duration.ofDays(1)).secret();
        webhookOperateur(c.reference(), PaymentStatus.SUCCESS);
        MerchantNotification n = notification(c.paiement());
        String evenement = n.getId().toString();
        MARCHAND.pour(evenement, FauxOperateur.repond(204, ""));
        passage(n.getId());

        FauxOperateur.Requete recue = MARCHAND.recuesPour(evenement).getLast();
        assertThat(signaturesRecues(evenement)).containsExactly(signatureAttendue(troisieme, recue),
                signatureAttendue(deuxieme, recue));
    }

    @Test
    void uneTransitionInvalideEstRefuseeEtLAuditNeContientAucunSecret() {
        Contexte c = paiementTransmis(true);
        assertThatThrownBy(() -> merchantService.renouvelerSecret(c.marchand(), Duration.ofDays(31)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("30 jours");
        assertThatThrownBy(() -> merchantService.renouvelerSecret(c.marchand(), Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);

        String nouveau = merchantService.renouvelerSecret(c.marchand(), Duration.ofDays(2)).secret();
        List<String> audit = auditEvents.findAll().stream()
                .filter(e -> "MERCHANT_NOTIFICATION_SECRET_RENEWED".equals(e.getAction())
                        && e.getDetails().startsWith("merchant=" + c.marchand()))
                .map(AuditEvent::getDetails).toList();
        assertThat(audit).singleElement().asString().contains("signe aussi jusqu'au")
                .doesNotContain(nouveau, c.secret(), "whsec_");
    }

    @Test
    void uneSignatureFausseOuUnCorpsModifieNeSeVerifientPas() {
        String corps = "{\"id\":\"e1\"}";
        String bonne = NotificationSender.signature("whsec_secret", 1_700_000_000L, corps);
        assertThat(NotificationSender.signature("whsec_autre", 1_700_000_000L, corps)).isNotEqualTo(bonne);
        assertThat(NotificationSender.signature("whsec_secret", 1_700_000_001L, corps)).as("horodatage signé").isNotEqualTo(bonne);
        assertThat(NotificationSender.signature("whsec_secret", 1_700_000_000L, corps + " ")).isNotEqualTo(bonne);
    }

    /** Le marchand est en panne puis revient : nouvelles tentatives, toujours avec le même identifiant. */
    @Test
    void uneNotificationRefuseeEstRetenteeAvecLeMemeIdentifiantPuisDelivree() {
        Contexte c = paiementTransmis(true);
        webhookOperateur(c.reference(), PaymentStatus.SUCCESS);
        MerchantNotification n = notification(c.paiement());
        String evenement = n.getId().toString();
        MARCHAND.pour(evenement, FauxOperateur.repond(503, ""));
        Instant t0 = HORLOGE.instant();

        assertThat(passage(n.getId())).singleElement().isInstanceOfSatisfying(Outcome.RetryScheduled.class, r -> {
            assertThat(r.error()).isEqualTo("HTTP 503");
            assertThat(r.nextAttemptAt()).isEqualTo(t0.plus(properties.backoff(1)));
        });
        assertThat(passage(n.getId())).as("pas encore échue").isEmpty();

        MARCHAND.pour(evenement, FauxOperateur.repond(204, ""));
        HORLOGE.avance(properties.backoff(1));
        assertThat(passage(n.getId())).singleElement().isInstanceOf(Outcome.Delivered.class);

        assertThat(MARCHAND.recuesPour(evenement)).hasSize(2)
                .allSatisfy(r -> assertThat(r.entete("X-NexusPay-Event-Id")).isEqualTo(evenement));
        assertThat(MARCHAND.recuesPour(evenement).get(0).corps())
                .as("mêmes octets à chaque tentative").isEqualTo(MARCHAND.recuesPour(evenement).get(1).corps());
    }

    @Test
    void unMarchandMuetEstCoupeAuBoutDuDelaiEtRetente() {
        Contexte c = paiementTransmis(true);
        webhookOperateur(c.reference(), PaymentStatus.SUCCESS);
        MerchantNotification n = notification(c.paiement());
        MARCHAND.pour(n.getId().toString(), FauxOperateur.silencieux(3_000));

        assertThat(passage(n.getId())).singleElement().isInstanceOfSatisfying(Outcome.RetryScheduled.class,
                r -> assertThat(r.error()).contains("délai"));
    }

    /** Un marchand définitivement injoignable : la notification est abandonnée, le paiement reste réussi. */
    @Test
    void apresLeNombreMaximalDeTentativesLaNotificationEstAbandonnee() {
        Contexte c = paiementTransmis(true);
        webhookOperateur(c.reference(), PaymentStatus.SUCCESS);
        MerchantNotification n = notification(c.paiement());
        MARCHAND.pour(n.getId().toString(), FauxOperateur.repond(500, ""));

        List<Outcome> tous = new ArrayList<>();
        for (int i = 0; i < properties.maxAttempts(); i++) {
            tous.addAll(passage(n.getId()));
            HORLOGE.avance(properties.maxDelay());
        }

        assertThat(tous).hasSize(properties.maxAttempts());
        assertThat(tous.getLast()).isInstanceOf(Outcome.Abandoned.class);
        assertThat(notifications.findById(n.getId()).orElseThrow().getStatus()).isEqualTo(NotificationStatus.FAILED);
        assertThat(payments.findById(c.paiement()).orElseThrow().getStatus()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(audit(c.paiement())).last().isEqualTo("MERCHANT_NOTIFICATION_FAILED");
        assertThat(MARCHAND.recuesPour(n.getId().toString())).hasSize(properties.maxAttempts());
    }

    /** Plusieurs instances réclament la même notification au même instant : une seule l'obtient. */
    @Test
    void vingtWorkersSimultanesUnSeulReclameLaNotification() throws Exception {
        Contexte c = paiementTransmis(true);
        webhookOperateur(c.reference(), PaymentStatus.SUCCESS);
        UUID id = notification(c.paiement()).getId();
        Instant now = HORLOGE.instant();
        CountDownLatch depart = new CountDownLatch(1);
        List<Future<Integer>> futurs = new ArrayList<>();

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 20; i++) {
                futurs.add(executor.submit(() -> {
                    depart.await();
                    Integer lignes = tx.execute(s -> notifications.claim(id, now, now.plus(properties.lease())));
                    return lignes;
                }));
            }
            depart.countDown();
        }
        int gagnants = 0;
        for (Future<Integer> f : futurs) {
            gagnants += f.get();
        }
        assertThat(gagnants).isEqualTo(1);
    }

    @Test
    void unDelaiSuperieurAuBailEstRefuseDesLaConfiguration() {
        assertThatThrownBy(() -> new NotificationProperties(20, 8, Duration.ofSeconds(10), Duration.ofHours(1),
                Duration.ofSeconds(2), Duration.ofSeconds(30), Duration.ofSeconds(30)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("doit être inférieur");
    }
}
