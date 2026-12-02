package tg.nexuspay.webhook;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tg.nexuspay.payment.PaymentStatus;
import tg.nexuspay.provider.ProviderCode;

/**
 * Webhooks signés mis de côté parce que leur référence opérateur n'est pas encore connue.
 * <p>
 * <b>Deux situations réelles</b> : un opérateur qui refuse immédiatement (solde insuffisant) peut notifier
 * avant que le dispatcher ait enregistré la référence ; et si notre appel a expiré alors que l'opérateur l'a
 * traité, le webhook porte une référence que nous n'avons jamais reçue — jusqu'à ce que la reprise de
 * l'outbox, avec la même clé d'idempotence, nous la rende. Répondre 404 dans ces cas faisait perdre la
 * notification : beaucoup d'opérateurs ne relancent pas après une erreur 4xx.
 * <p>
 * <b>JDBC plutôt que JPA</b> : une table à clé composée, quatre requêtes. {@code JdbcTemplate} participe à la
 * transaction JPA en cours (même connexion), donc tout reste atomique.
 * <p>
 * <b>Pas de « INSERT puis rattraper l'erreur de doublon »</b> dans une même transaction : sur PostgreSQL,
 * une violation de contrainte <em>invalide toute la transaction</em> (« current transaction is aborted ») ;
 * H2 laisse continuer. On lit d'abord. Deux webhooks identiques simultanés : le second échoue sur la clé
 * primaire, reçoit un 409 et sera relancé par l'opérateur, qui trouvera alors la ligne.
 */
@Component
public class WebhookInbox {

    /** Une notification en attente dont la référence correspond désormais à un paiement. */
    public record Prete(ProviderCode provider, String providerReference, PaymentStatus status,
                        Instant receivedAt, UUID paymentId) {
    }

    private final JdbcTemplate jdbc;

    public WebhookInbox(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<PaymentStatus> statutEnAttente(ProviderCode provider, String reference) {
        return jdbc.query("SELECT status FROM webhook_inbox WHERE provider = ? AND provider_reference = ?",
                        (rs, i) -> PaymentStatus.valueOf(rs.getString(1)), provider.name(), reference)
                .stream().findFirst();
    }

    public void ajouter(ProviderCode provider, String reference, PaymentStatus status, Instant recu) {
        jdbc.update("INSERT INTO webhook_inbox (provider, provider_reference, status, received_at) VALUES (?, ?, ?, ?)",
                provider.name(), reference, status.name(), Timestamp.from(recu));
    }

    /** Notifications dont la référence est apparue entre-temps, les plus anciennes d'abord. */
    public List<Prete> pretes(int limite) {
        return jdbc.query("""
                SELECT i.provider, i.provider_reference, i.status, i.received_at, p.id
                  FROM webhook_inbox i
                  JOIN payments p ON p.provider = i.provider AND p.provider_reference = i.provider_reference
                 ORDER BY i.received_at
                 LIMIT ?
                """, (rs, i) -> new Prete(
                ProviderCode.valueOf(rs.getString(1)), rs.getString(2), PaymentStatus.valueOf(rs.getString(3)),
                rs.getTimestamp(4).toInstant(), rs.getObject(5, UUID.class)), limite);
    }

    /**
     * Retire une notification. Renvoie {@code false} si elle n'y est plus : une autre instance l'a traitée.
     * C'est ce {@code DELETE} conditionnel qui arbitre entre deux réconciliations simultanées.
     */
    public boolean retirer(ProviderCode provider, String reference) {
        return jdbc.update("DELETE FROM webhook_inbox WHERE provider = ? AND provider_reference = ?",
                provider.name(), reference) == 1;
    }

    public long taille() {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM webhook_inbox", Long.class);
        return n == null ? 0 : n;
    }

    public Optional<Instant> plusAncienne() {
        Timestamp t = jdbc.queryForObject("SELECT MIN(received_at) FROM webhook_inbox", Timestamp.class);
        return Optional.ofNullable(t).map(Timestamp::toInstant);
    }
}
