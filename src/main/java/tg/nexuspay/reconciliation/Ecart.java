package tg.nexuspay.reconciliation;

import java.util.UUID;
import tg.nexuspay.payment.PaymentStatus;

/**
 * Un écart entre nos paiements et le relevé d'un opérateur. Les champs sans objet pour un type valent {@code null}.
 *
 * @param paymentId notre paiement, {@code null} pour {@link Type#ABSENT_CHEZ_NOUS}
 */
public record Ecart(Type type, String providerReference, UUID paymentId, PaymentStatus notreStatut,
                    PaymentStatus leurStatut, Long notreMontant, Long leurMontant) {

    public enum Type {
        /** Opération au relevé sans paiement à cette référence : notification perdue, ou erreur de l'opérateur. */
        ABSENT_CHEZ_NOUS,
        /** Paiement transmis absent des relevés du jour et du lendemain : demande perdue chez l'opérateur. */
        ABSENT_CHEZ_OPERATEUR,
        /** Statuts différents, par exemple client débité mais paiement FAILED (validation après expiration). */
        STATUT_DIFFERENT,
        MONTANT_DIFFERENT,
        /** Même référence plusieurs fois au relevé : double débit possible. */
        DOUBLON_RELEVE
    }
}
