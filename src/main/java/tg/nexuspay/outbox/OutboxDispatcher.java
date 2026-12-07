package tg.nexuspay.outbox;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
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
import tg.nexuspay.payment.Payment;
import tg.nexuspay.notification.NotificationService;
import tg.nexuspay.payment.PaymentMetrics;
import tg.nexuspay.payment.PaymentRepository;
import tg.nexuspay.payment.PaymentStatus;
import tg.nexuspay.provider.ProviderException;
import tg.nexuspay.provider.ProviderRegistry;

/**
 * Exécute les tâches d'outbox : appelle l'opérateur pour chaque paiement en attente d'initiation.
 * <p>
 * <b>Pourquoi l'appel opérateur est hors transaction.</b> Une transaction tient une connexion à la base
 * et des verrous. Les garder pendant un appel réseau de plusieurs secondes épuise le pool de
 * connexions dès que l'opérateur ralentit. Ici, chaque étape en base est une transaction courte, et
 * l'appel réseau se fait entre deux, sans rien tenir.
 * <p>
 * <b>Pourquoi {@link TransactionTemplate} et pas {@code @Transactional}.</b> {@code @Transactional}
 * fonctionne par proxy : il ne s'applique que si la méthode est appelée <em>depuis un autre bean</em>.
 * Un appel {@code this.etape()} à l'intérieur de cette classe contournerait le proxy, et l'annotation
 * serait silencieusement ignorée. Le template rend chaque frontière de transaction explicite.
 * <p>
 * <b>Garantie : au moins une fois, pas exactement une fois.</b> Si l'application s'arrête après la
 * réponse de l'opérateur mais avant d'avoir enregistré la référence, la tâche est reprise à l'expiration
 * du bail et l'opérateur est rappelé. Aucune outbox ne peut l'éviter seule. La parade est côté
 * opérateur : lui transmettre l'id du paiement comme clé d'idempotence (voir {@code PaymentProvider}).
 */
@Component
public class OutboxDispatcher {

    private static final Logger log = LoggerFactory.getLogger(OutboxDispatcher.class);
    private static final int MAX_ERROR_LENGTH = 500;

    /** Ce qu'il est advenu d'une tâche lors d'un passage. Hiérarchie scellée, comme au chantier 3. */
    public sealed interface Outcome {
        UUID paymentId();

        /** L'opérateur a accepté ; la référence est enregistrée. */
        record Initiated(UUID paymentId, int attempt, String providerReference) implements Outcome {
        }

        /** L'opérateur a échoué ; nouvelle tentative programmée. */
        record RetryScheduled(UUID paymentId, int attempt, Instant nextAttemptAt, String error) implements Outcome {
        }

        /** Trop d'échecs ; le paiement est passé en FAILED. */
        record Abandoned(UUID paymentId, int attempt, String error) implements Outcome {
        }

        /** Un autre worker a réclamé la tâche avant nous : rien fait. */
        record NotClaimed(UUID paymentId) implements Outcome {
        }

        /**
         * Notre bail a expiré pendant l'appel et un autre worker a repris la tâche : notre résultat est
         * ignoré (le jeton {@code attempt} ne correspond plus).
         */
        record Superseded(UUID paymentId, int attempt) implements Outcome {
        }

        /**
         * Le paiement est devenu final sans nous (annulation par le marchand) : tâche close, aucune reprise.
         */
        record Cancelled(UUID paymentId, int attempt) implements Outcome {
        }

        /**
         * Erreur inattendue (base indisponible…). La tâche reste {@code IN_PROGRESS} ; elle sera
         * reprise à l'expiration du bail. Aucun traitement spécial n'est nécessaire : c'est le bail.
         */
        record Crashed(UUID paymentId, String error) implements Outcome {
        }
    }

    private record Claim(int attempt, Payment payment, boolean dejaTermine) {
    }

    private final OutboxTaskRepository tasks;
    private final PaymentRepository payments;
    private final ProviderRegistry providers;
    private final AuditService audit;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final OutboxProperties properties;
    private final MeterRegistry metrics;
    private final PaymentMetrics paymentMetrics;
    private final NotificationService notificationsMarchands;

    public OutboxDispatcher(OutboxTaskRepository tasks, PaymentRepository payments, ProviderRegistry providers,
                            AuditService audit, TransactionTemplate tx, Clock clock, OutboxProperties properties,
                            MeterRegistry metrics, PaymentMetrics paymentMetrics,
                            NotificationService notificationsMarchands) {
        this.tasks = tasks;
        this.payments = payments;
        this.providers = providers;
        this.audit = audit;
        this.tx = tx;
        this.clock = clock;
        this.properties = properties;
        this.metrics = metrics;
        this.paymentMetrics = paymentMetrics;
        this.notificationsMarchands = notificationsMarchands;
    }

