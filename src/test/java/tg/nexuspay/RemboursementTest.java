package tg.nexuspay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tg.nexuspay.api.CreateRefundRequest;
import tg.nexuspay.common.BusinessException;
import tg.nexuspay.common.Hashing;
import tg.nexuspay.exercices.TestClock;
import tg.nexuspay.merchant.MerchantService;
import tg.nexuspay.outbox.OutboxDispatcher;
import tg.nexuspay.payment.Payment;
import tg.nexuspay.payment.PaymentRepository;
import tg.nexuspay.provider.MockTMoneyProvider;
import tg.nexuspay.provider.ProviderCode;
import tg.nexuspay.provider.ProviderException;
import tg.nexuspay.refund.Refund;
import tg.nexuspay.refund.RefundDispatcher;
import tg.nexuspay.refund.RefundService;

/**
 * Remboursements totaux et partiels : API, envoi à l'opérateur hors transaction, reprises, plafond du montant
 * remboursable sous concurrence, idempotence, notifications.
 * <p>
 * Horloge de test en 2029 : les notifications créées ici ne sont jamais échues pour les autres classes (base
 * partagée). Rejoué sur PostgreSQL par {@code RemboursementPostgresTest} (verrou {@code FOR UPDATE}).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(AuthentificationDeTest.class)
public class RemboursementTest {

    private static final TestClock HORLOGE = TestClock.at(Instant.parse("2029-06-01T10:00:00Z"));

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
    OutboxDispatcher outbox;

    @Autowired
    RefundDispatcher dispatcher;

    @Autowired
    RefundService refundService;

    @Autowired
    PaymentRepository payments;

    @Autowired
    MerchantService merchantService;

    @Autowired
    JdbcTemplate jdbc;

    @MockitoSpyBean
    MockTMoneyProvider tmoney;

    /** Paiement T-Money de 5 000 F, validé par le client (webhook SUCCESS), pour la clé d'API donnée. */
    private UUID paiementReussi(String cleApi) throws Exception {
        String corps = mvc.perform(post("/api/v1/payments")
                        .header("Authorization", "Bearer " + cleApi)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType("application/json")
                        .content("{\"amount\":5000,\"provider\":\"TMONEY\",\"payerPhone\":\"+22890123456\",\"merchantReference\":\"RMB\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        UUID id = UUID.fromString(json.readTree(corps).get("id").asText());
        while (!outbox.dispatchDue().isEmpty()) {
            // jusqu'à ce que la référence soit enregistrée (base partagée)
        }
        String reference = payments.findById(id).orElseThrow().getProviderReference();
        String webhook = "{\"providerReference\": \"" + reference + "\", \"status\": \"SUCCESS\"}";
        mvc.perform(post("/api/v1/webhooks/tmoney")
                        .header("X-NexusPay-Signature", Hashing.hmacSha256Hex("test-tmoney-secret", webhook.getBytes(StandardCharsets.UTF_8)))
                        .contentType("application/json").content(webhook))
                .andExpect(status().isOk());
        return id;
    }

    private UUID paiementReussi() throws Exception {
        return paiementReussi(MarchandsDeTest.CLE_A);
    }

    private ResultActions rembourser(UUID paiement, String cle, String corps) throws Exception {
        return mvc.perform(post("/api/v1/payments/{id}/refunds", paiement)
                .header("Idempotency-Key", cle)
                .contentType("application/json")
                .content(corps));
    }

    private UUID idDe(ResultActions r) throws Exception {
        return UUID.fromString(json.readTree(r.andReturn().getResponse().getContentAsString()).get("id").asText());
    }

    private void envoyerTout() {
        for (int passage = 0; passage < 50; passage++) {
            if (dispatcher.dispatchDue().isEmpty()) {
                return;
            }
        }
        throw new AssertionError("les remboursements ne s'épuisent pas");
    }

    private static Refund le(UUID refundId) {
        return argThat(r -> r != null && refundId.equals(r.getId()));
    }

    private List<String> audit(UUID paiement, String action) {
        return jdbc.queryForList("SELECT details FROM audit_events WHERE payment_id = ? AND action = ? ORDER BY id",
                String.class, paiement, action);
    }

    @Test
    void remboursementTotalEnvoyeALOperateurHorsCreation() throws Exception {
        UUID paiement = paiementReussi();

        ResultActions cree = rembourser(paiement, UUID.randomUUID().toString(), "{\"amount\":5000,\"reason\":\"Commande annulée\"}")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.amount").value(5000))
                .andExpect(jsonPath("$.paymentId").value(paiement.toString()))
                .andExpect(jsonPath("$.reason").value("Commande annulée"))
                .andExpect(jsonPath("$.providerReference").isEmpty());
        UUID remboursement = idDe(cree);
        cree.andExpect(header().string("Location", "/api/v1/payments/" + paiement + "/refunds/" + remboursement));

        envoyerTout();

        mvc.perform(get("/api/v1/payments/{p}/refunds/{r}", paiement, remboursement))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.providerReference").value(org.hamcrest.Matchers.startsWith("TMR-")))
                .andExpect(jsonPath("$.completedAt").isNotEmpty());
        // Le paiement, lui, reste SUCCESS : un statut final ne change plus.
        mvc.perform(get("/api/v1/payments/{id}", paiement)).andExpect(jsonPath("$.status").value("SUCCESS"));
        verify(tmoney, times(1)).refund(any(Payment.class), le(remboursement));
        assertThat(audit(paiement, "REFUND_REQUESTED")).singleElement().asString().contains("amount=5000").doesNotContain("Commande");
        assertThat(audit(paiement, "REFUND_SUCCEEDED")).hasSize(1);
    }

    @Test
    void remboursementsPartielsPlafonnesAuMontantDuPaiement() throws Exception {
        UUID paiement = paiementReussi();
        rembourser(paiement, UUID.randomUUID().toString(), "{\"amount\":2000}").andExpect(status().isCreated());
        rembourser(paiement, UUID.randomUUID().toString(), "{\"amount\":3000}").andExpect(status().isCreated());

        rembourser(paiement, UUID.randomUUID().toString(), "{\"amount\":1}")
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("REFUND_AMOUNT_EXCEEDED"))
                .andExpect(jsonPath("$.detail").value("Montant demandé (1) supérieur au montant encore remboursable (0)."));

        mvc.perform(get("/api/v1/payments/{id}/refunds", paiement))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].amount").value(2000))
                .andExpect(jsonPath("$[1].amount").value(3000));
    }

    @Test
    void unRemboursementRefuseLibereSonMontant() throws Exception {
        UUID paiement = paiementReussi();
        UUID refuse = idDe(rembourser(paiement, UUID.randomUUID().toString(), "{\"amount\":5000}").andExpect(status().isCreated()));
        doThrow(new ProviderException.Rejected(ProviderCode.TMONEY, "HTTP 422")).when(tmoney).refund(any(Payment.class), le(refuse));

        envoyerTout();

        mvc.perform(get("/api/v1/payments/{p}/refunds/{r}", paiement, refuse)).andExpect(jsonPath("$.status").value("FAILED"));
        verify(tmoney, times(1)).refund(any(Payment.class), le(refuse)); // refus définitif : pas de reprise
        assertThat(audit(paiement, "REFUND_FAILED")).singleElement().asString().contains("refusé par l'opérateur");
        rembourser(paiement, UUID.randomUUID().toString(), "{\"amount\":5000}").andExpect(status().isCreated());
    }

    @Test
    void echecTemporaireRepris() throws Exception {
        UUID paiement = paiementReussi();
        UUID remboursement = idDe(rembourser(paiement, UUID.randomUUID().toString(), "{\"amount\":1500}"));
        doThrow(new ProviderException.Transient(ProviderCode.TMONEY, "HTTP 503", null))
                .doCallRealMethod()
                .when(tmoney).refund(any(Payment.class), le(remboursement));

        envoyerTout();
        mvc.perform(get("/api/v1/payments/{p}/refunds/{r}", paiement, remboursement)).andExpect(jsonPath("$.status").value("PENDING"));

        HORLOGE.avance(Duration.ofMinutes(1));
        envoyerTout();

        mvc.perform(get("/api/v1/payments/{p}/refunds/{r}", paiement, remboursement)).andExpect(jsonPath("$.status").value("SUCCESS"));
        verify(tmoney, times(2)).refund(any(Payment.class), le(remboursement));
        assertThat(audit(paiement, "REFUND_ATTEMPT_FAILED")).hasSize(1);
    }

    @Test
    void idempotence() throws Exception {
        UUID paiement = paiementReussi();
        String cle = UUID.randomUUID().toString();
        UUID premier = idDe(rembourser(paiement, cle, "{\"amount\":1000}").andExpect(status().isCreated()));

        UUID rejeu = idDe(rembourser(paiement, cle, "{\"amount\":1000}")
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replayed", "true")));
        assertThat(rejeu).isEqualTo(premier);

        rembourser(paiement, cle, "{\"amount\":2000}")
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
        mvc.perform(post("/api/v1/payments/{id}/refunds", paiement).contentType("application/json").content("{\"amount\":1000}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MISSING_HEADER"));
        assertThat(audit(paiement, "REFUND_REQUESTED")).hasSize(1);
    }

    @Test
    void demandesRefusees() throws Exception {
        UUID reussi = paiementReussi();
        rembourser(reussi, UUID.randomUUID().toString(), "{\"amount\":0}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("amount doit être strictement positif")));
        rembourser(reussi, UUID.randomUUID().toString(), "{\"amount\":1000}")
                .andExpect(status().isCreated());

        // Paiement d'un autre marchand : 404, comme s'il n'existait pas.
        mvc.perform(post("/api/v1/payments/{id}/refunds", reussi)
                        .header("Authorization", "Bearer " + MarchandsDeTest.CLE_B)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType("application/json").content("{\"amount\":1000}"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/payments/{id}/refunds", reussi).header("Authorization", "Bearer " + MarchandsDeTest.CLE_B))
                .andExpect(status().isNotFound());

        // Paiement encore PENDING : pas de remboursement.
        String corps = mvc.perform(post("/api/v1/payments")
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType("application/json")
                        .content("{\"amount\":5000,\"provider\":\"TMONEY\",\"payerPhone\":\"+22890123456\",\"merchantReference\":\"RMB\"}"))
                .andReturn().getResponse().getContentAsString();
        UUID enAttente = UUID.fromString(json.readTree(corps).get("id").asText());
        rembourser(enAttente, UUID.randomUUID().toString(), "{\"amount\":1000}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REFUND_NOT_ALLOWED"))
                .andExpect(jsonPath("$.detail").value("Seul un paiement SUCCESS peut être remboursé (statut actuel : PENDING)."));
    }

    /**
     * Dix demandes simultanées de 1 000 F sur un paiement de 5 000 F : exactement cinq acceptées. Sans le verrou
     * sur le paiement, plusieurs demandes liraient le même montant engagé et le total dépasserait 5 000 F.
     */
    @Test
    void demandesSimultaneesNeDepassentJamaisLeMontant() throws Exception {
        UUID paiement = paiementReussi();
        CountDownLatch depart = new CountDownLatch(1);
        List<Future<Boolean>> resultats = new ArrayList<>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 10; i++) {
                resultats.add(executor.submit(() -> {
                    depart.await();
                    try {
                        refundService.create(MarchandsDeTest.A, paiement, UUID.randomUUID().toString(),
                                new CreateRefundRequest(1000L, null));
                        return true;
                    } catch (BusinessException e) {
                        return false;
                    }
                }));
            }
            depart.countDown();
        }
        int acceptes = 0;
        for (Future<Boolean> f : resultats) {
            acceptes += f.get() ? 1 : 0;
        }
        assertThat(acceptes).isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT SUM(amount) FROM refunds WHERE payment_id = ?", Long.class, paiement))
                .isEqualTo(5000);
    }

    @Test
    void leMarchandEstNotifieDuResultat() throws Exception {
        MerchantService.NouveauMarchand m = merchantService.creer("Remboursements " + UUID.randomUUID(),
                "https://marchand.invalid/notifications");
        UUID paiement = paiementReussi(m.cleApi());
        UUID reussi = idDe(mvc.perform(post("/api/v1/payments/{id}/refunds", paiement)
                .header("Authorization", "Bearer " + m.cleApi())
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType("application/json").content("{\"amount\":1000}")));
        UUID echoue = idDe(mvc.perform(post("/api/v1/payments/{id}/refunds", paiement)
                .header("Authorization", "Bearer " + m.cleApi())
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType("application/json").content("{\"amount\":1000}")));
        doThrow(new ProviderException.Rejected(ProviderCode.TMONEY, "HTTP 422")).when(tmoney).refund(any(Payment.class), le(echoue));

        envoyerTout();

        List<java.util.Map<String, Object>> notifs = jdbc.queryForList(
                "SELECT subject_id, event_type, payload FROM merchant_notifications WHERE payment_id = ? ORDER BY event_type", paiement);
        assertThat(notifs).extracting(n -> n.get("event_type")).containsExactly("payment.succeeded", "refund.failed", "refund.succeeded");
        java.util.Map<String, Object> succes = notifs.get(2);
        assertThat(succes.get("subject_id").toString()).isEqualTo(reussi.toString());
        JsonNode data = json.readTree((String) succes.get("payload")).get("data");
        assertThat(data.get("id").asText()).isEqualTo(reussi.toString());
        assertThat(data.get("status").asText()).isEqualTo("SUCCESS");
        assertThat(notifs.get(1).get("subject_id").toString()).isEqualTo(echoue.toString());
    }
}
