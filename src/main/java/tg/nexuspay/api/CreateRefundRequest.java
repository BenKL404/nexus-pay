package tg.nexuspay.api;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * Demande de remboursement. Messages de validation explicites : les messages par défaut suivent la langue de la JVM.
 *
 * @param amount montant à rembourser, en francs CFA ; au plus le montant encore remboursable du paiement
 * @param reason motif libre, facultatif, renvoyé tel quel (jamais écrit dans les journaux ni l'audit)
 */
public record CreateRefundRequest(
        @NotNull(message = "est obligatoire") @Positive(message = "doit être strictement positif") Long amount,
        @Size(max = 140, message = "ne doit pas dépasser 140 caractères") String reason) {

    /** Empreinte de la requête, pour l'idempotence : même clé et contenu différent sont refusés. */
    public String fingerprint(java.util.UUID paymentId) {
        return paymentId + "|" + amount + "|" + (reason == null ? "" : reason);
    }
}
