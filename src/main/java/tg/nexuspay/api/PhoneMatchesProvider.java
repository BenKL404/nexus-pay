package tg.nexuspay.api;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Le numéro du payeur doit appartenir au réseau de l'opérateur choisi.
 * <p>
 * <b>Contrainte au niveau de la classe</b> ({@code @Target(TYPE)}), parce qu'elle compare deux champs :
 * une annotation posée sur {@code payerPhone} ne verrait pas {@code provider}.
 * <p>
 * Bean Validation impose trois attributs à toute contrainte, même inutilisés ici : {@code message}
 * (texte par défaut), {@code groups} (valider par étapes) et {@code payload} (métadonnées libres).
 * Sans eux, l'annotation est refusée à l'exécution, pas à la compilation.
 */
@Documented
@Constraint(validatedBy = PhoneMatchesProviderValidator.class)
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
public @interface PhoneMatchesProvider {

    String message() default "n'appartient pas au réseau de l'opérateur choisi";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
