package tg.nexuspay.reconciliation;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.sql.Date;
import java.time.Clock;
import java.time.LocalDate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * {@code nexuspay_reconciliation_discrepancies{type}} : écarts constatés sur les {@value #FENETRE_JOURS} derniers
 * jours. Il n'existe pas encore de suivi du traitement d'un écart ; la fenêtre fait sortir de la jauge les écarts
 * anciens, qui restent en base. Une valeur non nulle se regarde dans {@code reconciliation_discrepancies}.
 * <p>
 * Mêmes règles que les autres jauges : {@code NaN} plutôt qu'une exception.
 */
@Component
public class RapprochementMetrics implements MeterBinder {

    static final int FENETRE_JOURS = 7;

    private static final Logger log = LoggerFactory.getLogger(RapprochementMetrics.class);

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public RapprochementMetrics(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        for (Ecart.Type type : Ecart.Type.values()) {
            Gauge.builder("nexuspay.reconciliation.discrepancies", this, m -> m.ecarts(type))
                    .description("Écarts de rapprochement des " + FENETRE_JOURS + " derniers jours, à examiner")
                    .tag("type", type.name())
                    .register(registry);
        }
    }

    double ecarts(Ecart.Type type) {
        try {
            LocalDate depuis = LocalDate.now(clock.withZone(RapprochementService.LOME)).minusDays(FENETRE_JOURS);
            Long n = jdbc.queryForObject("SELECT COUNT(*) FROM reconciliation_discrepancies WHERE type = ? AND run_day >= ?",
                    Long.class, type.name(), Date.valueOf(depuis));
            return n == null ? 0 : n;
        } catch (RuntimeException e) {
            log.warn("Jauge nexuspay.reconciliation.discrepancies indisponible : {}", e.toString());
            return Double.NaN;
        }
    }
}
