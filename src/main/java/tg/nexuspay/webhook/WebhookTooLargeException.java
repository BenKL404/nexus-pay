package tg.nexuspay.webhook;

/**
 * Corps de webhook plus grand que {@code nexuspay.webhooks.max-body-size} : refusé avant toute lecture
 * complète et avant le calcul de la signature, pour qu'un appelant non authentifié ne puisse pas faire
 * charger en mémoire un corps arbitrairement grand.
 */
public class WebhookTooLargeException extends RuntimeException {

    public WebhookTooLargeException(long limite) {
        super("Corps du webhook trop volumineux : " + limite + " octets au plus.");
    }
}
