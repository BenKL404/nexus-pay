package tg.nexuspay.api;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tg.nexuspay.provider.ProviderCode;

/**
 * Vérifie {@link PhoneMatchesProvider}.
 * <p>
 * <b>Une seule responsabilité.</b> Si l'opérateur manque ou si le numéro est mal formé, ce validateur
 * répond « valide » : {@code @NotNull} et {@code @Pattern} sur les champs s'en chargent déjà. Répondre
 * « invalide » produirait un second message pour la même faute.
 * <p>
 * <b>Rattacher l'erreur au bon champ.</b> Une contrainte de classe produit par défaut une erreur sur
 * l'objet entier, sans nom de champ. On désactive ce message par défaut et on en construit un attaché à
 * {@code payerPhone}, pour que le client voie « payerPhone … » comme pour les autres erreurs.
 * <p>
 * <b>Données personnelles.</b> Le message cite les préfixes autorisés, jamais le numéro reçu (pas de
 * {@code ${validatedValue}}) : les messages de validation peuvent finir dans les journaux.
 * <p>
 * Le validateur est sans état : Bean Validation peut en réutiliser une instance entre threads.
 */
public class PhoneMatchesProviderValidator implements ConstraintValidator<PhoneMatchesProvider, CreatePaymentRequest> {

    private static final Pattern NUMERO_TOGOLAIS = Pattern.compile("^\\+228([0-9]{8})$");

    @Override
    public boolean isValid(CreatePaymentRequest requete, ConstraintValidatorContext contexte) {
        if (requete == null || requete.provider() == null || requete.payerPhone() == null) {
            return true;
        }
        Matcher m = NUMERO_TOGOLAIS.matcher(requete.payerPhone());
        if (!m.matches()) {
            return true;
        }
        ProviderCode operateur = requete.provider();
        if (operateur.possedeLeNumero(m.group(1))) {
            return true;
        }

        contexte.disableDefaultConstraintViolation();
        contexte.buildConstraintViolationWithTemplate(
                        "n'appartient pas au réseau " + operateur + " (préfixes acceptés : "
                                + String.join(", ", operateur.prefixes()) + ")")
                .addPropertyNode("payerPhone")
                .addConstraintViolation();
        return false;
    }
}
