package tg.nexuspay.outbox;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Réglages de l'outbox ({@code nexuspay.outbox.*}).
 *
 * @param schedulingEnabled exécution périodique automatique ; désactivée en test, où les tests
 *                          appellent le dispatcher eux-mêmes pour rester déterministes
 * @param pollInterval      délai entre deux passages du dispatcher
 * @param batchSize         tâches traitées par passage, donc appels opérateur simultanés au plus
 * @param maxAttempts       tentatives avant abandon (le paiement passe alors en FAILED)
 * @param baseDelay         délai avant la 2e tentative ; doublé à chaque échec
 * @param maxDelay          plafond du délai entre deux tentatives
 * @param lease             durée pendant laquelle une tâche réclamée est réservée à son worker. Doit
 *                          dépasser le délai maximal d'un appel opérateur, sinon un second worker
 *                          reprend la tâche alors que le premier attend encore la réponse
 */
@ConfigurationProperties(prefix = "nexuspay.outbox")
public record OutboxProperties(
        @DefaultValue("true") boolean schedulingEnabled,
        @DefaultValue("PT1S") Duration pollInterval,
        @DefaultValue("20") int batchSize,
        @DefaultValue("5") int maxAttempts,
        @DefaultValue("PT2S") Duration baseDelay,
        @DefaultValue("PT5M") Duration maxDelay,
        @DefaultValue("PT30S") Duration lease) {

    /**
     * Délai avant la tentative suivant l'échec n° {@code attempt} : backoff exponentiel plafonné.
     * 2 s, 4 s, 8 s, 16 s… jusqu'à {@code maxDelay}.
     * <p>
     * Le test sur l'exposant évite un dépassement : {@code 1L << 63} est négatif, et
     * {@code multipliedBy} lèverait une {@code ArithmeticException} bien avant. Au-delà de 30
     * doublements, le plafond est de toute façon atteint pour tout réglage raisonnable.
     * <p>
     * Pas de gigue aléatoire ici, pour garder des tests déterministes. En production, avec beaucoup de
     * tâches échouant en même temps (opérateur en panne), on ajouterait une part aléatoire au délai
     * pour éviter qu'elles ne réessaient toutes à la même seconde.
     */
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
