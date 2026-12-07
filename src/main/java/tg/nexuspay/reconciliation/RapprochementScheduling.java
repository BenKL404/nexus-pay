package tg.nexuspay.reconciliation;

import java.time.Clock;
import java.time.LocalDate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import tg.nexuspay.provider.ProviderCode;

/**
 * Rapprochement quotidien, pour chaque opérateur, du jour J-2 : le relevé de J+1 (passage de minuit) doit être
 * publié. <b>Désactivé par défaut</b> ({@code nexuspay.reconciliation.scheduling-enabled}) tant qu'aucune source de
 * relevés n'existe : chaque passage ne produirait qu'un statut {@code RELEVE_INDISPONIBLE}.
 * <p>
 * Plusieurs instances peuvent passer ensemble : le verrou sur la ligne d'exécution les sérialise, la seconde
 * remplace les écarts de la première par les mêmes. Un jour manqué (panne, relevé publié en retard) se rejoue avec
 * {@code --rapprocher=AAAA-MM-JJ}.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(prefix = "nexuspay.reconciliation", name = "scheduling-enabled", havingValue = "true")
public class RapprochementScheduling {

    private static final Logger log = LoggerFactory.getLogger(RapprochementScheduling.class);

    private final RapprochementService service;
    private final Clock clock;

    public RapprochementScheduling(RapprochementService service, Clock clock) {
        this.service = service;
        this.clock = clock;
    }

    @Scheduled(cron = "${nexuspay.reconciliation.cron:0 30 4 * * *}", zone = "Africa/Lome")
    public void run() {
        LocalDate jour = LocalDate.now(clock.withZone(RapprochementService.LOME)).minusDays(2);
        for (ProviderCode operateur : ProviderCode.values()) {
            try {
                service.rapprocher(operateur, jour);
            } catch (RuntimeException e) {
                log.error("Rapprochement {} du {} en échec", operateur, jour, e);
            }
        }
    }
}
