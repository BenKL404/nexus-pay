package tg.nexuspay.common;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marque une donnée personnelle (Personally Identifiable Information) : elle ne doit jamais
 * apparaître en clair dans un {@code toString()}, donc jamais dans les journaux.
 * <p>
 * Utilisée par {@link PiiMasking}, qui la lit par réflexion.
 * <p>
 * <b>{@code @Retention(RUNTIME)}</b> : sans cela, l'annotation serait effacée à la compilation
 * ({@code CLASS}, la valeur par défaut, la garde dans le bytecode mais la rend invisible à la
 * réflexion) et {@code getAnnotation} renverrait {@code null}. Une annotation lue à l'exécution doit
 * toujours être {@code RUNTIME}.
 * <p>
 * <b>{@code @Target(RECORD_COMPONENT)}</b> : sur un composant de record, une annotation est
 * <em>propagée</em> par le compilateur vers les éléments générés (champ privé, accesseur, paramètre du
 * constructeur) seulement si son {@code @Target} les autorise. C'est ainsi que {@code @NotBlank} ou
 * {@code @Pattern} posés sur {@code CreatePaymentRequest} atteignent le champ que lit Bean Validation.
 * Ici, seul le composant compte : {@code PiiMasking} passe par {@link java.lang.reflect.RecordComponent}.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.RECORD_COMPONENT)
public @interface Pii {
}
