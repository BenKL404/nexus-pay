package tg.nexuspay.outbox;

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
 * Une tâche d'outbox : « appeler l'opérateur pour ce paiement ».
 * <p>
 * Cette entité ne sert qu'à l'<em>insertion</em> et à la lecture. Toutes les transitions d'état passent
 * par des {@code UPDATE ... WHERE} conditionnels dans {@link OutboxTaskRepository} : c'est la base qui
 * arbitre entre deux workers, comme {@code AtomicReference.compareAndSet} arbitrait entre deux threads
 * au chantier 4. Charger l'entité, la modifier et la sauvegarder ne le permettrait pas : deux workers
 * pourraient lire le même état et écrire chacun le leur.
 * <p>
 * Implémente {@link Persistable} pour la même raison que {@code IdempotencyRecord} : l'id est attribué
 * (c'est celui du paiement), donc sans cela Spring Data ferait un {@code merge} au lieu d'un INSERT.
 */
@Entity
@Table(name = "outbox_tasks")
public class OutboxTask implements Persistable<UUID> {

    @Id
    @Column(name = "payment_id")
    private UUID paymentId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private OutboxStatus status;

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

    @Transient
    private boolean isNew = true;

    protected OutboxTask() {
        // JPA
    }

    /** Nouvelle tâche, à exécuter dès que possible. */
    public static OutboxTask forPayment(UUID paymentId, Clock clock) {
        OutboxTask t = new OutboxTask();
        t.paymentId = paymentId;
        t.status = OutboxStatus.PENDING;
        t.attempts = 0;
        t.createdAt = clock.instant();
        t.updatedAt = t.createdAt;
        t.nextAttemptAt = t.createdAt;
        return t;
    }

    @PostLoad
    @PostPersist
    void markNotNew() {
        this.isNew = false;
    }

    @Override
    public UUID getId() { return paymentId; }

    @Override
    public boolean isNew() { return isNew; }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof OutboxTask other)) {
            return false;
        }
        return getPaymentId() != null && getPaymentId().equals(other.getPaymentId());
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(getPaymentId());
    }

    public UUID getPaymentId() { return paymentId; }
    public OutboxStatus getStatus() { return status; }
    public int getAttempts() { return attempts; }
    public Instant getNextAttemptAt() { return nextAttemptAt; }
    public String getLastError() { return lastError; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
