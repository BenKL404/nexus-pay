package tg.nexuspay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tg.nexuspay.common.Hashing;
import tg.nexuspay.merchant.MerchantService;

/**
 * Authentification des marchands par clé d'API, et cloisonnement entre marchands.
 * <p>
 * Cette classe n'importe <b>pas</b> {@link AuthentificationDeTest} : aucune clé n'est ajoutée d'office,
 * chaque requête porte (ou non) la sienne explicitement. C'est ce qui permet de tester les refus.
 * <p>
 * Rejoué sur PostgreSQL par {@code AuthentificationPostgresTest}.
 */
@SpringBootTest
@AutoConfigureMockMvc
public class AuthentificationTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    ObjectMapper json;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MerchantService merchantService;

    private static String corps(String reference) {
        return """
                {"amount": 5000, "provider": "TMONEY", "payerPhone": "+22890123456", "merchantReference": "%s"}
                """.formatted(reference);
    }

    private ResultActions creer(String autorisation, String cle, String reference) throws Exception {
        var requete = post("/api/v1/payments")
                .header("Idempotency-Key", cle)
                .contentType(MediaType.APPLICATION_JSON)
                .content(corps(reference));
        if (autorisation != null) {
            requete.header("Authorization", autorisation);
        }
        return mvc.perform(requete);
    }

    private String idCree(String cleApi, String cleIdempotence) throws Exception {
        String r = creer(MarchandsDeTest.bearer(cleApi), cleIdempotence, "AUTH-1")
                .andReturn().getResponse().getContentAsString();
        return json.readTree(r).get("id").asText();
    }

    private static void refuse401(ResultActions r) throws Exception {
        r.andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "Bearer"))
                .andExpect(header().string("Content-Type", MediaType.APPLICATION_PROBLEM_JSON_VALUE))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.status").value(401));
    }

    // --- Refus --------------------------------------------------------------------------------------

    @Test
    void sansCleLaCreationEtLaLectureSontRefusees() throws Exception {
        long avant = jdbc.queryForObject("SELECT COUNT(*) FROM payments", Long.class);

        refuse401(creer(null, UUID.randomUUID().toString(), "SANS-CLE"));
        refuse401(mvc.perform(get("/api/v1/payments/" + UUID.randomUUID())));

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payments", Long.class))
                .as("aucun paiement créé sans clé").isEqualTo(avant);
    }

    @Test
    void uneCleInconnueOuMalPresenteeEstRefusee() throws Exception {
        refuse401(creer(MarchandsDeTest.bearer("np_cle_qui_n_existe_pas"), UUID.randomUUID().toString(), "X"));
        refuse401(creer(MarchandsDeTest.CLE_A, UUID.randomUUID().toString(), "X"));           // sans « Bearer »
        refuse401(creer("Basic " + MarchandsDeTest.CLE_A, UUID.randomUUID().toString(), "X")); // mauvais schéma
        refuse401(creer("Bearer ", UUID.randomUUID().toString(), "X"));
    }

    @Test
    void laCleDUnMarchandDesactiveEstRefusee() throws Exception {
        refuse401(creer(MarchandsDeTest.bearer(MarchandsDeTest.CLE_C_DESACTIVE), UUID.randomUUID().toString(), "X"));
    }

    // --- Accès autorisé et cloisonnement ---------------------------------------------------------------

    @Test
    void uneCleValideCreeUnPaiementRattacheAuMarchand() throws Exception {
        String id = idCree(MarchandsDeTest.CLE_A, UUID.randomUUID().toString());

        assertThat(jdbc.queryForObject("SELECT merchant_id FROM payments WHERE id = ?", UUID.class, UUID.fromString(id)))
                .isEqualTo(MarchandsDeTest.A);
    }

    /**
     * Le paiement d'un autre marchand répond <em>exactement</em> comme un paiement inexistant : même statut,
     * même message. Un 403 révélerait qu'il existe.
     */
    @Test
    void unMarchandNeVoitPasLesPaiementsDUnAutre() throws Exception {
        String idDeA = idCree(MarchandsDeTest.CLE_A, UUID.randomUUID().toString());
        String parB = MarchandsDeTest.bearer(MarchandsDeTest.CLE_B);

        mvc.perform(get("/api/v1/payments/" + idDeA).header("Authorization", parB))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"))
                .andExpect(jsonPath("$.detail").value("Paiement introuvable : " + idDeA));
        mvc.perform(get("/api/v1/payments/" + idDeA + "/audit").header("Authorization", parB))
                .andExpect(status().isNotFound());

        mvc.perform(get("/api/v1/payments/" + idDeA).header("Authorization", MarchandsDeTest.bearer(MarchandsDeTest.CLE_A)))
                .andExpect(status().isOk());
    }

    /** Deux marchands peuvent utiliser la même clé d'idempotence sans se renvoyer leurs paiements. */
    @Test
    void laMemeCleDIdempotenceChezDeuxMarchandsDonneDeuxPaiements() throws Exception {
        String cle = "partagee-" + UUID.randomUUID();

        String idDeA = idCree(MarchandsDeTest.CLE_A, cle);
        String idDeB = idCree(MarchandsDeTest.CLE_B, cle);
        assertThat(idDeB).isNotEqualTo(idDeA);

        creer(MarchandsDeTest.bearer(MarchandsDeTest.CLE_A), cle, "AUTH-1")
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(idDeA));
    }

    /** Un paiement créé avant les comptes marchands (sans propriétaire) n'est visible par personne. */
    @Test
    void unPaiementSansMarchandNEstVisibleParPersonne() throws Exception {
        UUID ancien = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO payments (id, amount, currency, provider, payer_phone, merchant_reference, status,
                                      created_at, updated_at, version)
                VALUES (?, 1000, 'XOF', 'TMONEY', '+22890000000', 'ANCIEN', 'PENDING', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0)
                """, ancien);

        mvc.perform(get("/api/v1/payments/" + ancien).header("Authorization", MarchandsDeTest.bearer(MarchandsDeTest.CLE_A)))
                .andExpect(status().isNotFound());
    }

    /** Les opérateurs s'authentifient par la signature du corps, pas par une clé d'API. */
    @Test
    void lesWebhooksDesOperateursNeDemandentPasDeCleDApi() throws Exception {
        String notification = "{\"providerReference\": \"TM-AUTH-" + UUID.randomUUID() + "\", \"status\": \"SUCCESS\"}";
        mvc.perform(post("/api/v1/webhooks/tmoney")
                        .header("X-NexusPay-Signature",
                                Hashing.hmacSha256Hex("test-tmoney-secret", notification.getBytes(StandardCharsets.UTF_8)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(notification))
                .andExpect(status().isAccepted());

        mvc.perform(post("/api/v1/webhooks/tmoney")
                        .header("X-NexusPay-Signature", "falsifiee")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(notification))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_SIGNATURE"));
    }

    // --- Création des marchands -----------------------------------------------------------------------

    @Test
    void laCleDUnNouveauMarchandFonctionneEtNEstStockeeQuEnEmpreinte() throws Exception {
        MerchantService.NouveauMarchand n = merchantService.creer("Boutique de test " + UUID.randomUUID(), null);

        assertThat(n.cleApi()).matches("np_[A-Za-z0-9_-]{43}");
        assertThat(n.secretNotification()).matches("whsec_[A-Za-z0-9_-]{43}");
        creer(MarchandsDeTest.bearer(n.cleApi()), UUID.randomUUID().toString(), "NOUVEAU").andExpect(status().isCreated());

        Map<String, Object> cle = jdbc.queryForMap("SELECT * FROM merchant_api_keys WHERE merchant_id = ?", n.marchand().getId());
        assertThat(cle.get("key_hash")).isEqualTo(Hashing.sha256Hex(n.cleApi()));
        assertThat(cle.get("key_prefix")).isEqualTo(n.cleApi().substring(0, 11));
        assertThat(cle.get("expires_at")).as("valide sans limite").isNull();
        Map<String, Object> marchand = jdbc.queryForMap("SELECT * FROM merchants WHERE id = ?", n.marchand().getId());
        assertThat(java.util.stream.Stream.concat(cle.values().stream(), marchand.values().stream()))
                .as("la clé n'est stockée en clair dans aucune colonne")
                .noneMatch(v -> v != null && v.toString().contains(n.cleApi()));
    }

    @Test
    void deuxMarchandsNOntJamaisLaMemeCle() {
        String a = merchantService.creer("Boutique 1", null).cleApi();
        String b = merchantService.creer("Boutique 2", null).cleApi();
        assertThat(a).isNotEqualTo(b);
    }

    @Test
    void laCommandeDAdministrationAfficheUneCleQuiFonctionne() throws Exception {
        ByteArrayOutputStream capture = new ByteArrayOutputStream();
        new MerchantAdminCommand(merchantService, new PrintStream(capture, true, StandardCharsets.UTF_8))
                .run(new DefaultApplicationArguments("--creer-marchand=Boutique Kofi", "--url-notification=https://kofi.example/notifications"));
        String affiche = capture.toString(StandardCharsets.UTF_8);

        assertThat(affiche).contains("Marchand créé : Boutique Kofi", "https://kofi.example/notifications", "whsec_",
                "Ils ne seront plus jamais affichés");
        Matcher m = Pattern.compile("clé d'API\\s+: (np_\\S+)").matcher(affiche);
        assertThat(m.find()).as("clé affichée").isTrue();
        creer(MarchandsDeTest.bearer(m.group(1)), UUID.randomUUID().toString(), "KOFI").andExpect(status().isCreated());
    }

    @Test
    void sansOptionLaCommandeNeFaitRien() throws Exception {
        ByteArrayOutputStream capture = new ByteArrayOutputStream();
        new MerchantAdminCommand(merchantService, new PrintStream(capture)).run(new DefaultApplicationArguments());
        assertThat(capture.size()).isZero();
    }

    @Test
    void laCommandeChangeLUrlDeNotificationEtLAudite() {
        UUID id = merchantService.creer("Boutique Ama", "https://ama.example/notifications").marchand().getId();
        ByteArrayOutputStream capture = new ByteArrayOutputStream();

        new MerchantAdminCommand(merchantService, new PrintStream(capture, true, StandardCharsets.UTF_8))
                .run(new DefaultApplicationArguments("--changer-url-notification=" + id,
                        "--url-notification=https://nouveau.ama.example/hooks?jeton=secret123"));

        assertThat(capture.toString(StandardCharsets.UTF_8)).contains("URL de notification modifiée pour Boutique Ama",
                "https://nouveau.ama.example/hooks?jeton=secret123");
        assertThat(jdbc.queryForObject("select notification_url from merchants where id = ?", String.class, id))
                .isEqualTo("https://nouveau.ama.example/hooks?jeton=secret123");
        List<String> audit = jdbc.queryForList(
                "select details from audit_events where action = 'MERCHANT_NOTIFICATION_URL_CHANGED' and details like ?",
                String.class, "merchant=" + id + "%");
        assertThat(audit).singleElement().asString()
                .contains("ama.example -> nouveau.ama.example")
                .as("pas de chemin ni de jeton dans l'audit").doesNotContain("secret123", "/hooks");
    }

    @Test
    void unChangementDUrlInvalideEstRefuseSansRienModifier() {
        UUID id = merchantService.creer("Boutique Yao", "https://yao.example/notifications").marchand().getId();

        for (String url : List.of("ftp://yao.example", "pas une url", " ", "https://" + "a".repeat(500) + ".example")) {
            assertThatThrownBy(() -> merchantService.changerUrlNotification(id, url))
                    .as(url).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> merchantService.changerUrlNotification(UUID.randomUUID(), "https://ailleurs.example"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Aucun marchand");
        for (String[] args : List.of(
                new String[] {"--changer-url-notification=" + id},
                new String[] {"--changer-url-notification=pas-un-uuid", "--url-notification=https://yao.example"})) {
            assertThatThrownBy(() -> new MerchantAdminCommand(merchantService).run(new DefaultApplicationArguments(args)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(jdbc.queryForObject("select notification_url from merchants where id = ?", String.class, id))
                .isEqualTo("https://yao.example/notifications");
    }

    private String commande(String... args) {
        ByteArrayOutputStream capture = new ByteArrayOutputStream();
        new MerchantAdminCommand(merchantService, new PrintStream(capture, true, StandardCharsets.UTF_8))
                .run(new DefaultApplicationArguments(args));
        return capture.toString(StandardCharsets.UTF_8);
    }

    private List<String> auditMarchand(UUID id) {
        return jdbc.queryForList("select action || ' ' || details from audit_events where action like 'MERCHANT%' and details like ? order by id",
                String.class, "merchant=" + id + "%");
    }

    @Test
    void renouvelerLaCleRefuseLAncienneImmediatementEtAccepteLaNouvelle() throws Exception {
        MerchantService.NouveauMarchand n = merchantService.creer("Boutique Kossi", null);
        String ancienne = n.cleApi();
        creer(MarchandsDeTest.bearer(ancienne), UUID.randomUUID().toString(), "K-1").andExpect(status().isCreated());

        String affiche = commande("--renouveler-cle=" + n.marchand().getId());

        Matcher m = Pattern.compile("nouvelle clé d'API\\s+: (np_\\S+)").matcher(affiche);
        assertThat(m.find()).as("nouvelle clé affichée").isTrue();
        String nouvelle = m.group(1);
        assertThat(nouvelle).isNotEqualTo(ancienne);
        assertThat(affiche).contains(ancienne.substring(0, 11) + "… refusée dès maintenant").doesNotContain(ancienne);
        refuse401(creer(MarchandsDeTest.bearer(ancienne), UUID.randomUUID().toString(), "K-2"));
        creer(MarchandsDeTest.bearer(nouvelle), UUID.randomUUID().toString(), "K-3").andExpect(status().isCreated());

        assertThat(auditMarchand(n.marchand().getId())).singleElement().asString()
                .startsWith("MERCHANT_API_KEY_RENEWED")
                .contains(ancienne.substring(0, 11), nouvelle.substring(0, 11))
                .as("jamais une clé complète dans l'audit").doesNotContain(ancienne, nouvelle);
        assertThat(jdbc.queryForObject("select count(*) from merchant_api_keys where key_hash = ?", Long.class,
                Hashing.sha256Hex(nouvelle))).as("seule l'empreinte est en base").isEqualTo(1);
    }

    @Test
    void laCommandeRenouvelleLeSecretEtLAfficheUneSeuleFois() {
        MerchantService.NouveauMarchand n = merchantService.creer("Boutique Sena", "https://sena.example/n");

        String affiche = commande("--renouveler-secret=" + n.marchand().getId(), "--recouvrement=P3D");

        Matcher m = Pattern.compile("nouveau secret\\s+: (whsec_\\S+)").matcher(affiche);
        assertThat(m.find()).as("nouveau secret affiché").isTrue();
        assertThat(m.group(1)).isNotEqualTo(n.secretNotification());
        assertThat(affiche).contains("signe aussi chaque notification jusqu'au").doesNotContain(n.secretNotification());
        assertThat(jdbc.queryForObject("select notification_secret from merchants where id = ?", String.class,
                n.marchand().getId())).isEqualTo(m.group(1));
        assertThatThrownBy(() -> commande("--renouveler-secret=" + n.marchand().getId(), "--recouvrement=3j"))
                .hasMessageContaining("ISO 8601");
    }

    @Test
    void desactiverPuisReactiverUnCompte() throws Exception {
        MerchantService.NouveauMarchand n = merchantService.creer("Boutique Abla", null);
        UUID id = n.marchand().getId();
        String parN = MarchandsDeTest.bearer(n.cleApi());

        assertThat(commande("--desactiver-marchand=" + id)).contains("désactivé : sa clé d'API est refusée (401)");
        refuse401(creer(parN, UUID.randomUUID().toString(), "A-1"));
        assertThat(commande("--desactiver-marchand=" + id)).contains("était déjà désactivé : rien n'a changé");

        assertThat(commande("--reactiver-marchand=" + id)).contains("réactivé");
        creer(parN, UUID.randomUUID().toString(), "A-2").andExpect(status().isCreated());

        assertThat(auditMarchand(id)).as("la commande sans effet n'est pas auditée")
                .containsExactly("MERCHANT_DEACTIVATED merchant=" + id, "MERCHANT_REACTIVATED merchant=" + id);
    }

    @Test
    void lesCommandesDeCompteRefusentUnIdentifiantInvalideOuDeuxCommandesALaFois() {
        UUID id = merchantService.creer("Boutique Edem", null).marchand().getId();
        assertThatThrownBy(() -> commande("--renouveler-cle=pas-un-uuid")).hasMessageContaining("UUID");
        assertThatThrownBy(() -> commande("--desactiver-marchand=" + UUID.randomUUID())).hasMessageContaining("Aucun marchand");
        assertThatThrownBy(() -> commande("--desactiver-marchand=" + id, "--renouveler-cle=" + id))
                .hasMessageContaining("Une seule commande à la fois");
        assertThat(auditMarchand(id)).isEmpty();
    }

    @Test
    void desParametresInvalidesSontRefuses() {
        assertThatThrownBy(() -> merchantService.creer(" ", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> merchantService.creer("Boutique", "ftp://exemple.tg"))
                .isInstanceOf(IllegalArgumentException.class);
        for (String args : List.of("--creer-marchand=", "--creer-marchand")) {
            assertThatThrownBy(() -> new MerchantAdminCommand(merchantService).run(new DefaultApplicationArguments(args)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
