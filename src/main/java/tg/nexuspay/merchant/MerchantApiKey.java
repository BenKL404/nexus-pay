package tg.nexuspay.merchant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/**
 * Une clé d'API d'un marchand, réduite à son empreinte SHA-256 et à son préfixe (voir {@link Merchant} pour le
 * choix de SHA-256). Un marchand peut avoir plusieurs clés valides à la fois, le temps d'une rotation.
 * <p>
 * {@code expiresAt} nul : valide sans limite. Une clé n'est jamais supprimée : la révoquer, c'est la faire
 * expirer, ce qui garde l'historique. Les dates d'expiration ne sont modifiées que par la requête conditionnelle
 * {@link MerchantApiKeyRepository#expirerAuPlusTard}, qui ne peut que les avancer.
 * <p>
 * Pas d'{@code equals}/{@code hashCode} : identifiant généré par la base, même raison que {@code AuditEvent}.
 */
@Entity
@Table(name = "merchant_api_keys")
public class MerchantApiKey {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "merchant_id", nullable = false)
    private UUID merchantId;

    @Column(name = "key_hash", nullable = false, unique = true, length = 64)
    private String keyHash;

    @Column(name = "key_prefix", nullable = false, length = 16)
    private String keyPrefix;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "expires_at")
    private Instant expiresAt;

    protected MerchantApiKey() {
        // JPA
    }

    MerchantApiKey(UUID merchantId, String keyHash, String keyPrefix, Instant createdAt) {
        this.merchantId = merchantId;
        this.keyHash = keyHash;
        this.keyPrefix = keyPrefix;
        this.createdAt = createdAt;
    }

    public Long getId() { return id; }
    public UUID getMerchantId() { return merchantId; }
    public String getKeyPrefix() { return keyPrefix; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getExpiresAt() { return expiresAt; }
}
