package tg.nexuspay.notification;

import tg.nexuspay.merchant.UrlNotificationPolicy;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.stereotype.Component;
import tg.nexuspay.common.Hashing;

/**
 * Envoie une notification à l'URL d'un marchand, signée avec son secret.
 * <p>
 * <b>Signature</b> : {@code X-NexusPay-Signature: v1=<hex HMAC-SHA256(secret, horodatage + "." + corps)>}. Pendant
 * le renouvellement d'un secret, une signature par secret, séparées par des virgules, la plus récente d'abord :
 * {@code v1=<nouveau>,v1=<ancien>}. Le marchand accepte la notification si <em>l'une</em> d'elles correspond.
 * L'horodatage ({@code X-NexusPay-Timestamp}, secondes Unix) est inclus dans ce qui est signé : une
 * notification interceptée ne peut pas être rejouée des heures plus tard, le marchand refusant un
 * horodatage trop ancien. Il ne peut pas non plus être modifié sans invalider la signature.
 * <p>
 * <b>Délai</b> : même technique que {@code HttpPaymentProvider}, et pour la même raison mesurée au
 * chantier 6 : {@code sendAsync(...).get(deadline)} puis {@code cancel(true)}.
 * <p>
 * <b>Redirections non suivies</b> : une notification signée ne doit pas partir vers une autre adresse que
 * celle enregistrée. C'est aussi ce qui empêche une redirection de contourner {@link UrlNotificationPolicy}.
 * <p>
 * <b>Destination vérifiée avant chaque envoi</b> ({@link UrlNotificationPolicy#verifierAvantEnvoi}) : https et
 * adresses publiques seulement, sinon échec sans aucune connexion.
 */
@Component
public class NotificationSender {

    /** Échec d'un envoi. Le message ne contient jamais la réponse du marchand. */
    public static class EchecEnvoi extends RuntimeException {
        public EchecEnvoi(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private final HttpClient client;
    private final NotificationProperties properties;
    private final Clock clock;
    private final UrlNotificationPolicy urls;

    public NotificationSender(NotificationProperties properties, Clock clock, UrlNotificationPolicy urls) {
        this.urls = urls;
        this.properties = properties;
        this.clock = clock;
        this.client = HttpClient.newBuilder()
                // HTTP/1.1 imposé : par défaut, sur une URL http://, le client Java propose de passer en
                // HTTP/2 (en-têtes Upgrade: h2c, HTTP2-Settings — constaté en capturant une vraie notification).
                // Certains serveurs et proxys gèrent mal cette proposition ; pour des serveurs marchands
                // inconnus, la compatibilité prime sur le gain de HTTP/2.
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(properties.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /** Signature telle que le marchand doit la recalculer. Publique pour que les tests la vérifient. */
    public static String signature(String secret, long horodatage, String corps) {
        return "v1=" + Hashing.hmacSha256Hex(secret, (horodatage + "." + corps).getBytes(StandardCharsets.UTF_8));
    }

    /** Valeur de l'en-tête : une signature par secret, dans l'ordre donné, séparées par des virgules. */
    public static String signatures(java.util.List<String> secrets, long horodatage, String corps) {
        return String.join(",", secrets.stream().map(s -> signature(s, horodatage, corps)).toList());
    }

    public void envoyer(MerchantNotification notification, String url, java.util.List<String> secrets) {
        try {
            urls.verifierAvantEnvoi(url);
        } catch (UrlNotificationPolicy.UrlRefusee e) {
            throw new EchecEnvoi("destination refusée : " + e.getMessage(), null);
        }
        long horodatage = clock.instant().getEpochSecond();
        HttpRequest requete = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .header("User-Agent", "NexusPay-Notifications/1")
                .header("X-NexusPay-Event-Id", notification.getId().toString())
                .header("X-NexusPay-Event-Type", notification.getEventType())
                // Même valeur que l'identifiant d'événement : un marchand qui gère déjà l'idempotence par cet
                // en-tête standard n'a rien de plus à faire.
                .header("Idempotency-Key", notification.getId().toString())
                .header("X-NexusPay-Timestamp", Long.toString(horodatage))
                .header("X-NexusPay-Signature", signatures(secrets, horodatage, notification.getPayload()))
                .POST(HttpRequest.BodyPublishers.ofString(notification.getPayload(), StandardCharsets.UTF_8))
                .build();

        CompletableFuture<HttpResponse<Void>> futur = client.sendAsync(requete, HttpResponse.BodyHandlers.discarding());
        HttpResponse<Void> reponse;
        try {
            reponse = futur.get(properties.deadline().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            futur.cancel(true);
            throw new EchecEnvoi("délai de " + properties.deadline() + " dépassé", e);
        } catch (InterruptedException e) {
            futur.cancel(true);
            Thread.currentThread().interrupt();
            throw new EchecEnvoi("envoi interrompu", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            throw new EchecEnvoi(cause instanceof IOException ? cause.getClass().getSimpleName() : String.valueOf(cause), cause);
        }
        if (reponse.statusCode() < 200 || reponse.statusCode() >= 300) {
            throw new EchecEnvoi("HTTP " + reponse.statusCode(), null);
        }
    }
}
