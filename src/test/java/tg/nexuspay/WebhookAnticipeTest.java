package tg.nexuspay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tg.nexuspay.audit.AuditEvent;
import tg.nexuspay.audit.AuditEventRepository;
import tg.nexuspay.common.Hashing;
import tg.nexuspay.outbox.OutboxDispatcher;
import tg.nexuspay.payment.Payment;
import tg.nexuspay.payment.PaymentRepository;
import tg.nexuspay.payment.PaymentStatus;
import tg.nexuspay.provider.MockTMoneyProvider;
import tg.nexuspay.webhook.WebhookService;

/**
 * Webhook reçu avant que sa référence opérateur soit connue : mis de côté, puis appliqué.
 * <p>
 * L'espion sur le simulateur T-Money permet de choisir la référence que « l'opérateur » renverra, et donc
 * d'envoyer le webhook correspondant <em>avant</em> que le dispatcher l'ait enregistrée.
 * <p>
 * Rejoué sur PostgreSQL par {@code WebhookAnticipePostgresTest}.
 */
@SpringBootTest
@AutoConfigureMockMvc
@org.springframework.context.annotation.Import(tg.nexuspay.AuthentificationDeTest.class)
public class WebhookAnticipeTest {

    private static final String SECRET = "test-tmoney-secret";

    @Autowired
    MockMvc mvc;

    @Autowired
    ObjectMapper json;

    @Autowired
    OutboxDispatcher dispatcher;

    @Autowired
    WebhookService webhookService;

    @Autowired
    PaymentRepository payments;

    @Autowired
    AuditEventRepository auditEvents;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MeterRegistry metrics;

    @MockitoSpyBean
    MockTMoneyProvider tmoney;

