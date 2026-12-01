package tg.nexuspay.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tg.nexuspay.outbox.OutboxProperties;

/**
 * Crée le vrai client HTTP d'un opérateur quand {@code nexuspay.operators.<op>.mode=http}.
 * <p>
 * Les simulateurs portent la condition inverse ({@code mode=mock}, valeur par défaut) : pour un
 * opérateur donné, un seul des deux beans existe. {@code ProviderRegistry} refuse de démarrer si deux
 * adaptateurs déclarent le même opérateur.
 */
@Configuration
public class OperatorsConfiguration {

    @Bean
    @ConditionalOnProperty(prefix = "nexuspay.operators.tmoney", name = "mode", havingValue = "http")
    PaymentProvider httpTMoneyProvider(OperatorProperties operators, OutboxProperties outbox, ObjectMapper json) {
        return creer(ProviderCode.TMONEY, operators, outbox, json);
    }

    @Bean
    @ConditionalOnProperty(prefix = "nexuspay.operators.flooz", name = "mode", havingValue = "http")
    PaymentProvider httpFloozProvider(OperatorProperties operators, OutboxProperties outbox, ObjectMapper json) {
        return creer(ProviderCode.FLOOZ, operators, outbox, json);
    }

    private static PaymentProvider creer(ProviderCode code, OperatorProperties operators, OutboxProperties outbox,
                                         ObjectMapper json) {
        OperatorProperties.Endpoint e = operators.of(code);
        // Pas seulement « non null » : dans application.yml, ${TMONEY_BASE_URL:} donne une chaîne vide
        // quand la variable manque, que Spring convertit en URI vide — non nulle, mais inutilisable.
        // Sans ce contrôle, l'erreur n'apparaîtrait qu'au premier paiement, pas au démarrage.
        if (e.baseUrl() == null || e.baseUrl().getHost() == null
                || !("http".equals(e.baseUrl().getScheme()) || "https".equals(e.baseUrl().getScheme()))) {
            throw new IllegalStateException("nexuspay.operators." + code.name().toLowerCase()
                    + ".base-url doit être une URL http(s) complète en mode http, reçu : '" + e.baseUrl() + "'");
        }
        verifierDelais(code, e.deadline(), outbox.lease());
        return new HttpPaymentProvider(code, e.baseUrl(), e.connectTimeout(), e.deadline(), json);
    }

    /**
     * Le bail de l'outbox doit dépasser le délai global d'un appel. Sinon, pendant qu'un worker attend
     * encore la réponse, son bail expire, un autre reprend la tâche, et l'opérateur reçoit deux fois la
     * même demande. Cette règle était documentée au chantier 5 ; elle est désormais vérifiée au
     * démarrage, ce qui vaut mieux qu'une phrase dans un fichier.
     */
    static void verifierDelais(ProviderCode code, Duration deadline, Duration lease) {
        if (deadline.compareTo(lease) >= 0) {
            throw new IllegalStateException("Délai de l'opérateur " + code + " (" + deadline
                    + ") supérieur ou égal au bail de l'outbox (" + lease + ") : une tâche serait reprise "
                    + "pendant que son appel est encore en cours");
        }
    }
}
