package tg.nexuspay.idempotency;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.io.Serializable;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.data.domain.Persistable;

/**
 * Mémorise chaque clé d'idempotence reçue, l'empreinte de la requête et le paiement créé.
 * Si le marchand renvoie la même requête (coupure réseau, timeout), il récupère le même paiement
 * au lieu de débiter le client deux fois.
 */
@Entity
@Table(name = "idempotency_records")
public class IdempotencyRecord implements Persistable<IdempotencyRecord.Cle> {

    /**
     * Clé composée : une clé d'idempotence n'est unique que <em>pour un marchand</em>. Deux marchands qui
     * utilisent tous deux « cmd-1 » ne doivent pas se voir renvoyer le paiement l'un de l'autre.
     * <p>
     * Un {@code record} comme identifiant : immuable, et {@code equals}/{@code hashCode} sur ses deux
     * composantes sont fournis par Java — exactement ce qu'exige un identifiant JPA.
     * {@code Serializable} est imposé par JPA pour une clé composée.
     */
    @Embeddable
    public record Cle(@Column(name = "merchant_id") UUID merchantId,
                      @Column(name = "idempotency_key", length = 100) String key) implements Serializable {
    }

    @EmbeddedId
    private Cle cle;

    @Column(name = "request_hash", nullable = false, length = 64)
    private String requestHash;

    @Column(name = "payment_id", nullable = false)
    private UUID paymentId;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    /**
     * Toujours un INSERT pour un nouvel enregistrement : en cas de requêtes simultanées avec la même clé,
     * la seconde échoue sur la clé primaire au lieu d'écraser la première (ce que ferait un merge).
     */
    @Transient
    private boolean isNew = true;

    protected IdempotencyRecord() {
        // JPA
    }

    public IdempotencyRecord(UUID merchantId, String key, String requestHash, UUID paymentId, Clock clock) {
        this.cle = new Cle(merchantId, key);
        this.requestHash = requestHash;
        this.paymentId = paymentId;
        this.createdAt = clock.instant();
    }

    @PostLoad
    @PostPersist
    void markNotNew() {
        this.isNew = false;
    }

    /**
     * Égalité sur la clé d'idempotence : c'est la clé primaire, elle est fournie par le marchand à la
     * construction et ne change plus. Même raisonnement que {@code Payment#equals}, avec une clé
     * naturelle au lieu d'un UUID.
     */
    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof IdempotencyRecord other)) {
            return false;
        }
        return getId() != null && getId().equals(other.getId());
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(getId());
    }

    @Override
    public Cle getId() { return cle; }

    @Override
    public boolean isNew() { return isNew; }

    public UUID getMerchantId() { return cle.merchantId(); }
    public String getKey() { return cle.key(); }
    public String getRequestHash() { return requestHash; }
    public UUID getPaymentId() { return paymentId; }
    public Instant getCreatedAt() { return createdAt; }
}
