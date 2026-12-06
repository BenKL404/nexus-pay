package tg.nexuspay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import tg.nexuspay.common.Hashing;
import tg.nexuspay.exercices.TestClock;
import tg.nexuspay.outbox.OutboxDispatcher;
import tg.nexuspay.outbox.OutboxProperties;
import tg.nexuspay.payment.Payment;
import tg.nexuspay.payment.PaymentRepository;
import tg.nexuspay.payment.PaymentStatus;
import tg.nexuspay.provider.MockTMoneyProvider;
import tg.nexuspay.webhook.WebhookInboxProperties;
import tg.nexuspay.webhook.WebhookOrphans;
import tg.nexuspay.webhook.WebhookService;

/**
 * Webhooks restés sans paiement : archivés comme orphelins après {@code nexuspay.webhook-inbox.orphan-after}.
 * <p>
 * Horloge de test réglée en 2028 : les webhooks laissés en attente par les autres classes (base partagée)
 * seront archivés eux aussi, d'où des assertions qui ne portent que sur les références de ce test.
 * <p>
 * Rejoué sur PostgreSQL par {@code WebhookOrphansPostgresTest} : le second archivage d'une même référence
 * y vérifie qu'aucune contrainte d'unicité n'invalide la transaction.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(AuthentificationDeTest.class)
public class WebhookOrphansTest {

    private static final TestClock HORLOGE = TestClock.at(Instant.parse("2028-01-01T10:00:00Z"));
    private static final String SECRET = "test-tmoney-secret";

    @TestBean
    Clock clock;

    static Clock clock() {
        return HORLOGE;
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    ObjectMapper json;

    @Autowired
    WebhookOrphans orphelins;

    @Autowired
    WebhookService webhookService;

    @Autowired
    WebhookInboxProperties properties;

    @Autowired
    OutboxProperties outboxProperties;

    @Autowired
    OutboxDispatcher dispatcher;

    @Autowired
    PaymentRepository payments;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MeterRegistry metrics;

    @MockitoSpyBean
    MockTMoneyProvider tmoney;

    private static String referenceUnique() {
        return "TM-ORPH-" + UUID.randomUUID();
    }

    private int webhook(String reference, PaymentStatus statut) throws Exception {
        String corps = "{\"providerReference\": \"" + reference + "\", \"status\": \"" + statut + "\"}";
        return mvc.perform(post("/api/v1/webhooks/tmoney")
                        .header("X-NexusPay-Signature", Hashing.hmacSha256Hex(SECRET, corps.getBytes(StandardCharsets.UTF_8)))
                        .contentType("application/json")
                        .content(corps))
                .andReturn().getResponse().getStatus();
    }

    /**
     * Un passage n'archive que {@code batch-size} webhooks : boucler, la base étant partagée. Boucle bornée : si
     * un webhook archivé restait dans la boîte d'attente, il serait réarchivé à chaque passage et le test
     * tournerait sans fin au lieu d'échouer (constaté en sabotant le retrait).
     */
    private void archiverTout() {
        for (int passage = 0; passage < 50; passage++) {
            if (orphelins.archiverOrphelins() == 0) {
                return;
            }
        }
        throw new AssertionError("l'archivage ne s'épuise pas : un webhook archivé est-il resté en attente ?");
    }

    private long enAttente(String reference) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM webhook_inbox WHERE provider_reference = ?", Long.class, reference);
    }

    private List<String> archives(String reference) {
        return jdbc.queryForList("SELECT status FROM webhook_orphans WHERE provider = 'TMONEY' AND provider_reference = ?",
                String.class, reference);
    }

    private List<String> audit(String reference) {
        return jdbc.queryForList("SELECT details FROM audit_events WHERE action = 'WEBHOOK_ORPHANED' AND details LIKE ?",
                String.class, "%reference=" + reference + " %");
    }

    private double compteur() {
        Counter c = metrics.find("nexuspay.webhook.orphans").tag("provider", "TMONEY").counter();
        return c == null ? 0 : c.count();
    }

    @Test
    void unWebhookSansPaiementEstArchiveApresLeDelaiPasAvant() throws Exception {
        String reference = referenceUnique();
        assertThat(webhook(reference, PaymentStatus.SUCCESS)).as("mis de côté").isEqualTo(202);

        HORLOGE.avance(properties.orphanAfter().minusSeconds(1));
        archiverTout();
        assertThat(enAttente(reference)).as("une seconde avant le délai").isEqualTo(1);
        assertThat(archives(reference)).isEmpty();
        // Relevé seulement maintenant : ce premier passage a archivé les webhooks plus anciens laissés par les
        // autres classes de test (base partagée). Relevé avant lui, le compteur montait de 4 sur la CI.
        double avant = compteur();

        HORLOGE.avance(Duration.ofSeconds(2));
        archiverTout();

        assertThat(enAttente(reference)).isZero();
        assertThat(archives(reference)).containsExactly("SUCCESS");
        assertThat(audit(reference)).singleElement().asString().contains("status=SUCCESS", "aucun paiement après PT1H");
        assertThat(compteur()).isEqualTo(avant + 1);
    }

    /**
     * La référence est apparue mais la réconciliation n'est pas encore passée : ce n'est pas un orphelin, la
     * réconciliation doit pouvoir l'appliquer.
     */
    @Test
    void unWebhookDontLePaiementEstApparuNEstPasArchive() throws Exception {
        String reference = referenceUnique();
        String corps = "{\"amount\": 5000, \"provider\": \"TMONEY\", \"payerPhone\": \"+22890123456\", \"merchantReference\": \"ORPH\"}";
        String reponse = mvc.perform(post("/api/v1/payments").header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType("application/json").content(corps)).andReturn().getResponse().getContentAsString();
        UUID id = UUID.fromString(json.readTree(reponse).get("id").asText());
        doReturn(reference).when(tmoney).initiate(argThat((Payment p) -> p != null && id.equals(p.getId())));

        assertThat(webhook(reference, PaymentStatus.SUCCESS)).as("avant la référence").isEqualTo(202);
        while (!dispatcher.dispatchDue().isEmpty()) {
            // la référence est enregistrée
        }
        HORLOGE.avance(properties.orphanAfter().plusMinutes(1));
        archiverTout();

        assertThat(archives(reference)).isEmpty();
        assertThat(enAttente(reference)).isEqualTo(1);
        while (webhookService.reconcilierAnticipes() > 0) {
            // jusqu'à épuisement
        }
        assertThat(payments.findById(id).orElseThrow().getStatus()).isEqualTo(PaymentStatus.SUCCESS);
    }

    /**
     * L'opérateur renvoie un webhook déjà archivé : il repasse par la boîte d'attente puis est archivé une seconde
     * fois. Sur PostgreSQL, une contrainte d'unicité sur la référence ferait échouer toute la transaction.
     */
    @Test
    void unWebhookRenvoyeApresArchivageEstArchiveUneSecondeFois() throws Exception {
        String reference = referenceUnique();
        webhook(reference, PaymentStatus.FAILED);
        HORLOGE.avance(properties.orphanAfter().plusSeconds(1));
        archiverTout();

        assertThat(webhook(reference, PaymentStatus.FAILED)).isEqualTo(202);
        HORLOGE.avance(properties.orphanAfter().plusSeconds(1));
        archiverTout();

        assertThat(archives(reference)).containsExactly("FAILED", "FAILED");
        assertThat(enAttente(reference)).isZero();
    }

    @Test
    void unDelaiInferieurALaFenetreDeRepriseDeLOutboxEstRefuseAuDemarrage() {
        // Réglages par défaut : 5 baux de 30 s + reprises de 2, 4, 8 et 16 s = 3 min.
        assertThatThrownBy(() -> new WebhookOrphans(null, null, null, HORLOGE,
                new WebhookInboxProperties(Duration.ofMinutes(3), 100), outboxProperties, metrics))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("fenêtre de reprise de l'outbox (PT3M)");
        new WebhookOrphans(null, null, null, HORLOGE,
                new WebhookInboxProperties(Duration.ofMinutes(3).plusSeconds(1), 100), outboxProperties, metrics);

        assertThatThrownBy(() -> new WebhookInboxProperties(Duration.ZERO, 100)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WebhookInboxProperties(Duration.ofHours(1), 0)).isInstanceOf(IllegalArgumentException.class);
    }
}
