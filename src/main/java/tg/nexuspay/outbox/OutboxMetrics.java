package tg.nexuspay.outbox;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Jauges de santé de l'outbox, lues par Prometheus à chaque collecte.
 * <p>
 * Les deux chiffres qui disent si l'outbox suit le rythme :
 * <ul>
 *   <li>{@code nexuspay_outbox_backlog} : tâches non terminées ;</li>
 *   <li>{@code nexuspay_outbox_oldest_age_seconds} : âge de la plus ancienne. C'est le meilleur signal
 *       d'alerte : un arriéré de 50 tâches qui ont toutes une seconde est normal, une seule tâche de
 *       dix minutes signifie qu'un paiement attend.</li>
 * </ul>
 * <p>
 * <b>{@link MeterBinder}</b> : Spring Boot enregistre automatiquement tout bean de ce type auprès du
 * registre. <b>Référence faible</b> : {@code Gauge.builder(nom, objet, fonction)} ne garde qu'une
 * référence faible vers {@code objet} ; si plus personne ne le tient, il est ramassé et la jauge renvoie
 * {@code NaN} sans prévenir. Ici l'objet est ce bean lui-même, tenu par le contexte Spring.
 * <p>
 * <b>Une jauge ne lève jamais d'exception</b> : elle est évaluée pendant la collecte. Si la base ne
 * répond pas, on renvoie {@code NaN} (« pas de valeur ») plutôt que de casser toute la collecte.
 */
@Component
public class OutboxMetrics implements MeterBinder {

    private static final Logger log = LoggerFactory.getLogger(OutboxMetrics.class);

    private final OutboxTaskRepository tasks;
    private final Clock clock;

    public OutboxMetrics(OutboxTaskRepository tasks, Clock clock) {
        this.tasks = tasks;
        this.clock = clock;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        Gauge.builder("nexuspay.outbox.backlog", this, OutboxMetrics::arriere)
                .description("Tâches d'outbox non terminées")
                .register(registry);
        Gauge.builder("nexuspay.outbox.oldest.age", this, OutboxMetrics::agePlusAncienne)
                .description("Âge de la plus ancienne tâche d'outbox non terminée")
                .baseUnit("seconds")
                .register(registry);
    }

    double arriere() {
        try {
            return tasks.countBacklog();
        } catch (RuntimeException e) {
            log.warn("Jauge nexuspay.outbox.backlog indisponible : {}", e.toString());
            return Double.NaN;
        }
    }

    double agePlusAncienne() {
        try {
            Instant plusAncienne = tasks.oldestBacklogCreatedAt();
            if (plusAncienne == null) {
                return 0;
            }
            return Math.max(0, Duration.between(plusAncienne, clock.instant()).toMillis() / 1000.0);
        } catch (RuntimeException e) {
            log.warn("Jauge nexuspay.outbox.oldest.age indisponible : {}", e.toString());
            return Double.NaN;
        }
    }
}
