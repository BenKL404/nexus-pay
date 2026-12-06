package tg.nexuspay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tg.nexuspay.common.Hashing;
import tg.nexuspay.outbox.OutboxDispatcher;
import tg.nexuspay.payment.PaymentRepository;

@SpringBootTest
@AutoConfigureMockMvc
@org.springframework.context.annotation.Import(tg.nexuspay.AuthentificationDeTest.class)
public class PaymentApiTest {

    private static final String TMONEY_SECRET = "test-tmoney-secret";

    @Autowired
    MockMvc mvc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    PaymentRepository payments;

    @Autowired
    OutboxDispatcher dispatcher;

    private String body(long amount, String reference) {
        return """
                {"amount": %d, "provider": "TMONEY", "payerPhone": "+22890123456", "merchantReference": "%s"}
                """.formatted(amount, reference);
    }

    private JsonNode createPayment(String key, String json) throws Exception {
        MvcResult result = mvc.perform(post("/api/v1/payments")
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    /**
     * Fait passer le dispatcher d'outbox (désactivé en tâche de fond pendant les tests), puis relit le
     * paiement : c'est à ce moment seulement qu'il reçoit sa référence opérateur. On boucle, car un
     * passage ne traite que {@code batch-size} tâches et la base est partagée avec d'autres tests.
     */
    private JsonNode initier(JsonNode payment) throws Exception {
        while (!dispatcher.dispatchDue().isEmpty()) {
            // on continue
        }
        MvcResult result = mvc.perform(get("/api/v1/payments/" + payment.get("id").asText()))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private String webhook(String providerReference, String status) {
        return """
                {"providerReference": "%s", "status": "%s"}
                """.formatted(providerReference, status).trim();
    }

    @Test
    void creeUnPaiementEnAttente() throws Exception {
        JsonNode payment = createPayment(UUID.randomUUID().toString(), body(5000, "CMD-100"));

        assertThat(payment.get("status").asText()).isEqualTo("PENDING");
        assertThat(payment.get("currency").asText()).isEqualTo("XOF");
        // Outbox : l'opérateur n'a pas encore été appelé au moment de la réponse 201.
        assertThat(payment.get("providerReference").isNull()).isTrue();

        JsonNode initie = initier(payment);
        assertThat(initie.get("providerReference").asText()).startsWith("TM-");
        assertThat(initie.get("status").asText()).isEqualTo("PENDING");
    }

    @Test
    void memeCleEtMemeRequeteRenvoientLeMemePaiementSansDoublon() throws Exception {
        String key = UUID.randomUUID().toString();
        String json = body(7500, "CMD-200");
        JsonNode first = createPayment(key, json);
        long countAfterFirst = payments.count();

        mvc.perform(post("/api/v1/payments")
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(first.get("id").asText()));

        assertThat(payments.count()).isEqualTo(countAfterFirst);
    }

    @Test
    void memeCleAvecUneAutreRequeteEstRefusee() throws Exception {
        String key = UUID.randomUUID().toString();
        createPayment(key, body(1000, "CMD-300"));

        mvc.perform(post("/api/v1/payments")
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(9999, "CMD-300")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
    }

    @Test
    void sansCleIdempotenceLaRequeteEstRefusee() throws Exception {
        mvc.perform(post("/api/v1/payments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(1000, "CMD-400")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void numeroDeTelephoneInvalideRefuse() throws Exception {
        mvc.perform(post("/api/v1/payments")
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"amount": 1000, "provider": "TMONEY", "payerPhone": "90123456", "merchantReference": "CMD-500"}
                                """))
                .andExpect(status().isBadRequest());
    }

    @Test
    void webhookSigneValideLePaiementEtLaisseUneTraceAudit() throws Exception {
        JsonNode payment = initier(createPayment(UUID.randomUUID().toString(), body(2500, "CMD-600")));
        String id = payment.get("id").asText();
        String json = webhook(payment.get("providerReference").asText(), "SUCCESS");

        mvc.perform(post("/api/v1/webhooks/tmoney")
                        .header("X-NexusPay-Signature", sign(json))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"));

        mvc.perform(get("/api/v1/payments/" + id))
                .andExpect(jsonPath("$.status").value("SUCCESS"));

        mvc.perform(get("/api/v1/payments/" + id + "/audit"))
                .andExpect(jsonPath("$.length()").value(3))
                .andExpect(jsonPath("$[0].action").value("PAYMENT_CREATED"))
                .andExpect(jsonPath("$[1].action").value("PROVIDER_INITIATED"))
                .andExpect(jsonPath("$[2].action").value("PAYMENT_SUCCESS"));
    }

    @Test
    void webhookAvecMauvaiseSignatureEstRejete() throws Exception {
        JsonNode payment = initier(createPayment(UUID.randomUUID().toString(), body(2500, "CMD-700")));
        String json = webhook(payment.get("providerReference").asText(), "SUCCESS");

        mvc.perform(post("/api/v1/webhooks/tmoney")
                        .header("X-NexusPay-Signature", "signature-falsifiee")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_SIGNATURE"));

        mvc.perform(get("/api/v1/payments/" + payment.get("id").asText()))
                .andExpect(jsonPath("$.status").value("PENDING"));
    }

    @Test
    void webhookRejoueEstIgnoreEtWebhookContradictoireRefuse() throws Exception {
        JsonNode payment = initier(createPayment(UUID.randomUUID().toString(), body(2500, "CMD-800")));
        String reference = payment.get("providerReference").asText();
        String success = webhook(reference, "SUCCESS");
        String failed = webhook(reference, "FAILED");

        for (int i = 0; i < 2; i++) {
            mvc.perform(post("/api/v1/webhooks/tmoney")
                            .header("X-NexusPay-Signature", sign(success))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(success))
                    .andExpect(status().isOk());
        }

        mvc.perform(post("/api/v1/webhooks/tmoney")
                        .header("X-NexusPay-Signature", sign(failed))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(failed))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("WEBHOOK_STATUS_CONFLICT"));
    }

    // --- Défauts du contrat trouvés en écrivant le guide des intégrateurs -------------------------

    /** Jackson tronquait 5000.5 en 5000 : un paiement d'un autre montant, sans erreur. */
    @Test
    void unMontantDecimalEstRefuseEtNonTronque() throws Exception {
        long avant = payments.count();
        for (String montant : new String[]{"5000.5", "5000.0"}) {
            mvc.perform(post("/api/v1/payments")
                            .header("Idempotency-Key", UUID.randomUUID().toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"amount": %s, "provider": "TMONEY", "payerPhone": "+22890123456", "merchantReference": "DEC"}
                                    """.formatted(montant)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("MALFORMED_JSON"))
                    .andExpect(jsonPath("$.detail").value("amount doit être un nombre entier"));
        }
        assertThat(payments.count()).isEqualTo(avant);
    }

    @Test
    void unOperateurInconnuEstNommeAvecLesValeursAcceptees() throws Exception {
        mvc.perform(post("/api/v1/payments")
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"amount": 5000, "provider": "WAVE", "payerPhone": "+22890123456", "merchantReference": "OP"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MALFORMED_JSON"))
                .andExpect(jsonPath("$.detail").value("provider doit valoir TMONEY ou FLOOZ"));
    }

    /** Sans gestionnaire, Spring répondait 400 dans son propre format, sans « code » : contrat RFC 9457 rompu. */
    @Test
    void unIdentifiantMalFormeRespecteLeFormatDErreur() throws Exception {
        mvc.perform(get("/api/v1/payments/pas-un-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.detail").value("id doit être un identifiant UUID"));
    }

    @Test
    void unJsonTronqueGardeLeMessageGenerique() throws Exception {
        mvc.perform(post("/api/v1/payments")
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\": 5000,"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MALFORMED_JSON"))
                .andExpect(jsonPath("$.detail").value("Corps de requête illisible."));
    }

    private static String sign(String json) {
        return Hashing.hmacSha256Hex(TMONEY_SECRET, json.getBytes(StandardCharsets.UTF_8));
    }
}
