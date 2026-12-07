package tg.nexuspay.provider;

import tg.nexuspay.payment.Payment;

/**
 * Adaptateur vers un opérateur Mobile Money.
 * <p>
 * Chaque opérateur a sa propre API : on l'isole derrière cette interface pour que le reste
 * de la passerelle ne dépende d'aucun opérateur en particulier.
 */
public interface PaymentProvider {

    ProviderCode code();

    /**
     * Demande à l'opérateur d'initier le paiement (le client reçoit une demande de validation sur son téléphone).
     * <p>
     * Appelé par {@code OutboxDispatcher}, hors transaction, avec une garantie « au moins une fois » :
     * la même demande peut être envoyée deux fois (reprise après échec, redémarrage en plein appel).
     * Une implémentation réelle <b>doit</b> transmettre {@code payment.getId()} à l'opérateur comme clé
     * d'idempotence, pour que le client ne reçoive jamais deux demandes de débit.
     *
     * @return la référence de la transaction côté opérateur
     */
    String initiate(Payment payment);

    /**
     * Demande à l'opérateur de rembourser {@code refund.getAmount()} sur le paiement {@code payment} (déjà
     * {@code SUCCESS}, {@code providerReference} renseignée).
     * <p>
     * Même garantie « au moins une fois » qu'{@link #initiate} : appelé par {@code RefundDispatcher}, hors
     * transaction. Une implémentation réelle <b>doit</b> transmettre {@code refund.getId()} comme clé
     * d'idempotence, pour que le client ne soit jamais remboursé deux fois.
     *
     * @return la référence du remboursement côté opérateur
     */
    String refund(Payment payment, tg.nexuspay.refund.Refund refund);
}
