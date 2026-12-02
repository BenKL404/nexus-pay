package tg.nexuspay.provider;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Connexion aux opérateurs ({@code nexuspay.operators.*}).
 * <p>
 * {@code @DefaultValue} sans argument sur un record imbriqué : si la section est absente de la
 * configuration, Spring crée quand même l'objet, avec les valeurs par défaut de ses composantes.
 */
@ConfigurationProperties(prefix = "nexuspay.operators")
public record OperatorProperties(@DefaultValue Endpoint tmoney, @DefaultValue Endpoint flooz) {

    public Endpoint of(ProviderCode code) {
        return switch (code) {
            case TMONEY -> tmoney;
            case FLOOZ -> flooz;
        };
    }

    /**
     * @param mode           {@code mock} (simulateur, par défaut) ou {@code http} (vrai client)
     * @param baseUrl        racine de l'API de l'opérateur ; obligatoire en mode {@code http}
     * @param connectTimeout délai pour établir la connexion TCP/TLS
     * @param deadline       durée maximale d'un appel complet, de l'envoi à la fin du corps de la
     *                       réponse. Doit rester inférieure au bail de l'outbox (vérifié au démarrage)
     */
    public record Endpoint(
            @DefaultValue("mock") Mode mode,
            URI baseUrl,
            @DefaultValue("PT2S") Duration connectTimeout,
            @DefaultValue("PT10S") Duration deadline) {
    }

    public enum Mode {
        MOCK,
        HTTP
    }
}
