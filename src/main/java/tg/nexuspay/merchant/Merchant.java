package tg.nexuspay.merchant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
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
 * Un marchand : le client de Nexus Pay qui intègre l'API.
 * <p>
 * La clé d'API n'est jamais conservée, seulement son empreinte SHA-256, dans {@link MerchantApiKey}. Une
 * empreinte simple suffit ici, contrairement à un mot de passe : la clé est une valeur aléatoire de
 * 256 bits, impossible à deviner par force brute, donc inutile de la ralentir avec bcrypt. Et une
 * empreinte déterministe permet de retrouver le marchand par simple recherche indexée.
 * <p>
 * Le secret de notification, lui, est conservé en clair : il servira à <em>signer</em> les
 * notifications envoyées au marchand, il faut donc pouvoir le relire.
 * <p>
 * {@link Persistable} : l'id est attribué à la création, donc sans cela Spring Data ferait un
 * {@code merge} (SELECT puis INSERT) au lieu d'un INSERT — même motif que {@code IdempotencyRecord}.
 */
@Entity
@Table(name = "merchants")
public class Merchant implements Persistable<UUID> {

    @Id
    private UUID id;

    @Column(nullable = false, length = 100)
    private String name;

    @Column(name = "notification_url", length = 500)
    private String notificationUrl;

    @Column(name = "notification_secret", nullable = false, length = 100)
    private String notificationSecret;

    /** Secret précédent, encore utilisé pour une seconde signature jusqu'à {@code previousSecretExpiresAt}. */
    @Column(name = "previous_notification_secret", length = 100)
    private String previousNotificationSecret;

    @Column(name = "previous_secret_expires_at")
    private Instant previousSecretExpiresAt;

    @Column(nullable = false)
    private boolean active;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Transient
    private boolean isNew = true;

    protected Merchant() {
        // JPA
    }

    static Merchant create(String name, String notificationUrl, String notificationSecret, Clock clock) {
        Merchant m = new Merchant();
        m.id = UUID.randomUUID();
        m.name = name;
        m.notificationUrl = notificationUrl;
        m.notificationSecret = notificationSecret;
        m.active = true;
        m.createdAt = clock.instant();
        return m;
    }

    @PostLoad
    @PostPersist
    void markNotNew() {
        this.isNew = false;
    }

    @Override
    public boolean isNew() {
        return isNew;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Merchant other)) {
            return false;
        }
        return getId() != null && getId().equals(other.getId());
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(getId());
    }

    /** Nouvelle URL, déjà validée par {@code MerchantService}. Relue à chaque envoi : vaut aussi pour les notifications en attente. */
    void changerUrlNotification(String url) {
        this.notificationUrl = url;
    }

    /**
     * Secrets avec lesquels signer une notification à {@code maintenant} : le secret courant, puis le précédent
     * s'il est encore dans sa période de transition (borne exclue).
     */
    public java.util.List<String> secretsDeSignature(Instant maintenant) {
        if (previousNotificationSecret != null && previousSecretExpiresAt != null
                && previousSecretExpiresAt.isAfter(maintenant)) {
            return java.util.List.of(notificationSecret, previousNotificationSecret);
        }
        return java.util.List.of(notificationSecret);
    }

    /**
     * Le secret courant devient le précédent, accepté jusqu'à {@code finAncien} ; {@code null} : abandonné aussitôt.
     * Un secret précédent encore en transition est remplacé : seuls deux secrets coexistent.
     */
    void remplacerSecret(String nouveau, Instant finAncien) {
        this.previousNotificationSecret = finAncien == null ? null : this.notificationSecret;
        this.previousSecretExpiresAt = finAncien;
        this.notificationSecret = nouveau;
    }

    void activer(boolean actif) {
        this.active = actif;
    }

    @Override
    public UUID getId() { return id; }
    public String getName() { return name; }
    public String getNotificationUrl() { return notificationUrl; }
    public String getNotificationSecret() { return notificationSecret; }
    public boolean isActive() { return active; }
    public Instant getCreatedAt() { return createdAt; }
}
