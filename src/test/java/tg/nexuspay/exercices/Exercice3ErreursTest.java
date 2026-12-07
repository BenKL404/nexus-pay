package tg.nexuspay.exercices;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.ProblemDetail;
import tg.nexuspay.api.ApiExceptionHandler;
import tg.nexuspay.common.BusinessError;
import tg.nexuspay.common.BusinessError.IdempotencyKeyReused;
import tg.nexuspay.common.BusinessError.InvalidAmount;
import tg.nexuspay.common.BusinessError.InvalidTransition;
import tg.nexuspay.common.BusinessError.InvalidWebhook;
import tg.nexuspay.common.BusinessError.ProviderUnavailable;
import tg.nexuspay.common.BusinessError.WebhookStatusConflict;
import tg.nexuspay.common.BusinessException;
import tg.nexuspay.payment.PaymentStatus;
import tg.nexuspay.provider.ProviderCode;

/**
 * Chantier 3 — erreurs métier typées : {@code sealed interface}, records, {@code switch} à motifs.
 * <p>
 * Ce que ces tests ne peuvent pas vérifier, parce que c'est le compilateur qui s'en charge : qu'un
 * nouveau type d'erreur soit forcément traité. Vérifié à la main en ajoutant un record
 * {@code PaymentExpired} sans le traiter — javac refuse avec
 * « the switch expression does not cover all possible input values », d'abord dans
 * {@code BusinessError.message()}, puis, une fois celui-ci corrigé, dans {@code ApiExceptionHandler}.
 */
class Exercice3ErreursTest {

    private final ApiExceptionHandler handler = new ApiExceptionHandler();

    /**
     * Le contrat de l'API : chaque erreur → un statut HTTP et un code. Ces codes sont ceux d'avant le
     * chantier, à l'identique ; les marchands qui les lisent ne doivent rien voir changer.
     */
    static Stream<Arguments> contratHttp() {
        return Stream.of(
                Arguments.of(new InvalidAmount(0), 422, "INVALID_AMOUNT"),
                Arguments.of(new IdempotencyKeyReused("cle-1"), 422, "IDEMPOTENCY_KEY_REUSED"),
                Arguments.of(new InvalidTransition(PaymentStatus.SUCCESS, PaymentStatus.FAILED), 409, "INVALID_TRANSITION"),
                Arguments.of(new WebhookStatusConflict(PaymentStatus.SUCCESS, PaymentStatus.FAILED), 409, "WEBHOOK_STATUS_CONFLICT"),
                Arguments.of(new InvalidWebhook("illisible"), 400, "INVALID_WEBHOOK"),
                Arguments.of(new ProviderUnavailable(ProviderCode.FLOOZ), 422, "PROVIDER_UNAVAILABLE"),
                Arguments.of(new BusinessError.RefundNotAllowed(PaymentStatus.PENDING), 409, "REFUND_NOT_ALLOWED"),
                Arguments.of(new BusinessError.RefundAmountExceeded(6000, 5000), 422, "REFUND_AMOUNT_EXCEEDED"));
    }

    @ParameterizedTest(name = "{0} -> {1} {2}")
    @MethodSource("contratHttp")
    void chaqueErreurAUnStatutEtUnCodeStables(BusinessError erreur, int statut, String code) {
        ProblemDetail pd = handler.business(new BusinessException(erreur));

        assertThat(pd.getStatus()).isEqualTo(statut);
        assertThat(pd.getProperties()).containsEntry("code", code);
        assertThat(pd.getDetail()).isEqualTo(erreur.message());
    }

    /**
     * Le compilateur garantit que le code de production traite tous les cas — mais pas que la
     * <em>table de test</em> ci-dessus les liste tous. Ce test comble le trou : il lit par réflexion
     * la liste des sous-types autorisés ({@code getPermittedSubclasses}, Java 17) et exige qu'elle
     * corresponde exactement à la table.
     */
    @Test
    void laTableDeTestCouvreTousLesTypesDErreur() {
        Set<Class<?>> testes = contratHttp()
                .map(a -> a.get()[0].getClass())
                .collect(Collectors.toSet());
        Set<Class<?>> autorises = Set.of(BusinessError.class.getPermittedSubclasses());

        assertThat(testes).isEqualTo(autorises);
    }

    @Test
    void laHierarchieEstFermeeEtNeContientQueDesRecords() {
        assertThat(BusinessError.class.isSealed()).isTrue();
        assertThat(Arrays.stream(BusinessError.class.getPermittedSubclasses()))
                .allMatch(Class::isRecord);
    }

    /**
     * Deux {@code case InvalidTransition} dans {@code message()}, départagés par une garde
     * {@code when}. Le même type produit deux messages selon les données qu'il porte.
     */
    @Test
    void laGardeWhenChoisitLeMessageSelonLesDonnees() {
        assertThat(new InvalidTransition(PaymentStatus.PENDING, PaymentStatus.PENDING).message())
                .isEqualTo("Le nouveau statut doit être SUCCESS ou FAILED.");
        assertThat(new InvalidTransition(PaymentStatus.SUCCESS, PaymentStatus.FAILED).message())
                .isEqualTo("Le paiement est déjà SUCCESS et ne peut plus changer.");
    }

    /**
     * L'erreur garde ses données typées : un appelant peut les lire sans analyser un message.
     * Ici, avec un record pattern dans un {@code instanceof}.
     */
    @Test
    void lesDonneesDeLErreurRestentAccessibles() {
        BusinessException e = new BusinessException(
                new WebhookStatusConflict(PaymentStatus.SUCCESS, PaymentStatus.FAILED));

        assertThat(e.getMessage()).isEqualTo("Le paiement est déjà SUCCESS.");
        if (e.error() instanceof WebhookStatusConflict(var actuel, var recu)) {
            assertThat(actuel).isEqualTo(PaymentStatus.SUCCESS);
            assertThat(recu).isEqualTo(PaymentStatus.FAILED);
        } else {
            throw new AssertionError("WebhookStatusConflict attendu, reçu " + e.error());
        }
    }

    /** Les records apportent equals/hashCode par valeur : deux erreurs identiques sont égales. */
    @Test
    void deuxErreursIdentiquesSontEgales() {
        assertThat(new InvalidAmount(-5)).isEqualTo(new InvalidAmount(-5));
        assertThat(new InvalidAmount(-5)).isNotEqualTo(new InvalidAmount(-6));
    }
}