    /**
     * Traite les tâches échues, en parallèle, une par thread virtuel.
     * <p>
     * {@code invokeAll} attend la fin de toutes les tâches. Chaque tâche gère ses propres échecs et
     * renvoie un {@link Outcome} : l'échec d'une tâche n'interrompt pas les autres. C'est pour cela
     * que {@code StructuredTaskScope} (concurrence structurée) n'est pas utilisé ici : son intérêt est
     * d'annuler les sœurs d'une tâche qui échoue, ce qu'on ne veut justement pas — et c'est encore une
     * API en preview en Java 21, qui exige {@code --enable-preview} jusqu'en production.
     *
     * @return le résultat de chaque tâche traitée ; vide s'il n'y avait rien à faire
     */
    public List<Outcome> dispatchDue() {
        List<UUID> due = tx.execute(s -> tasks.findDue(clock.instant(), Limit.of(properties.batchSize())));
        if (due == null || due.isEmpty()) {
            return List.of();
        }

        List<Callable<Outcome>> travaux = due.stream()
                .map(id -> (Callable<Outcome>) () -> process(id))
                .toList();

        List<Future<Outcome>> futurs;
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            futurs = executor.invokeAll(travaux);
        } catch (InterruptedException e) {
            // On rétablit le drapeau d'interruption : l'avaler ferait croire à l'appelant que tout va bien.
            Thread.currentThread().interrupt();
            return List.of();
        }

