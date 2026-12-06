package tg.nexuspay.notification;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Arriéré des notifications aux marchands. Mêmes règles que {@code OutboxMetrics}. */
@Component
public class NotificationMetrics implements MeterBinder {

    private static final Logger log = LoggerFactory.getLogger(NotificationMetrics.class);

    private final MerchantNotificationRepository notifications;
    private final Clock clock;

    public NotificationMetrics(MerchantNotificationRepository notifications, Clock clock) {
        this.notifications = notifications;
        this.clock = clock;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        Gauge.builder("nexuspay.notifications.backlog", this, NotificationMetrics::arriere)
                .description("Notifications aux marchands pas encore délivrées")
                .register(registry);
        Gauge.builder("nexuspay.notifications.oldest.age", this, NotificationMetrics::agePlusAncienne)
                .description("Âge de la plus ancienne notification pas encore délivrée")
                .baseUnit("seconds")
                .register(registry);
    }

    double arriere() {
        try {
            return notifications.countBacklog();
        } catch (RuntimeException e) {
            log.warn("Jauge nexuspay.notifications.backlog indisponible : {}", e.toString());
            return Double.NaN;
        }
    }

    double agePlusAncienne() {
        try {
            Instant t = notifications.oldestBacklogCreatedAt();
            return t == null ? 0 : Math.max(0, Duration.between(t, clock.instant()).toMillis() / 1000.0);
        } catch (RuntimeException e) {
            log.warn("Jauge nexuspay.notifications.oldest.age indisponible : {}", e.toString());
            return Double.NaN;
        }
    }
}
