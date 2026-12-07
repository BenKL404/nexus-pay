package tg.nexuspay.notification;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.data.domain.Persistable;

/**
 * Une notification à envoyer à un marchand.
 * <p>
 * Comme {@code OutboxTask} : l'entité ne sert qu'à l'insertion et à la lecture. Toutes les transitions
 * d'état passent par les {@code UPDATE} conditionnels de {@link MerchantNotificationRepository}.
 */
@Entity
@Table(name = "merchant_notifications")
public class MerchantNotification implements Persistable<UUID> {

    @Id
    private UUID id;

    @Column(name = "merchant_id", nullable = false)
    private UUID merchantId;

    @Column(name = "payment_id", nullable = false)
    private UUID paymentId;

    /** Sujet de l'événement : le paiement, ou le remboursement. Unique avec le type d'événement. */
    @Column(name = "subject_id", nullable = false)
    private UUID subjectId;

    @Column(name = "event_type", nullable = false, length = 32)
    private String eventType;

    @Column(nullable = false, length = 4000)
    private String payload;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private NotificationStatus status;

    @Column(nullable = false)
    private int attempts;

    @Column(name = "next_attempt_at", nullable = false)
    private Instant nextAttemptAt;

    @Column(name = "last_error", length = 500)
    private String lastError;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "delivered_at")
    private Instant deliveredAt;

    @Transient
    private boolean isNew = true;

    protected MerchantNotification() {
        // JPA
    }

    static MerchantNotification create(UUID id, UUID merchantId, UUID paymentId, UUID subjectId, String eventType,
                                       String payload, Clock clock) {
        MerchantNotification n = new MerchantNotification();
        n.id = id;
        n.merchantId = merchantId;
        n.paymentId = paymentId;
        n.subjectId = subjectId;
        n.eventType = eventType;
        n.payload = payload;
        n.status = NotificationStatus.PENDING;
        n.attempts = 0;
        n.createdAt = clock.instant();
        n.updatedAt = n.createdAt;
        n.nextAttemptAt = n.createdAt;
        return n;
    }

    @PostLoad
    @PostPersist
    void markNotNew() {
        this.isNew = false;
    }

    @Override
    public UUID getId() { return id; }

    @Override
    public boolean isNew() { return isNew; }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof MerchantNotification other)) {
            return false;
        }
        return getId() != null && getId().equals(other.getId());
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(getId());
    }

    public UUID getMerchantId() { return merchantId; }
    public UUID getPaymentId() { return paymentId; }
    public UUID getSubjectId() { return subjectId; }
    public String getEventType() { return eventType; }
    public String getPayload() { return payload; }
    public NotificationStatus getStatus() { return status; }
    public int getAttempts() { return attempts; }
    public Instant getNextAttemptAt() { return nextAttemptAt; }
    public String getLastError() { return lastError; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getDeliveredAt() { return deliveredAt; }
}
