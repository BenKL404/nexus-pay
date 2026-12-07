package tg.nexuspay.notification;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tg.nexuspay.audit.AuditService;
import tg.nexuspay.merchant.Merchant;
import tg.nexuspay.merchant.MerchantRepository;

/**
 * Envoie les notifications en attente aux marchands.
 * <p>
 * Même structure que {@code OutboxDispatcher}, volontairement : réclamer (transaction courte), envoyer
 * <b>hors transaction</b>, conclure (transaction courte) ; parallélisme sur threads virtuels ; transitions
 * par {@code UPDATE} conditionnels ; bail et jeton de clôture. Garantie « au moins une fois » : le marchand
 * peut recevoir deux fois la même notification, avec le même identifiant d'événement, et doit ignorer le
 * doublon.
 * <p>
 * L'URL et le secret sont lus <em>au moment de l'envoi</em> : si le marchand change d'URL, les
 * nouvelles tentatives partent vers la nouvelle.
 * <p>
 * Un échec de notification ne change jamais le statut du paiement : le marchand peut toujours interroger
 * l'API.
 */
@Component
public class NotificationDispatcher {

    private static final Logger log = LoggerFactory.getLogger(NotificationDispatcher.class);
    private static final int MAX_ERROR_LENGTH = 500;

    /** Ce qu'il est advenu d'une notification lors d'un passage. */
    public sealed interface Outcome {
        UUID notificationId();

        record Delivered(UUID notificationId, int attempt) implements Outcome {
        }

        record RetryScheduled(UUID notificationId, int attempt, Instant nextAttemptAt, String error) implements Outcome {
        }

        record Abandoned(UUID notificationId, int attempt, String error) implements Outcome {
        }

        record NotClaimed(UUID notificationId) implements Outcome {
        }

        record Superseded(UUID notificationId, int attempt) implements Outcome {
        }

        record Crashed(UUID notificationId, String error) implements Outcome {
        }
    }

    private record Claim(int attempt, MerchantNotification notification, String url, List<String> secrets) {
    }

    private final MerchantNotificationRepository notifications;
    private final MerchantRepository merchants;
    private final NotificationSender sender;
    private final AuditService audit;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final NotificationProperties properties;
    private final MeterRegistry metrics;

    public NotificationDispatcher(MerchantNotificationRepository notifications, MerchantRepository merchants,
                                  NotificationSender sender, AuditService audit, TransactionTemplate tx, Clock clock,
                                  NotificationProperties properties, MeterRegistry metrics) {
        this.notifications = notifications;
        this.merchants = merchants;
        this.sender = sender;
        this.audit = audit;
        this.tx = tx;
        this.clock = clock;
        this.properties = properties;
        this.metrics = metrics;
    }

    public List<Outcome> dispatchDue() {
        List<UUID> dues = tx.execute(s -> notifications.findDue(clock.instant(), Limit.of(properties.batchSize())));
        if (dues == null || dues.isEmpty()) {
            return List.of();
        }
        List<Callable<Outcome>> travaux = dues.stream().map(id -> (Callable<Outcome>) () -> process(id)).toList();
        List<Future<Outcome>> futurs;
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            futurs = executor.invokeAll(travaux);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        }
        List<Outcome> resultats = new ArrayList<>(futurs.size());
        for (int i = 0; i < futurs.size(); i++) {
            Outcome o = resultat(dues.get(i), futurs.get(i));
            resultats.add(o);
            Counter.builder("nexuspay.notifications.outcomes")
                    .description("Résultats des tentatives de notification aux marchands")
                    .tag("outcome", etiquette(o))
                    .register(metrics)
                    .increment();
        }
        return resultats;
    }

    static String etiquette(Outcome o) {
        return switch (o) {
            case Outcome.Delivered d -> "delivered";
            case Outcome.RetryScheduled r -> "retry_scheduled";
            case Outcome.Abandoned a -> "abandoned";
            case Outcome.NotClaimed n -> "not_claimed";
            case Outcome.Superseded s -> "superseded";
            case Outcome.Crashed c -> "crashed";
        };
    }

    private static Outcome resultat(UUID id, Future<Outcome> futur) {
        try {
            return futur.get();
        } catch (ExecutionException e) {
            return new Outcome.Crashed(id, String.valueOf(e.getCause()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Outcome.Crashed(id, "interrompu");
        }
    }

    Outcome process(UUID id) {
        try {
            Instant now = clock.instant();
            Claim claim = tx.execute(s -> {
                if (notifications.claim(id, now, now.plus(properties.lease())) == 0) {
                    return null;
                }
                MerchantNotification n = notifications.findById(id).orElseThrow();
                Merchant m = merchants.findById(n.getMerchantId()).orElseThrow();
                return new Claim(n.getAttempts(), n, m.getNotificationUrl(), m.secretsDeSignature(now));
            });
            if (claim == null) {
                return new Outcome.NotClaimed(id);
            }
            try {
                if (claim.url() == null) {
                    throw new NotificationSender.EchecEnvoi("le marchand n'a plus d'URL de notification", null);
                }
                sender.envoyer(claim.notification(), claim.url(), claim.secrets()); // HORS transaction
            } catch (RuntimeException e) {
                return tx.execute(s -> onFailure(claim, e));
            }
            return tx.execute(s -> onSuccess(claim));
        } catch (RuntimeException e) {
            log.error("Notification {} : erreur inattendue, reprise à l'expiration du bail", id, e);
            return new Outcome.Crashed(id, e.toString());
        }
    }

    private Outcome onSuccess(Claim c) {
        UUID id = c.notification().getId();
        if (notifications.complete(id, c.attempt(), clock.instant()) == 0) {
            return new Outcome.Superseded(id, c.attempt());
        }
        audit.record("MERCHANT_NOTIFIED", c.notification().getPaymentId(),
                c.notification().getEventType() + " evenement=" + id + " tentative=" + c.attempt());
        return new Outcome.Delivered(id, c.attempt());
    }

    private Outcome onFailure(Claim c, RuntimeException cause) {
        UUID id = c.notification().getId();
        String erreur = tronquer(cause.getMessage() == null ? cause.toString() : cause.getMessage());
        Instant now = clock.instant();
        if (c.attempt() >= properties.maxAttempts()) {
            if (notifications.abandon(id, c.attempt(), erreur, now) == 0) {
                return new Outcome.Superseded(id, c.attempt());
            }
            audit.record("MERCHANT_NOTIFICATION_FAILED", c.notification().getPaymentId(),
                    tronquer(c.notification().getEventType() + " evenement=" + id + " abandonnée après "
                            + c.attempt() + " tentatives : " + erreur));
            log.error("Notification {} abandonnée après {} tentatives : {}", id, c.attempt(), erreur);
            return new Outcome.Abandoned(id, c.attempt(), erreur);
        }
        Instant next = now.plus(properties.backoff(c.attempt()));
        if (notifications.scheduleRetry(id, c.attempt(), next, erreur, now) == 0) {
            return new Outcome.Superseded(id, c.attempt());
        }
        log.warn("Notification {} : tentative {} échouée, reprise à {} : {}", id, c.attempt(), next, erreur);
        return new Outcome.RetryScheduled(id, c.attempt(), next, erreur);
    }

    private static String tronquer(String s) {
        return s.length() <= MAX_ERROR_LENGTH ? s : s.substring(0, MAX_ERROR_LENGTH);
    }
}
