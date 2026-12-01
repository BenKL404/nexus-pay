package tg.nexuspay.provider;

import java.util.List;
import java.util.Set;

/**
 * Opérateurs Mobile Money pris en charge, avec les préfixes mobiles de leur réseau.
 * <p>
 * Un porte-monnaie Mobile Money est lié à la carte SIM : un numéro Moov ne peut pas payer par T-Money.
 * Les préfixes permettent donc de refuser dès la requête un numéro incompatible avec l'opérateur
 * choisi, au lieu de laisser l'opérateur le rejeter plus tard.
 * <p>
 * <b>Source</b> : Wikipédia et Agence Ecofin, transmis par l'utilisateur le 2026-12-01.
 * <p>
 * <b>Pas de portabilité des numéros au Togo</b> (précisé par l'utilisateur le 2026-12-01) : un abonné
 * qui change d'opérateur change aussi de numéro. Le préfixe désigne donc toujours l'opérateur, et c'est ce
 * qui rend la règle de {@code PhoneMatchesProvider} sûre. Si la portabilité était introduite un jour, cette
 * règle refuserait des paiements légitimes : la retirer de {@code CreatePaymentRequest} suffirait.
 */
public enum ProviderCode {

    /** T-Money, porte-monnaie de Yas Togo (anciennement Togocom / Togocel). */
    TMONEY("70", "71", "72", "73", "90", "91", "92", "93"),

    /** Flooz, porte-monnaie de Moov Africa Togo. */
    FLOOZ("78", "79", "96", "97", "98", "99");

    private final Set<String> prefixes;

    /**
     * Le constructeur d'un enum est appelé une fois par constante, au chargement de la classe. Ajouter
     * un opérateur sans préfixes ne compile pas : le compilateur réclame les arguments.
     */
    ProviderCode(String... prefixes) {
        this.prefixes = Set.of(prefixes); // immuable, et lève une exception sur un doublon
    }

    /**
     * @param numeroNational les 8 chiffres qui suivent {@code +228}
     */
    public boolean possedeLeNumero(String numeroNational) {
        return numeroNational.length() >= 2 && prefixes.contains(numeroNational.substring(0, 2));
    }

    /** Préfixes triés, pour les messages d'erreur. */
    public List<String> prefixes() {
        return prefixes.stream().sorted().toList();
    }
}