        List<Outcome> resultats = new ArrayList<>(futurs.size());
        for (int i = 0; i < futurs.size(); i++) {
            Outcome o = resultat(due.get(i), futurs.get(i));
            resultats.add(o);
            Counter.builder("nexuspay.outbox.outcomes")
                    .description("Résultats des tentatives d'initiation, par type")
                    .tag("outcome", etiquette(o))
                    .register(metrics)
                    .increment();
        }
        return resultats;
    }

    /**
     * Étiquette de métrique d'un résultat. {@code switch} sans {@code default} sur l'interface scellée :
     * ajouter un type de résultat sans lui donner d'étiquette ne compile pas (chantier 3).
     * <p>
     * L'étiquette est une valeur <b>fixe</b>, jamais l'id du paiement : chaque valeur distincte d'une
     * étiquette crée une série temporelle chez Prometheus. Un id par paiement en créerait des millions.
     */
    static String etiquette(Outcome o) {
        return switch (o) {
            case Outcome.Initiated i -> "initiated";
            case Outcome.RetryScheduled r -> "retry_scheduled";
            case Outcome.Abandoned a -> "abandoned";
            case Outcome.NotClaimed n -> "not_claimed";
            case Outcome.Superseded s -> "superseded";
            case Outcome.Crashed c -> "crashed";
            case Outcome.Cancelled c -> "cancelled";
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
            // 1. Transaction courte : réclamer la tâche.
            Instant now = clock.instant();
            Claim claim = tx.execute(s -> {
                if (tasks.claim(id, now, now.plus(properties.lease())) == 0) {
                    return null;
                }
                int attempt = tasks.findById(id).orElseThrow().getAttempts();
                Payment payment = payments.findById(id).orElseThrow();
                if (payment.getStatus().isFinal()) {
                    // Annulé entre deux tentatives (la tâche était IN_PROGRESS au moment de l'annulation, puis
                    // reprise) : surtout ne pas appeler l'opérateur.
                    tasks.abandon(id, attempt, "paiement déjà " + payment.getStatus() + " : appel opérateur évité", now);
                    return new Claim(attempt, payment, true);
                }
                return new Claim(attempt, payment, false);
            });
            if (claim == null) {
                return new Outcome.NotClaimed(id);
            }
            if (claim.dejaTermine()) {
                return new Outcome.Cancelled(id, claim.attempt());
            }

            // 2. Appel réseau, HORS de toute transaction. Chronométré : c'est la latence de l'opérateur.
            String reference;
            Timer.Sample chrono = Timer.start(metrics);
            String operateur = claim.payment().getProvider().name();
            try {
                reference = providers.get(claim.payment().getProvider()).initiate(claim.payment());
                chrono.stop(appelsOperateur(operateur, "success"));
            } catch (RuntimeException e) {
                chrono.stop(appelsOperateur(operateur,
                        e instanceof ProviderException.Rejected ? "rejected" : "failure"));
                return tx.execute(s -> onFailure(id, claim.attempt(), e));
            }

            // 3. Transaction courte : enregistrer le résultat.
            return tx.execute(s -> onSuccess(id, claim.attempt(), reference));
        } catch (RuntimeException e) {
            log.error("Tâche d'outbox {} : erreur inattendue, reprise à l'expiration du bail", id, e);
            return new Outcome.Crashed(id, e.toString());
        }
    }

    private Timer appelsOperateur(String operateur, String resultat) {
        return Timer.builder("nexuspay.provider.calls")
                .description("Durée des appels d'initiation à l'opérateur")
                .publishPercentileHistogram() // médiane, p95, p99 dans Grafana, pas seulement la moyenne
                .tag("provider", operateur)
                .tag("result", resultat)
                .register(metrics);
    }

    private Outcome onSuccess(UUID id, int attempt, String reference) {
        if (tasks.complete(id, attempt, clock.instant()) == 0) {
            log.warn("Tâche d'outbox {} : tentative {} dépassée par une autre, référence {} ignorée",
                    id, attempt, reference);
            return new Outcome.Superseded(id, attempt);
        }
        Payment payment = payments.findById(id).orElseThrow();
        payment.attachProviderReference(reference, clock);
        audit.record("PROVIDER_INITIATED", id, "reference=" + reference + " tentative=" + attempt);
        if (payment.getCancelledAt() != null) {
            // Annulé pendant l'appel : la demande est sur le téléphone du client. La référence est gardée pour
            // reconnaître un SUCCESS tardif (LateSuccessRecorder).
            log.warn("Paiement {} annulé pendant son initiation : demande transmise à {} quand même ({})", id,
                    payment.getProvider(), reference);
        }
        return new Outcome.Initiated(id, attempt, reference);
    }

    private Outcome onFailure(UUID id, int attempt, RuntimeException cause) {
        String error = tronquer(cause.toString());
        Instant now = clock.instant();

        // Un refus explicite de l'opérateur ne changera pas à la reprise : on abandonne tout de suite.
        boolean refus = cause instanceof ProviderException.Rejected;
        Payment annule = payments.findById(id).filter(p -> p.getStatus().isFinal()).orElse(null);
        if (annule != null) {
            // Annulé pendant l'appel : ni reprise, ni second passage en FAILED (déjà fait par l'annulation).
            if (tasks.abandon(id, attempt, error, now) == 0) {
                return new Outcome.Superseded(id, attempt);
            }
            audit.record("PROVIDER_INITIATION_FAILED", id, tronquer("tentative=" + attempt + " sans reprise, paiement déjà "
                    + annule.getStatus() + " : " + error));
            return new Outcome.Cancelled(id, attempt);
        }
        if (refus || attempt >= properties.maxAttempts()) {
            if (tasks.abandon(id, attempt, error, now) == 0) {
                return new Outcome.Superseded(id, attempt);
            }
            Payment payment = payments.findById(id).orElseThrow();
            payment.complete(PaymentStatus.FAILED, clock);
            paymentMetrics.termine(payment.getProvider(), PaymentStatus.FAILED, PaymentMetrics.Origine.ABANDON_OUTBOX);
            notificationsMarchands.paiementTermine(payment);
            String raison = refus
                    ? "initiation refusée par l'opérateur : " + error
                    : "initiation abandonnée après " + attempt + " tentatives : " + error;
            audit.record("PAYMENT_FAILED", id, tronquer(raison));
            log.error("Paiement {} : {}", id, raison);
            return new Outcome.Abandoned(id, attempt, error);
        }

        Instant next = now.plus(properties.backoff(attempt));
        if (tasks.scheduleRetry(id, attempt, next, error, now) == 0) {
            return new Outcome.Superseded(id, attempt);
        }
        audit.record("PROVIDER_INITIATION_FAILED", id,
                tronquer("tentative=" + attempt + " reprise=" + next + " erreur=" + error));
        log.warn("Paiement {} : tentative {} échouée, reprise à {} : {}", id, attempt, next, error);
        return new Outcome.RetryScheduled(id, attempt, next, error);
    }

    private static String tronquer(String s) {
        return s.length() <= MAX_ERROR_LENGTH ? s : s.substring(0, MAX_ERROR_LENGTH);
    }
}
