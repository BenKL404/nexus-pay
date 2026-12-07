package tg.nexuspay.payment;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import tg.nexuspay.common.BusinessError;
import tg.nexuspay.common.BusinessException;
import tg.nexuspay.provider.ProviderCode;


/**
 * Un paiement Mobile Money.
 * <p>
 * Le montant est stocké en francs CFA (XOF), qui n'ont pas de centimes : un {@code long} suffit
 * et évite toute erreur d'arrondi.
 * <p>
 * Les méthodes qui horodatent reçoivent une {@link Clock} en paramètre plutôt que d'appeler
 * {@code Instant.now()}. Une entité JPA est instanciée par Hibernate, pas par Spring : rien ne peut
 * lui être injecté, donc le temps entre par la signature. C'est ce qui rend testable une règle comme
 * « un paiement resté PENDING plus de 15 minutes expire » sans faire dormir le thread.
 */
@Entity
@Table(name = "payments")
public class Payment {

    @Id
    private UUID id;

    @Column(nullable = false)
    private long amount;

    @Column(nullable = false, length = 3)
    private String currency;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private ProviderCode provider;

    /** Marchand propriétaire. {@code null} uniquement pour les paiements créés avant les comptes marchands. */
    @Column(name = "merchant_id", updatable = false)
    private UUID merchantId;

    @Column(name = "payer_phone", nullable = false, length = 20)
    private String payerPhone;

    @Column(name = "merchant_reference", nullable = false, length = 64)
    private String merchantReference;

    @Column(name = "provider_reference", unique = true, length = 64)
    private String providerReference;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private PaymentStatus status;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /** Date d'expiration : renseignée seulement si le paiement est passé en FAILED par expiration. */
    @Column(name = "expired_at")
    private Instant expiredAt;

    @Column(name = "cancelled_at")
    private Instant cancelledAt;

    @Version
    private Long version; // null tant que non persisté : Spring Data fait alors un INSERT, pas un merge

    protected Payment() {
        // JPA
    }

    public static Payment create(UUID merchantId, long amount, ProviderCode provider, String payerPhone,
                                 String merchantReference, Clock clock) {
        if (amount <= 0) {
            throw new BusinessException(new BusinessError.InvalidAmount(amount));
        }
        Payment p = new Payment();
        p.id = UUID.randomUUID();
        p.merchantId = merchantId;
        p.amount = amount;
        p.currency = "XOF";
        p.provider = provider;
        p.payerPhone = payerPhone;
        p.merchantReference = merchantReference;
        p.status = PaymentStatus.PENDING;
        p.createdAt = clock.instant();
        p.updatedAt = p.createdAt;
        return p;
    }

    public void attachProviderReference(String reference, Clock clock) {
        this.providerReference = reference;
        this.updatedAt = clock.instant();
    }

    /**
     * Passe le paiement à un statut final. Refuse toute transition depuis un statut déjà final.
     */
    public void complete(PaymentStatus newStatus, Clock clock) {
        if (!newStatus.isFinal()) {
            throw new BusinessException(new BusinessError.InvalidTransition(status, newStatus));
        }
        if (status.isFinal()) {
            throw new BusinessException(new BusinessError.InvalidTransition(status, newStatus));
        }
        this.status = newStatus;
        this.updatedAt = clock.instant();
    }

    /**
     * Le client n'a pas validé à temps : le paiement passe en FAILED, avec sa date d'expiration.
     * <p>
     * FAILED et non un nouveau statut : un intégrateur sait déjà traiter FAILED, et la promesse « un statut
     * final ne change plus » s'applique. {@code expiredAt} permet de distinguer l'expiration d'un refus.
     */
    public void expire(Clock clock) {
        complete(PaymentStatus.FAILED, clock);
        this.expiredAt = this.updatedAt;
    }

    /**
     * Le marchand renonce au paiement avant la validation du client : FAILED, avec sa date d'annulation.
     * <p>
     * Même raisonnement que {@link #expire} : pas de nouveau statut. Nexus Pay cesse d'attendre, mais aucun
     * opérateur ne sait annuler une demande déjà envoyée au téléphone du client : s'il la valide quand même, le
     * SUCCESS reçu est tracé comme une anomalie à rembourser ({@code LateSuccessRecorder}).
     */
    public void cancel(Clock clock) {
        complete(PaymentStatus.FAILED, clock);
        this.cancelledAt = this.updatedAt;
    }

    /** Terminé par Nexus Pay sans réponse de l'opérateur (expiré ou annulé) : un SUCCESS ultérieur est une anomalie. */
    public boolean termineSansOperateur() {
        return expiredAt != null || cancelledAt != null;
    }

    /**
     * Deux {@code Payment} sont égaux s'ils représentent la même ligne en base, c'est-à-dire le même id.
     * <p>
     * Pourquoi l'id seul, et pas les autres champs :
     * <ul>
     *   <li><b>Pas tous les champs</b> (la version que génère un IDE) : {@code status} et
     *       {@code updatedAt} changent au fil du cycle de vie. Le {@code hashCode} changerait avec eux,
     *       et un paiement rangé dans un {@code HashSet} deviendrait introuvable après un webhook.</li>
     *   <li><b>Pas {@code merchantReference}</b> : rien n'empêche un marchand de réutiliser une
     *       référence pour deux paiements distincts (une commande relancée après échec). Ce n'est pas
     *       une identité.</li>
     *   <li><b>L'id</b> : un UUID attribué dans {@link #create}, avant toute persistance, et qui ne
     *       change plus jamais. Il est donc valable dès la naissance de l'objet.</li>
     * </ul>
     * <p>
     * {@code instanceof} plutôt que {@code getClass() != o.getClass()} : avec le chargement paresseux,
     * Hibernate renvoie un proxy, sous-classe générée de {@code Payment}. Avec {@code getClass()}, une
     * entité et son proxy ne seraient jamais égaux.
     * <p>
     * {@code other.getId()} et non {@code other.id} : les champs d'un proxy Hibernate non initialisé
     * sont vides ; seul l'appel de méthode est intercepté et renvoie la bonne valeur.
     */
    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Payment other)) {
            return false;
        }
        return getId() != null && getId().equals(other.getId());
    }

    /**
     * Fondé sur l'id seul, comme {@link #equals}, et donc stable quand le statut change.
     */
    @Override
    public int hashCode() {
        return Objects.hashCode(getId());
    }

    public UUID getId() { return id; }
    public UUID getMerchantId() { return merchantId; }
    public long getAmount() { return amount; }
    public String getCurrency() { return currency; }
    public ProviderCode getProvider() { return provider; }
    public String getPayerPhone() { return payerPhone; }
    public String getMerchantReference() { return merchantReference; }
    public String getProviderReference() { return providerReference; }
    public PaymentStatus getStatus() { return status; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public Instant getExpiredAt() { return expiredAt; }
    public Instant getCancelledAt() { return cancelledAt; }
}
