package tg.nexuspay.exercices;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tg.nexuspay.api.CreatePaymentRequest;
import tg.nexuspay.provider.ProviderCode;

/**
 * Chantier 7, suite — {@code @PhoneMatchesProvider} : le numéro doit appartenir au réseau de l'opérateur.
 * <p>
 * Les préfixes sont recopiés ici depuis la source (Wikipédia / Agence Ecofin), <em>et non</em> lus dans
 * {@code ProviderCode} : un test qui tirerait ses cas du code qu'il vérifie ne pourrait jamais le
 * prendre en défaut.
 * <p>
 * Validation déclenchée à la main avec un {@link Validator}, sans Spring : quelques millisecondes.
 */
class Exercice7PrefixesTest {

    private static final ValidatorFactory FABRIQUE = Validation.buildDefaultValidatorFactory();
    private static final Validator VALIDATEUR = FABRIQUE.getValidator();

    @AfterAll
    static void fermer() {
        FABRIQUE.close();
    }

    private static Set<ConstraintViolation<CreatePaymentRequest>> valider(ProviderCode op, String telephone) {
        return VALIDATEUR.validate(new CreatePaymentRequest(5000L, op, telephone, "CMD-1"));
    }

    @ParameterizedTest(name = "Yas {0} : accepté pour TMONEY, refusé pour FLOOZ")
    @ValueSource(strings = {"70", "71", "72", "73", "90", "91", "92", "93"})
    void prefixesYas(String prefixe) {
        String numero = "+228" + prefixe + "123456";
        assertThat(valider(ProviderCode.TMONEY, numero)).isEmpty();
        assertThat(valider(ProviderCode.FLOOZ, numero)).hasSize(1);
    }

    @ParameterizedTest(name = "Moov {0} : accepté pour FLOOZ, refusé pour TMONEY")
    @ValueSource(strings = {"78", "79", "96", "97", "98", "99"})
    void prefixesMoov(String prefixe) {
        String numero = "+228" + prefixe + "123456";
        assertThat(valider(ProviderCode.FLOOZ, numero)).isEmpty();
        assertThat(valider(ProviderCode.TMONEY, numero)).hasSize(1);
    }

    @ParameterizedTest(name = "préfixe {0} : refusé pour les deux opérateurs")
    @ValueSource(strings = {"74", "77", "80", "94", "95", "22"})
    void prefixesInconnus(String prefixe) {
        String numero = "+228" + prefixe + "123456";
        assertThat(valider(ProviderCode.TMONEY, numero)).hasSize(1);
        assertThat(valider(ProviderCode.FLOOZ, numero)).hasSize(1);
    }

    /** L'erreur est rattachée à {@code payerPhone}, cite les préfixes admis, et jamais le numéro reçu. */
    @Test
    void leMessageDesigneLeChampSansRecopierLeNumero() {
        ConstraintViolation<CreatePaymentRequest> v =
                valider(ProviderCode.TMONEY, "+22896123456").iterator().next();

        assertThat(v.getPropertyPath()).hasToString("payerPhone");
        assertThat(v.getMessage())
                .isEqualTo("n'appartient pas au réseau TMONEY (préfixes acceptés : 70, 71, 72, 73, 90, 91, 92, 93)")
                .doesNotContain("96123456");
    }

    /** Une seule faute, un seul message : le format est l'affaire de {@code @Pattern}, pas de ce validateur. */
    @Test
    void unNumeroMalFormeNeDonneQuUneErreur() {
        Set<ConstraintViolation<CreatePaymentRequest>> v = valider(ProviderCode.TMONEY, "90123456");

        assertThat(v).singleElement().satisfies(e -> assertThat(e.getMessage()).contains("+228XXXXXXXX"));
    }

    @Test
    void unOperateurAbsentNeDonneQuUneErreur() {
        assertThat(valider(null, "+22890123456")).singleElement()
                .satisfies(e -> assertThat(e.getPropertyPath()).hasToString("provider"));
    }

    /** Par l'API : le marchand reçoit un 400 lisible, au format des autres erreurs de validation. */
    @org.springframework.boot.test.context.SpringBootTest
    @org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
    @org.springframework.context.annotation.Import(tg.nexuspay.AuthentificationDeTest.class)
    @org.junit.jupiter.api.Nested
    class ParLApi {

        @org.springframework.beans.factory.annotation.Autowired
        org.springframework.test.web.servlet.MockMvc mvc;

        @Test
        void unNumeroMoovPourTMoneyEstRefuseEn400() throws Exception {
            mvc.perform(post("/api/v1/payments")
                            .header("Idempotency-Key", UUID.randomUUID().toString())
                            .contentType("application/json")
                            .content("""
                                    {"amount": 5000, "provider": "TMONEY", "payerPhone": "+22896123456", "merchantReference": "CMD-PFX"}
                                    """))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.detail").value(
                            "payerPhone n'appartient pas au réseau TMONEY (préfixes acceptés : 70, 71, 72, 73, 90, 91, 92, 93)"));
        }

        /**
         * Bug antérieur au chantier, trouvé en écrivant le test ci-dessus : toute erreur de validation du
         * corps répondait « Paramètre invalide. », sans nommer le champ.
         */
        @Test
        void uneErreurDeFormatNommeLeChampFautif() throws Exception {
            mvc.perform(post("/api/v1/payments")
                            .header("Idempotency-Key", UUID.randomUUID().toString())
                            .contentType("application/json")
                            .content("""
                                    {"amount": 5000, "provider": "TMONEY", "payerPhone": "90123456", "merchantReference": "CMD-PFX"}
                                    """))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.detail").value("payerPhone doit être au format +228XXXXXXXX"));
        }

        @Test
        void uneCleDIdempotenceTropLongueNommeLEnTete() throws Exception {
            mvc.perform(post("/api/v1/payments")
                            .header("Idempotency-Key", "k".repeat(101))
                            .contentType("application/json")
                            .content("""
                                    {"amount": 5000, "provider": "TMONEY", "payerPhone": "+22890123456", "merchantReference": "CMD-PFX"}
                                    """))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.startsWith("Idempotency-Key ")));
        }
    }
}
