package tg.nexuspay.audit;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

/**
 * Trace d'audit : on ajoute, on ne modifie ni ne supprime jamais.
 * <p>
 * <b>Volontairement sans {@code equals}/{@code hashCode}</b> : on garde l'égalité par identité héritée
 * d'{@code Object}. Contrairement à {@code Payment}, l'id est {@code @GeneratedValue}, donc
 * {@code null} jusqu'à l'insertion. Un {@code equals} fondé sur l'id rendrait égales toutes les
 * traces non encore persistées, et un {@code hashCode} fondé sur l'id changerait au moment de
 * l'insertion, ce qui casse tout {@code HashSet} où la trace aurait été rangée avant.
 * <p>
 * Il existe des contournements (comparer l'id seulement s'il est non nul, et renvoyer un
 * {@code hashCode} constant par classe), mais ils ne servent à rien ici : une trace n'est jamais
 * comparée, ni rangée dans un ensemble, ni rechargée pour être fusionnée. Écrire du code pour un
 * besoin qui n'existe pas, c'est ajouter un endroit où se tromper.
 */
@Entity
@Table(name = "audit_events")
public class AuditEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "occurred_at", nullable = false, updatable = false)
    private Instant occurredAt;

    @Column(nullable = false, length = 64, updatable = false)
    private String action;

    @Column(name = "payment_id", updatable = false)
    private UUID paymentId;

    @Column(length = 500, updatable = false)
    private String details;

    protected AuditEvent() {
        // JPA
    }

    public AuditEvent(String action, UUID paymentId, String details, Clock clock) {
        this.occurredAt = clock.instant();
        this.action = action;
        this.paymentId = paymentId;
        this.details = details;
    }

    public Long getId() { return id; }
    public Instant getOccurredAt() { return occurredAt; }
    public String getAction() { return action; }
    public UUID getPaymentId() { return paymentId; }
    public String getDetails() { return details; }
}
