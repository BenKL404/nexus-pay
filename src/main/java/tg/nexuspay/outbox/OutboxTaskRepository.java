package tg.nexuspay.outbox;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

/**
 * Accès aux tâches d'outbox.
 * <p>
 * Chaque transition est un {@code UPDATE} conditionnel qui renvoie le nombre de lignes modifiées :
 * 1 = la transition a eu lieu, 0 = l'état n'était plus celui attendu (un autre worker est passé avant).
 * C'est un compare-and-set exécuté par la base, atomique même entre plusieurs instances de
 * l'application.
 * <p>
 * Le numéro de tentative ({@code attempts}) sert de <b>jeton de clôture</b> (fencing token) : un worker
 * ne peut conclure que la tentative qu'il a lui-même réclamée. Si son bail a expiré et qu'un autre
 * worker a repris la tâche, {@code attempts} a changé et ses écritures ne s'appliquent plus.
 */
public interface OutboxTaskRepository extends JpaRepository<OutboxTask, UUID> {

    /** Tâches non terminées (en attente ou en cours) : l'arriéré de l'outbox. */
    @Query("""
            select count(t) from OutboxTask t
             where t.status in (tg.nexuspay.outbox.OutboxStatus.PENDING, tg.nexuspay.outbox.OutboxStatus.IN_PROGRESS)
            """)
    long countBacklog();

    /** Date de création de la plus ancienne tâche non terminée, ou {@code null} s'il n'y en a pas. */
    @Query("""
            select min(t.createdAt) from OutboxTask t
             where t.status in (tg.nexuspay.outbox.OutboxStatus.PENDING, tg.nexuspay.outbox.OutboxStatus.IN_PROGRESS)
            """)
    Instant oldestBacklogCreatedAt();

    /** Tâches à traiter maintenant : en attente et échues, ou en cours avec un bail expiré. */
    @Query("""
            select t.paymentId from OutboxTask t
             where t.status in (tg.nexuspay.outbox.OutboxStatus.PENDING, tg.nexuspay.outbox.OutboxStatus.IN_PROGRESS)
               and t.nextAttemptAt <= :now
             order by t.nextAttemptAt
            """)
    List<UUID> findDue(Instant now, Limit limit);

    /**
     * Réclame la tâche pour une nouvelle tentative. {@code nextAttemptAt} devient la fin du bail.
     * {@code clearAutomatically} : un UPDATE en masse contourne le contexte de persistance ; sans
     * vidage, une entité déjà chargée dans la transaction garderait ses anciennes valeurs.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update OutboxTask t
               set t.status = tg.nexuspay.outbox.OutboxStatus.IN_PROGRESS,
                   t.attempts = t.attempts + 1,
                   t.nextAttemptAt = :leaseEnd,
                   t.updatedAt = :now
             where t.paymentId = :id
               and t.status in (tg.nexuspay.outbox.OutboxStatus.PENDING, tg.nexuspay.outbox.OutboxStatus.IN_PROGRESS)
               and t.nextAttemptAt <= :now
            """)
    int claim(UUID id, Instant now, Instant leaseEnd);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update OutboxTask t
               set t.status = tg.nexuspay.outbox.OutboxStatus.DONE,
                   t.lastError = null,
                   t.updatedAt = :now
             where t.paymentId = :id
               and t.status = tg.nexuspay.outbox.OutboxStatus.IN_PROGRESS
               and t.attempts = :attempt
            """)
    int complete(UUID id, int attempt, Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update OutboxTask t
               set t.status = tg.nexuspay.outbox.OutboxStatus.PENDING,
                   t.nextAttemptAt = :next,
                   t.lastError = :error,
                   t.updatedAt = :now
             where t.paymentId = :id
               and t.status = tg.nexuspay.outbox.OutboxStatus.IN_PROGRESS
               and t.attempts = :attempt
            """)
    int scheduleRetry(UUID id, int attempt, Instant next, String error, Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update OutboxTask t
               set t.status = tg.nexuspay.outbox.OutboxStatus.FAILED,
                   t.lastError = :error,
                   t.updatedAt = :now
             where t.paymentId = :id
               and t.status = tg.nexuspay.outbox.OutboxStatus.IN_PROGRESS
               and t.attempts = :attempt
            """)
    int abandon(UUID id, int attempt, String error, Instant now);

    /**
     * Paiement annulé par le marchand : ferme la tâche si elle attend encore. Une tâche {@code IN_PROGRESS} n'est
     * pas touchée (le jeton {@code attempts} appartient au worker qui appelle l'opérateur) : c'est lui qui la conclut.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update OutboxTask t
               set t.status = tg.nexuspay.outbox.OutboxStatus.FAILED,
                   t.lastError = 'paiement annulé par le marchand',
                   t.updatedAt = :now
             where t.paymentId = :id
               and t.status = tg.nexuspay.outbox.OutboxStatus.PENDING
            """)
    int annulerEnAttente(UUID id, Instant now);
}
