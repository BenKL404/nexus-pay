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
 */
@Configuration
public class TimeConfiguration {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
