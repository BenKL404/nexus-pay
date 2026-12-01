package tg.nexuspay.provider;

/**
 * Échec d'un appel à l'opérateur, classé selon ce qu'il faut en faire.
 * <p>
 * C'est la décision la plus importante d'un client de paiement : <b>réessayer ou non</b>.
 * <ul>
 *   <li>{@link Transient} : l'opérateur n'a pas pu traiter la demande <em>pour l'instant</em> (délai
 *       dépassé, connexion refusée, erreur 5xx, 429…). L'outbox réessaiera plus tard.</li>
 *   <li>{@link Rejected} : l'opérateur a <em>examiné</em> la demande et l'a refusée (400, 422…).
 *       Réessayer la même demande donnera le même refus : l'outbox abandonne tout de suite et le
 *       paiement passe en FAILED.</li>
 * </ul>
 * Un délai dépassé est le cas le plus délicat : on ne sait pas si l'opérateur a reçu la demande. On
 * la classe en {@code Transient} parce que la reprise envoie le même en-tête {@code Idempotency-Key}
 * (l'id du paiement) : un opérateur qui l'honore ne débitera pas deux fois.
 * <p>
 * Classe {@code sealed} : il n'existe que ces deux catégories, et un {@code switch} sur elles peut se
 * passer de {@code default}.
 */
public abstract sealed class ProviderException extends RuntimeException
        permits ProviderException.Transient, ProviderException.Rejected {

    private final ProviderCode provider;

    private ProviderException(ProviderCode provider, String message, Throwable cause) {
        super(provider + " : " + message, cause);
        this.provider = provider;
    }

    public ProviderCode provider() {
        return provider;
    }

    /** Échec temporaire : à réessayer. */
    public static final class Transient extends ProviderException {
        public Transient(ProviderCode provider, String message, Throwable cause) {
            super(provider, message, cause);
        }
    }

    /** Refus définitif : inutile de réessayer. */
    public static final class Rejected extends ProviderException {
        public Rejected(ProviderCode provider, String message) {
            super(provider, message, null);
        }
    }
}
