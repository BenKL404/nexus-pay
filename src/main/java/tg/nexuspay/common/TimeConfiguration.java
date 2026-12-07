package tg.nexuspay.common;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Le temps, vu comme une dépendance injectable.
 * <p>
 * {@link Clock#systemUTC()} et non {@code systemDefaultZone()} : les horodatages d'un système de
 * paiement sont stockés en UTC (voir {@code TIMESTAMP WITH TIME ZONE} dans la migration) et ne
 * doivent pas dépendre du fuseau configuré sur la machine qui exécute l'application. Un serveur
 * déplacé d'un continent à l'autre ne doit pas changer la signification des données.
 * <p>
 * Aucun code métier n'appelle {@code Instant.now()} : chacun reçoit cette horloge, ce qui permet
 * aux tests d'en substituer une qu'ils contrôlent.
 * <p>
 * <b>Tronquée à la microseconde</b> ({@link Clock#tick}) : c'est la précision de {@code TIMESTAMP} en base
 * (PostgreSQL comme H2). Avec la nanoseconde, la réponse à une écriture (objet encore en mémoire) et une relecture
 * (valeur venue de la base) donnaient deux textes différents pour la même date (vérifié par {@code PrecisionDatesTest}).
 */
@Configuration
public class TimeConfiguration {

    @Bean
    public Clock clock() {
        return Clock.tick(Clock.systemUTC(), java.time.Duration.ofNanos(1_000));
    }
}
