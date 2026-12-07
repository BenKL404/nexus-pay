package tg.nexuspay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;
import tg.nexuspay.exercices.TestClock;
import tg.nexuspay.merchant.MerchantService;

/**
 * Rotation des clés d'API (issue #9) : période pendant laquelle l'ancienne et la nouvelle clé fonctionnent,
 * puis refus de l'ancienne. Horloge de test pour franchir la fin de la période sans attendre.
 * <p>
 * Rejoué sur PostgreSQL par {@code RotationClesPostgresTest}, qui vérifie aussi la migration {@code V10} (reprise des
 * clés existantes, suppression des colonnes) sur la vraie base.
 */
@SpringBootTest
@AutoConfigureMockMvc
public class RotationClesTest {

    private static final TestClock HORLOGE = TestClock.at(Instant.parse("2027-02-01T08:00:00Z"));

    @TestBean
    Clock clock;

    static Clock clock() {
        return HORLOGE;
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    MerchantService merchantService;

    /** Statut HTTP d'une requête authentifiée par {@code cle} (recherche : n'écrit rien). */
    private int statut(String cle) throws Exception {
        return mvc.perform(get("/api/v1/payments").param("merchantReference", "ROT")
                        .header("Authorization", MarchandsDeTest.bearer(cle)))
                .andReturn().getResponse().getStatus();
    }

    private String commande(String... args) {
        ByteArrayOutputStream capture = new ByteArrayOutputStream();
        new MerchantAdminCommand(merchantService, new PrintStream(capture, true, StandardCharsets.UTF_8))
                .run(new DefaultApplicationArguments(args));
        return capture.toString(StandardCharsets.UTF_8);
    }

    private static String nouvelleCle(String affiche) {
        Matcher m = Pattern.compile("nouvelle clé d'API\\s+: (np_\\S+)").matcher(affiche);
        assertThat(m.find()).as("nouvelle clé affichée").isTrue();
        return m.group(1);
    }

    @Test
    void pendantLeRecouvrementLesDeuxClesFonctionnentPuisSeuleLaNouvelle() throws Exception {
        MerchantService.NouveauMarchand n = merchantService.creer("Rotation " + UUID.randomUUID(), null);
        String ancienne = n.cleApi();

        String affiche = commande("--renouveler-cle=" + n.marchand().getId(), "--recouvrement=PT24H");
        String nouvelle = nouvelleCle(affiche);
        assertThat(affiche).contains(ancienne.substring(0, 11) + "… acceptée jusqu'au "
                + HORLOGE.instant().plus(Duration.ofHours(24)));

        assertThat(statut(ancienne)).as("ancienne, pendant le recouvrement").isEqualTo(200);
        assertThat(statut(nouvelle)).isEqualTo(200);

        HORLOGE.avance(Duration.ofHours(24).minusSeconds(1));
        assertThat(statut(ancienne)).as("une seconde avant la fin").isEqualTo(200);

        HORLOGE.avance(Duration.ofSeconds(1));
        assertThat(statut(ancienne)).as("à la fin du recouvrement").isEqualTo(401);
        assertThat(statut(nouvelle)).isEqualTo(200);
    }

    @Test
    void sansRecouvrementLAncienneCleEstRefuseeAussitot() throws Exception {
        MerchantService.NouveauMarchand n = merchantService.creer("Rotation " + UUID.randomUUID(), null);

        String nouvelle = nouvelleCle(commande("--renouveler-cle=" + n.marchand().getId()));

        assertThat(statut(n.cleApi())).isEqualTo(401);
        assertThat(statut(nouvelle)).isEqualTo(200);
    }

    /**
     * Fuite pendant une rotation : un renouvellement immédiat doit couper aussi la clé encore en recouvrement. Et
     * une nouvelle rotation planifiée ne doit jamais prolonger une clé qui expirait plus tôt.
     */
    @Test
    void unRenouvellementNeProlongeJamaisUneAncienneCle() throws Exception {
        MerchantService.NouveauMarchand n = merchantService.creer("Rotation " + UUID.randomUUID(), null);
        UUID id = n.marchand().getId();
        String premiere = n.cleApi();

        String deuxieme = merchantService.renouvelerCle(id, Duration.ofHours(1)).cleApi();
        String troisieme = merchantService.renouvelerCle(id, Duration.ofDays(7)).cleApi();

        HORLOGE.avance(Duration.ofHours(1));
        assertThat(statut(premiere)).as("expirait au bout d'1 h, pas prolongée à 7 jours").isEqualTo(401);
        assertThat(statut(deuxieme)).as("en recouvrement pour 7 jours").isEqualTo(200);

        merchantService.renouvelerCle(id, Duration.ZERO);
        assertThat(statut(deuxieme)).as("coupée par le renouvellement immédiat").isEqualTo(401);
        assertThat(statut(troisieme)).isEqualTo(401);
    }

    @Test
    void uneDureeDeRecouvrementInvalideEstRefuseeSansRienModifier() throws Exception {
        MerchantService.NouveauMarchand n = merchantService.creer("Rotation " + UUID.randomUUID(), null);
        UUID id = n.marchand().getId();

        assertThatThrownBy(() -> merchantService.renouvelerCle(id, Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> merchantService.renouvelerCle(id, Duration.ofDays(31)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("30 jours");
        assertThatThrownBy(() -> commande("--renouveler-cle=" + id, "--recouvrement=24h"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ISO 8601");

        assertThat(statut(n.cleApi())).as("clé intacte").isEqualTo(200);
    }

    /** Les clés existantes avant la migration V10 (marchands de test, créés en V5_1) fonctionnent toujours. */
    @Test
    void lesClesAnterieuresALaMigrationFonctionnentToujours() throws Exception {
        assertThat(statut(MarchandsDeTest.CLE_A)).isEqualTo(200);
        assertThat(statut(MarchandsDeTest.CLE_B)).isEqualTo(200);
        assertThat(statut(MarchandsDeTest.CLE_C_DESACTIVE)).as("compte désactivé").isEqualTo(401);
    }
}
