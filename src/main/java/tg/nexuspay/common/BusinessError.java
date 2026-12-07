package tg.nexuspay.common;

import tg.nexuspay.payment.PaymentStatus;
import tg.nexuspay.provider.ProviderCode;

/**
 * Toutes les erreurs métier possibles, sous forme d'un type <b>fermé</b>.
 * <p>
 * {@code sealed} veut dire que la liste des implémentations est connue du compilateur et ne peut pas
 * être étendue ailleurs. Comme les records sont déclarés dans ce même fichier, la clause
 * {@code permits} peut être omise : le compilateur la déduit.
 * <p>
 * C'est ce qui rend possible un {@code switch} <em>sans {@code default}</em> sur une
 * {@code BusinessError} : le compilateur vérifie que chaque cas est traité. Ajouter un record ici fait
 * échouer la compilation de chaque {@code switch} qui l'ignore — dans {@link #message()} et dans
 * {@code ApiExceptionHandler}. L'oubli devient impossible, alors qu'avec les anciens codes en
 * {@code String}, une erreur non listée tombait en silence dans un {@code default -> 422}.
 * <p>
 * Chaque record porte les données de l'erreur, typées, plutôt qu'un message déjà mis en forme : la
 * mise en forme est faite à un seul endroit, et un test peut inspecter les données.
 */
public sealed interface BusinessError {

    /** Montant nul ou négatif. */
    record InvalidAmount(long amount) implements BusinessError {
    }

    /** Clé d'idempotence déjà utilisée pour une requête au contenu différent. */
    record IdempotencyKeyReused(String key) implements BusinessError {
    }

    /** Changement de statut refusé par la machine à états de {@code Payment}. */
    record InvalidTransition(PaymentStatus from, PaymentStatus to) implements BusinessError {
    }

    /** Webhook qui contredit un statut déjà final. */
    record WebhookStatusConflict(PaymentStatus current, PaymentStatus received) implements BusinessError {
    }

    /** Corps de webhook inexploitable. */
    record InvalidWebhook(String reason) implements BusinessError {
    }

    /** Aucun adaptateur enregistré pour cet opérateur. */
    record ProviderUnavailable(ProviderCode provider) implements BusinessError {
    }

    /** Remboursement demandé pour un paiement qui n'est pas {@code SUCCESS}. */
    record RefundNotAllowed(PaymentStatus status) implements BusinessError {
    }

    /** Remboursement supérieur à ce qui reste remboursable sur le paiement. */
    record RefundAmountExceeded(long requested, long refundable) implements BusinessError {
    }

    /**
     * Message lisible, construit par un {@code switch} à motifs.
     * <p>
     * Trois notions de Java 21 sur quelques lignes :
     * <ul>
     *   <li><b>switch sur un type</b> : chaque {@code case} teste le type de {@code this} ;</li>
     *   <li><b>record pattern</b> : {@code InvalidTransition(var from, var to)} vérifie le type
     *       <em>et</em> extrait les composantes en une seule fois, sans cast ni getter ;</li>
     *   <li><b>garde {@code when}</b> : un même type peut avoir plusieurs {@code case}, choisis selon
     *       une condition. L'ordre compte : le cas gardé doit précéder le cas général, sinon le
     *       compilateur le signale comme inatteignable (« dominated »).</li>
     * </ul>
     * Pas de {@code default} : c'est voulu, voir la Javadoc de l'interface.
     */
    default String message() {
        return switch (this) {
            case InvalidAmount(long amount) ->
                    "Le montant doit être strictement positif (reçu : " + amount + ").";
            case IdempotencyKeyReused(var key) ->
                    "Cette clé d'idempotence a déjà été utilisée pour une autre requête.";
            case InvalidTransition(var from, var to) when !to.isFinal() ->
                    "Le nouveau statut doit être SUCCESS ou FAILED.";
            case InvalidTransition(var from, var to) ->
                    "Le paiement est déjà " + from + " et ne peut plus changer.";
            case WebhookStatusConflict(var current, var received) ->
                    "Le paiement est déjà " + current + ".";
            case InvalidWebhook(var reason) -> reason;
            case ProviderUnavailable(var provider) -> "Opérateur non disponible : " + provider;
            case RefundNotAllowed(var status) ->
                    "Seul un paiement SUCCESS peut être remboursé (statut actuel : " + status + ").";
            case RefundAmountExceeded(long requested, long refundable) ->
                    "Montant demandé (" + requested + ") supérieur au montant encore remboursable (" + refundable + ").";
        };
    }
}
