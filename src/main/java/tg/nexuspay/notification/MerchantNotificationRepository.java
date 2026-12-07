package tg.nexuspay.notification;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

/**
 * Mêmes règles que {@code OutboxTaskRepository} : chaque transition est un {@code UPDATE} conditionnel qui
 * renvoie 0 ou 1, et {@code attempts} sert de jeton de clôture entre instances.
 */
public interface MerchantNotificationRepository extends JpaRepository<MerchantNotification, UUID> {

    boolean existsBySubjectIdAndEventType(UUID subjectId, String eventType);

    List<MerchantNotification> findByPaymentIdOrderByCreatedAt(UUID paymentId);

    @Query("""
            select n.id from MerchantNotification n
             where n.status in (tg.nexuspay.notification.NotificationStatus.PENDING,
                                tg.nexuspay.notification.NotificationStatus.IN_PROGRESS)
               and n.nextAttemptAt <= :now
             order by n.nextAttemptAt
            """)
    List<UUID> findDue(Instant now, Limit limit);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update MerchantNotification n
               set n.status = tg.nexuspay.notification.NotificationStatus.IN_PROGRESS,
                   n.attempts = n.attempts + 1,
                   n.nextAttemptAt = :leaseEnd,
                   n.updatedAt = :now
             where n.id = :id
               and n.status in (tg.nexuspay.notification.NotificationStatus.PENDING,
                                tg.nexuspay.notification.NotificationStatus.IN_PROGRESS)
               and n.nextAttemptAt <= :now
            """)
    int claim(UUID id, Instant now, Instant leaseEnd);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update MerchantNotification n
               set n.status = tg.nexuspay.notification.NotificationStatus.DELIVERED,
                   n.lastError = null,
                   n.deliveredAt = :now,
                   n.updatedAt = :now
             where n.id = :id
               and n.status = tg.nexuspay.notification.NotificationStatus.IN_PROGRESS
               and n.attempts = :attempt
            """)
    int complete(UUID id, int attempt, Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update MerchantNotification n
               set n.status = tg.nexuspay.notification.NotificationStatus.PENDING,
                   n.nextAttemptAt = :next,
                   n.lastError = :error,
                   n.updatedAt = :now
             where n.id = :id
               and n.status = tg.nexuspay.notification.NotificationStatus.IN_PROGRESS
               and n.attempts = :attempt
            """)
    int scheduleRetry(UUID id, int attempt, Instant next, String error, Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update MerchantNotification n
               set n.status = tg.nexuspay.notification.NotificationStatus.FAILED,
                   n.lastError = :error,
                   n.updatedAt = :now
             where n.id = :id
               and n.status = tg.nexuspay.notification.NotificationStatus.IN_PROGRESS
               and n.attempts = :attempt
            """)
    int abandon(UUID id, int attempt, String error, Instant now);

    @Query("""
            select count(n) from MerchantNotification n
             where n.status in (tg.nexuspay.notification.NotificationStatus.PENDING,
                                tg.nexuspay.notification.NotificationStatus.IN_PROGRESS)
            """)
    long countBacklog();

    @Query("""
            select min(n.createdAt) from MerchantNotification n
             where n.status in (tg.nexuspay.notification.NotificationStatus.PENDING,
                                tg.nexuspay.notification.NotificationStatus.IN_PROGRESS)
            """)
    Instant oldestBacklogCreatedAt();
}
