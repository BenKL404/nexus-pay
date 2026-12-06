package tg.nexuspay.notification;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Réglages des notifications aux marchands ({@code nexuspay.notifications.*}).
 * <p>
 * Plus de tentatives, plus espacées, que pour les opérateurs : un marchand peut être indisponible quelques
 * minutes (déploiement, maintenance). Avec les valeurs par défaut : 8 tentatives sur environ 21 minutes
 * (10 s, 20 s, 40 s… 640 s entre elles).
 *
 * @param deadline délai maximal d'un envoi, de la connexion à la réponse
 * @param lease    réservation d'une notification par un worker ; doit dépasser {@code deadline}
 */
@ConfigurationProperties(prefix = "nexuspay.notifications")
public record NotificationProperties(
        @DefaultValue("20") int batchSize,
        @DefaultValue("8") int maxAttempts,
        @DefaultValue("PT10S") Duration baseDelay,
        @DefaultValue("PT1H") Duration maxDelay,
        @DefaultValue("PT2S") Duration connectTimeout,
        @DefaultValue("PT10S") Duration deadline,
        @DefaultValue("PT30S") Duration lease) {

    /**
     * Vérification au démarrage, dans le constructeur du record : une configuration incohérente empêche
     * l'application de démarrer, plutôt que de provoquer des doubles envois en production.
     */
    public NotificationProperties {
        if (deadline.compareTo(lease) >= 0) {
            throw new IllegalArgumentException("nexuspay.notifications.deadline (" + deadline
                    + ") doit être inférieur à nexuspay.notifications.lease (" + lease + ") : sinon une seconde "
                    + "instance reprend une notification dont l'envoi est encore en cours");
        }
    }

    /** Même calcul que {@code OutboxProperties.backoff} : doublement plafonné, sans dépassement. */
    public Duration backoff(int attempt) {
        if (attempt < 1) {
            throw new IllegalArgumentException("attempt doit être >= 1 : " + attempt);
        }
        int exposant = attempt - 1;
        if (exposant >= 30) {
            return maxDelay;
        }
        Duration delai = baseDelay.multipliedBy(1L << exposant);
        return delai.compareTo(maxDelay) > 0 ? maxDelay : delai;
    }
}