    /** Crée un paiement dont l'opérateur renverra {@code reference} quand le dispatcher l'appellera. */
    private UUID creer(String reference) throws Exception {
        MvcResult r = mvc.perform(post("/api/v1/payments")
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType("application/json")
                        .content("""
                                {"amount": 5000, "provider": "TMONEY", "payerPhone": "+22890123456", "merchantReference": "ANT-1"}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        UUID id = UUID.fromString(json.readTree(r.getResponse().getContentAsString()).get("id").asText());
        doReturn(reference).when(tmoney).initiate(argThat((Payment p) -> p != null && id.equals(p.getId())));
        return id;
    }

    private int webhook(String reference, PaymentStatus statut) throws Exception {
        String corps = "{\"providerReference\": \"" + reference + "\", \"status\": \"" + statut + "\"}";
        return mvc.perform(post("/api/v1/webhooks/tmoney")
                        .header("X-NexusPay-Signature",
                                Hashing.hmacSha256Hex(SECRET, corps.getBytes(StandardCharsets.UTF_8)))
                        .contentType("application/json")
                        .content(corps))
                .andReturn().getResponse().getStatus();
    }

    private void toutDispatcher() {
        while (!dispatcher.dispatchDue().isEmpty()) {
            // on continue
        }
    }

    private Payment paiement(UUID id) {
        return payments.findById(id).orElseThrow();
    }

    private List<String> audit(UUID id) {
        return auditEvents.findByPaymentIdOrderByIdAsc(id).stream().map(AuditEvent::getAction).toList();
    }

    private long enAttente(String reference) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM webhook_inbox WHERE provider_reference = ?",
                Long.class, reference);
    }

    private static String reference() {
        return "TM-ANT-" + UUID.randomUUID();
    }

    @Test
    void unWebhookArriveAvantLaReferenceEstMisDeCotePuisApplique() throws Exception {
        String ref = reference();
        UUID id = creer(ref);

        assertThat(webhook(ref, PaymentStatus.SUCCESS)).isEqualTo(202);
        assertThat(enAttente(ref)).isEqualTo(1);
        assertThat(paiement(id).getStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_events WHERE action = 'WEBHOOK_DEFERRED'"
                + " AND details LIKE ?", Long.class, "%" + ref + "%")).isEqualTo(1);

        toutDispatcher();
        assertThat(paiement(id).getProviderReference()).isEqualTo(ref);
        assertThat(paiement(id).getStatus()).as("pas encore réconcilié").isEqualTo(PaymentStatus.PENDING);

        webhookService.reconcilierAnticipes();

        assertThat(paiement(id).getStatus()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(audit(id)).containsExactly("PAYMENT_CREATED", "PROVIDER_INITIATED", "PAYMENT_SUCCESS");
        assertThat(auditEvents.findByPaymentIdOrderByIdAsc(id).getLast().getDetails()).contains("anticipé");
        assertThat(enAttente(ref)).isZero();
    }

    @Test
    void unRejeuIdentiqueEstAbsorbeEtUnWebhookContradictoireRefuse() throws Exception {
        String ref = reference();
        creer(ref);

        assertThat(webhook(ref, PaymentStatus.FAILED)).isEqualTo(202);
        assertThat(webhook(ref, PaymentStatus.FAILED)).as("rejeu").isEqualTo(202);
        assertThat(enAttente(ref)).isEqualTo(1);

        String corps = "{\"providerReference\": \"" + ref + "\", \"status\": \"SUCCESS\"}";
        mvc.perform(post("/api/v1/webhooks/tmoney")
                        .header("X-NexusPay-Signature", Hashing.hmacSha256Hex(SECRET, corps.getBytes(StandardCharsets.UTF_8)))
                        .contentType("application/json").content(corps))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("WEBHOOK_STATUS_CONFLICT"));
        assertThat(jdbc.queryForObject("SELECT status FROM webhook_inbox WHERE provider_reference = ?",
                String.class, ref)).isEqualTo("FAILED");
    }

    @Test
    void uneSignatureInvalideNeMetRienDeCote() throws Exception {
        String ref = reference();
        String corps = "{\"providerReference\": \"" + ref + "\", \"status\": \"SUCCESS\"}";
        mvc.perform(post("/api/v1/webhooks/tmoney")
                        .header("X-NexusPay-Signature", "falsifiee")
                        .contentType("application/json").content(corps))
                .andExpect(status().isUnauthorized());
        assertThat(enAttente(ref)).isZero();
    }

    @Test
    void reconcilierDeuxFoisNAppliqueQuUneFois() throws Exception {
        String ref = reference();
        UUID id = creer(ref);
        webhook(ref, PaymentStatus.SUCCESS);
        toutDispatcher();

        webhookService.reconcilierAnticipes();
        webhookService.reconcilierAnticipes();

        assertThat(audit(id).stream().filter("PAYMENT_SUCCESS"::equals)).hasSize(1);
    }

    /** Plusieurs instances réconcilient en même temps : le DELETE conditionnel n'en laisse passer qu'une. */
    @Test
    void dixReconciliationsSimultaneesNAppliquentQuUneFois() throws Exception {
        String ref = reference();
        UUID id = creer(ref);
        webhook(ref, PaymentStatus.SUCCESS);
        toutDispatcher();

        CountDownLatch depart = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 10; i++) {
                executor.submit(() -> {
                    depart.await();
                    return webhookService.reconcilierAnticipes();
                });
            }
            depart.countDown();
        }

        assertThat(paiement(id).getStatus()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(audit(id).stream().filter("PAYMENT_SUCCESS"::equals)).hasSize(1);
        assertThat(enAttente(ref)).isZero();
    }

    /**
     * Un FAILED anticipé est mis de côté ; la référence arrive ; un SUCCESS « normal » est appliqué avant la
     * réconciliation. Le FAILED, désormais contradictoire, est tracé et retiré — sans lever, sinon il
     * reviendrait à chaque passage.
     */
    @Test
    void unWebhookAnticipeDevenuContradictoireEstTraceEtRetire() throws Exception {
        String ref = reference();
        UUID id = creer(ref);
        webhook(ref, PaymentStatus.FAILED);
        toutDispatcher();
        assertThat(webhook(ref, PaymentStatus.SUCCESS)).isEqualTo(200);

        webhookService.reconcilierAnticipes();

        assertThat(paiement(id).getStatus()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(audit(id)).last().isEqualTo("WEBHOOK_CONFLICT");
        assertThat(enAttente(ref)).isZero();
    }

    @Test
    void laJaugeDesWebhooksEnAttenteCorrespondALaBase() throws Exception {
        String ref = reference();
        creer(ref);
        webhook(ref, PaymentStatus.SUCCESS);

        long enBase = jdbc.queryForObject("SELECT COUNT(*) FROM webhook_inbox", Long.class);
        assertThat(enBase).isPositive();
        assertThat(metrics.get("nexuspay.webhook.inbox").gauge().value()).isEqualTo(enBase);
    }
}
