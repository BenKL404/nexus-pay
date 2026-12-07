package tg.nexuspay.refund;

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
import tg.nexuspay.common.BusinessError;
import tg.nexuspay.common.BusinessException;

/**
 * Remboursement d'un paiement {@code SUCCESS}, total ou partiel.
 * <p>
 * Entité à cycle de vie propre, et non un nouveau statut de {@code Payment} : le paiement reste {@code SUCCESS}
 * (promesse faite aux intégrateurs : un statut final ne change plus). Un paiement peut avoir plusieurs
 * remboursements, dont la somme ne dépasse jamais son montant (voir {@code RefundService}).
 * <p>
 * <b>Écrite une fois, puis modifiée uniquement par les UPDATE conditionnels de {@link RefundRepository}</b>,
 * comme une tâche d'outbox : jamais chargée, modifiée puis sauvegardée. D'où l'absence de setter.
 * <p>
 * {@code equals}/{@code hashCode} sur l'id seul, attribué à la création (même raisonnement que {@code Payment}).
 */
@Entity
@Table(name = "refunds")
public class Refund implements Persistable<UUID> {

    @Id
    private UUID id;

    @Column(name = "payment_id", nullable = false)
    private UUID paymentId;

    @Column(name = "merchant_id", nullable = false)
    private UUID merchantId;

    @Column(nullable = false)
    private long amount;

    @Column(length = 140)
    private String reason;

    @Column(name = "idempotency_key", nullable = false, length = 100)
    private String idempotencyKey;

    @Column(name = "request_hash", nullable = false, length = 64)
    private String requestHash;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private RefundStatus status;

    @Column(nullable = false)
    private int attempts;

    @Column(name = "next_attempt_at", nullable = false)
    private Instant nextAttemptAt;

    @Column(name = "last_error", length = 500)
    private String lastError;

    @Column(name = "provider_reference", length = 64)
    private String providerReference;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    @Transient
    private boolean isNew = true;

    protected Refund() {
        // JPA
    }

    static Refund create(UUID paymentId, UUID merchantId, long amount, String reason, String idempotencyKey,
                         String requestHash, Clock clock) {
        if (amount <= 0) {
            throw new BusinessException(new BusinessError.InvalidAmount(amount));
        }
        Refund r = new Refund();
        r.id = UUID.randomUUID();
        r.paymentId = paymentId;
        r.merchantId = merchantId;
        r.amount = amount;
        r.reason = reason;
        r.idempotencyKey = idempotencyKey;
        r.requestHash = requestHash;
        r.status = RefundStatus.PENDING;
        r.attempts = 0;
        r.createdAt = clock.instant();
        r.updatedAt = r.createdAt;
        r.nextAttemptAt = r.createdAt;
        return r;
    }

    @PostLoad
    @PostPersist
    void markNotNew() {
        this.isNew = false;
    }

    @Override
    public boolean isNew() { return isNew; }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Refund other)) {
            return false;
        }
        return getId() != null && getId().equals(other.getId());
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(getId());
    }

    @Override
    public UUID getId() { return id; }
    public UUID getPaymentId() { return paymentId; }
    public UUID getMerchantId() { return merchantId; }
    public long getAmount() { return amount; }
    public String getReason() { return reason; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public String getRequestHash() { return requestHash; }
    public RefundStatus getStatus() { return status; }
    public int getAttempts() { return attempts; }
    public Instant getNextAttemptAt() { return nextAttemptAt; }
    public String getLastError() { return lastError; }
    public String getProviderReference() { return providerReference; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public Instant getCompletedAt() { return completedAt; }
}
