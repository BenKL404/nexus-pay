package tg.nexuspay.common;

import java.util.Objects;

/**
 * Erreur métier attendue (règle violée).
 * <p>
 * L'exception ne fait que transporter une {@link BusinessError} jusqu'au gestionnaire d'erreurs HTTP.
 * Elle ne porte plus de code en {@code String} : le code et le statut HTTP sont déduits du
 * <em>type</em> de l'erreur, à un seul endroit ({@code ApiExceptionHandler}).
 */
public class BusinessException extends RuntimeException {

    // transient : une exception est Serializable, un record ne l'est pas par défaut.
    // Sans ce mot-clé, le compilateur signale un champ non sérialisable dans une classe sérialisable.
    private final transient BusinessError error;

    public BusinessException(BusinessError error) {
        super(Objects.requireNonNull(error).message());
        this.error = error;
    }

    public BusinessError error() {
        return error;
    }
}
