package tg.nexuspay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import tg.nexuspay.common.Hashing;
import tg.nexuspay.outbox.OutboxDispatcher;
import tg.nexuspay.payment.PaymentRepository;

/**
 * La réponse à une écriture et une relecture du même objet donnent <b>exactement</b> les mêmes dates.
 * <p>
 * La base ne garde que les microsecondes. Avec une horloge à la nanoseconde, la réponse 201 (objet encore en
 * mémoire) affichait 9 chiffres et la relecture 6 : deux textes différents pour la même date (constaté sur la
 * création, l'annulation et le remboursement). L'horloge de production est donc tronquée à la microseconde
 * ({@code TimeConfiguration}). Ce test utilise cette horloge réelle, non une horloge de test.
 * <p>
 * Répété : un instant dont les nanosecondes valent zéro passerait même avec l'ancienne horloge. Rejoué sur
 * PostgreSQL par {@code PrecisionDatesPostgresTest} (PostgreSQL arrondit à la microseconde là où H2 tronque).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(AuthentificationDeTest.class)
public class PrecisionDatesTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    ObjectMapper json;

    @Autowired
    OutboxDispatcher outbox;

    @Autowired
    PaymentRepository payments;

    private JsonNode lire(org.springframework.test.web.servlet.ResultActions r) throws Exception {
        return json.readTree(r.andReturn().getResponse().getContentAsString());
    }

    @RepeatedTest(3)
    public void reponseEtRelectureDonnentLesMemesDates() throws Exception {
        JsonNode cree = lire(mvc.perform(post("/api/v1/payments")
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType("application/json")
                        .content("{\"amount\":5000,\"provider\":\"TMONEY\",\"payerPhone\":\"+22890123456\",\"merchantReference\":\"DATES\"}"))
                .andExpect(status().isCreated()));
        String id = cree.get("id").asText();
        assertThat(cree).as("création").isEqualTo(lire(mvc.perform(get("/api/v1/payments/{id}", id))));

        // Annulation d'un autre paiement : réponse 200 puis relecture.
        String autre = lire(mvc.perform(post("/api/v1/payments")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType("application/json")
                .content("{\"amount\":5000,\"provider\":\"TMONEY\",\"payerPhone\":\"+22890123456\",\"merchantReference\":\"DATES\"}")))
                .get("id").asText();
        JsonNode annule = lire(mvc.perform(post("/api/v1/payments/{id}/cancel", autre)).andExpect(status().isOk()));
        assertThat(annule).as("annulation").isEqualTo(lire(mvc.perform(get("/api/v1/payments/{id}", autre))));

        // Remboursement : le premier paiement doit d'abord réussir.
        while (!outbox.dispatchDue().isEmpty()) {
            // référence opérateur enregistrée (base partagée : jusqu'à épuisement)
        }
        String reference = payments.findById(UUID.fromString(id)).orElseThrow().getProviderReference();
        String webhook = "{\"providerReference\": \"" + reference + "\", \"status\": \"SUCCESS\"}";
        mvc.perform(post("/api/v1/webhooks/tmoney")
                        .header("X-NexusPay-Signature", Hashing.hmacSha256Hex("test-tmoney-secret", webhook.getBytes(StandardCharsets.UTF_8)))
                        .contentType("application/json").content(webhook))
                .andExpect(status().isOk());
        JsonNode rembourse = lire(mvc.perform(post("/api/v1/payments/{id}/refunds", id)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType("application/json").content("{\"amount\":1000}"))
                .andExpect(status().isCreated()));
        assertThat(rembourse).as("remboursement")
                .isEqualTo(lire(mvc.perform(get("/api/v1/payments/{p}/refunds/{r}", id, rembourse.get("id").asText()))));
    }
}
