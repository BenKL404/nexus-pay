package tg.nexuspay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import tg.nexuspay.payment.PaymentService;

/**
 * Recherche d'un paiement par la référence de commande du marchand : {@code GET /api/v1/payments?merchantReference=…}.
 * <p>
 * La base est partagée entre les tests : chaque test utilise une référence unique.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(AuthentificationDeTest.class)
class RechercheParReferenceTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper json;

    private static String referenceUnique() {
        return "CMD-" + UUID.randomUUID();
    }

    private String creer(String cleApi, String reference) throws Exception {
        String reponse = mvc.perform(post("/api/v1/payments")
                        .header("Authorization", MarchandsDeTest.bearer(cleApi))
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\": 5000, \"provider\": \"TMONEY\", \"payerPhone\": \"+22890123456\", "
                                + "\"merchantReference\": " + json.writeValueAsString(reference) + "}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return json.readTree(reponse).get("id").asText();
    }

    private JsonNode rechercher(String cleApi, String reference) throws Exception {
        String reponse = mvc.perform(get("/api/v1/payments")
                        .header("Authorization", MarchandsDeTest.bearer(cleApi))
                        .param("merchantReference", reference))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", MediaType.APPLICATION_JSON_VALUE))
                .andReturn().getResponse().getContentAsString();
        return json.readTree(reponse);
    }

    private static List<String> ids(JsonNode resultats) {
        List<String> ids = new ArrayList<>();
        resultats.forEach(p -> ids.add(p.get("id").asText()));
        return ids;
    }

    @Test
    void retrouveTousLesPaiementsDuMarchandPortantLaReferenceDuPlusRecentAuPlusAncien() throws Exception {
        String reference = referenceUnique();
        String premier = creer(MarchandsDeTest.CLE_A, reference);
        String second = creer(MarchandsDeTest.CLE_A, reference);   // nouvelle tentative, autre clé d'idempotence
        creer(MarchandsDeTest.CLE_A, referenceUnique());           // autre commande : absente des résultats

        JsonNode resultats = rechercher(MarchandsDeTest.CLE_A, reference);

        assertThat(ids(resultats)).containsExactlyInAnyOrder(premier, second);
        Instant plusRecent = Instant.parse(resultats.get(0).get("createdAt").asText());
        Instant plusAncien = Instant.parse(resultats.get(1).get("createdAt").asText());
        assertThat(plusRecent).isAfterOrEqualTo(plusAncien);
        assertThat(resultats.get(0).get("merchantReference").asText()).isEqualTo(reference);
        assertThat(resultats.get(0).has("expiredAt")).as("même format que GET /payments/{id}").isTrue();
    }

    /** Même référence chez deux marchands : chacun ne voit que les siens, sans indice sur l'existence des autres. */
    @Test
    void neRenvoieJamaisLesPaiementsDUnAutreMarchand() throws Exception {
        String reference = referenceUnique();
        String deA = creer(MarchandsDeTest.CLE_A, reference);
        String deB = creer(MarchandsDeTest.CLE_B, reference);

        assertThat(ids(rechercher(MarchandsDeTest.CLE_A, reference))).containsExactly(deA);
        assertThat(ids(rechercher(MarchandsDeTest.CLE_B, reference))).containsExactly(deB);
    }

    @Test
    void referenceInconnueRenvoieUneListeVide() throws Exception {
        assertThat(rechercher(MarchandsDeTest.CLE_A, referenceUnique())).isEmpty();
    }

    @Test
    void referenceAvecCaracteresSpeciauxEstRetrouvee() throws Exception {
        String reference = "Commande n°42/é & co " + UUID.randomUUID().toString().substring(0, 8);
        String id = creer(MarchandsDeTest.CLE_A, reference);

        assertThat(ids(rechercher(MarchandsDeTest.CLE_A, reference))).containsExactly(id);
    }

    @Test
    void referenceAbsenteEstRefusee() throws Exception {
        mvc.perform(get("/api/v1/payments"))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Content-Type", MediaType.APPLICATION_PROBLEM_JSON_VALUE))
                .andExpect(jsonPath("$.code").value("MISSING_PARAMETER"))
                .andExpect(jsonPath("$.detail").value("Paramètre obligatoire manquant : merchantReference"));
    }

    @Test
    void referenceVideOuTropLongueEstRefusee() throws Exception {
        mvc.perform(get("/api/v1/payments").param("merchantReference", " "))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.detail").value("merchantReference ne doit pas être vide"));

        mvc.perform(get("/api/v1/payments").param("merchantReference", "x".repeat(65)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.detail").value("merchantReference ne doit pas dépasser 64 caractères"));
    }

    @Test
    void sansCleLaRechercheEstRefusee() throws Exception {
        mvc.perform(get("/api/v1/payments").param("merchantReference", "CMD-1").header("Authorization", ""))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void laRechercheRenvoieAuPlusCentPaiementsLesPlusRecents() throws Exception {
        String reference = referenceUnique();
        String plusAncien = creer(MarchandsDeTest.CLE_A, reference);
        for (int i = 0; i < PaymentService.RECHERCHE_MAX; i++) {
            creer(MarchandsDeTest.CLE_A, reference);
        }

        List<String> resultats = ids(rechercher(MarchandsDeTest.CLE_A, reference));

        assertThat(resultats).hasSize(100).doesNotContain(plusAncien);
    }
}
