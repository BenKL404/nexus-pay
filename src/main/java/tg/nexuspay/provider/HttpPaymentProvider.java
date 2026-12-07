package tg.nexuspay.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import tg.nexuspay.payment.Payment;

/**
 * Client HTTP générique vers un opérateur Mobile Money.
 * <p>
 * <b>Le format des messages est provisoire.</b> La documentation des API T-Money et Flooz n'est pas
 * encore disponible. Ce client parle un contrat minimal défini ici —
 * {@code POST {baseUrl}/payments}, réponse {@code {"reference": "..."}} — et testé contre un faux
 * serveur. Quand l'accès sandbox arrivera, seuls {@link #corps} et {@link #reference} devraient
 * changer ; les timeouts, l'annulation et le classement des erreurs restent valables.
 * <p>
 * <b>Un délai global, et pas {@link HttpRequest.Builder#timeout}.</b> Vérifié sur le JDK 21 du projet :
 * <ul>
 *   <li>{@code HttpRequest.timeout} se déclenche sur un <em>silence</em> trop long, mais ne borne pas
 *       la durée totale : un serveur qui envoie un octet toutes les 100 ms a tenu une requête 4,1 s
 *       malgré un timeout de 1 s ;</li>
 *   <li>{@code sendAsync(...).get(deadline)} borne tout l'échange. À son expiration,
 *       {@code cancel(true)} est indispensable : sans lui, l'échange continue en arrière-plan jusqu'au
 *       bout (40 octets reçus sur 40) ; avec lui, le serveur constate la coupure (11 sur 40) ;</li>
 *   <li>une première version gardait aussi {@code HttpRequest.timeout(deadline)}. Retiré : avec la
 *       même valeur, le délai global se déclenche toujours en même temps ou avant, et les 21 tests du
 *       client passent sans lui. Il ne servirait qu'avec une valeur plus courte, pour repérer plus vite
 *       une connexion morte — besoin qu'on n'a pas.</li>
 * </ul>
 * <p>
 * Le thread qui attend dans {@code get()} est un thread virtuel du dispatcher : bloquer ne coûte
 * presque rien. C'est pourquoi le reste du code reste synchrone, sans chaînes de {@code thenApply}.
 * <p>
 * <b>Un seul {@link HttpClient} par opérateur</b>, partagé par tous les appels : il est sûr entre
 * threads et réutilise ses connexions. En créer un par requête ouvrirait à chaque fois de nouvelles
 * connexions et de nouveaux threads internes.
 * <p>
 * <b>Données personnelles.</b> Les messages d'erreur ne contiennent jamais le corps de la réponse :
 * un opérateur peut y recopier le numéro du payeur, et ces messages finissent dans les journaux, la
 * table d'outbox et l'audit.
 */
public class HttpPaymentProvider implements PaymentProvider {

    private final ProviderCode code;
    private final URI endpoint;
    private final URI endpointRemboursements;
    private final Duration deadline;
    private final HttpClient client;
    private final ObjectMapper json;

    public HttpPaymentProvider(ProviderCode code, URI baseUrl, Duration connectTimeout, Duration deadline,
                               ObjectMapper json) {
        this.code = code;
        this.endpoint = URI.create(baseUrl.toString().replaceAll("/+$", "") + "/payments");
        this.endpointRemboursements = URI.create(baseUrl.toString().replaceAll("/+$", "") + "/refunds");
        this.deadline = deadline;
        this.json = json;
        this.client = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER) // un POST de paiement ne se redirige pas en silence
                .build();
    }

    @Override
    public ProviderCode code() {
        return code;
    }

    @Override
    public String initiate(Payment payment) {
        // La même clé à chaque reprise de l'outbox : l'opérateur peut dédoublonner.
        return appeler(endpoint, payment.getId().toString(), corps(payment));
    }

    /**
     * Même format provisoire que l'initiation : {@code POST {base-url}/refunds}, réponse {@code {"reference": …}},
     * mêmes délais et même classement des erreurs. Clé d'idempotence : l'id du remboursement.
     */
    @Override
    public String refund(Payment payment, tg.nexuspay.refund.Refund refund) {
        Map<String, Object> champs = new LinkedHashMap<>();
        champs.put("refundId", refund.getId().toString());
        champs.put("paymentId", payment.getId().toString());
        champs.put("providerReference", payment.getProviderReference());
        champs.put("amount", refund.getAmount());
        champs.put("currency", payment.getCurrency());
        return appeler(endpointRemboursements, refund.getId().toString(), json(champs));
    }

    private String appeler(URI cible, String cleIdempotence, String corps) {
        HttpRequest requete = HttpRequest.newBuilder(cible)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("Idempotency-Key", cleIdempotence)
                .POST(HttpRequest.BodyPublishers.ofString(corps))
                .build();

        HttpResponse<String> reponse = envoyer(requete);
        int statut = reponse.statusCode();

        if (statut >= 200 && statut < 300) {
            return reference(reponse.body());
        }
        if (statut == 408 || statut == 429 || statut >= 500 || statut == 401 || statut == 403) {
            // 401/403 : identifiants refusés. Problème de configuration chez nous, pas du paiement :
            // abandonner le paiement serait une erreur, on réessaie le temps que l'exploitation corrige.
            throw new ProviderException.Transient(code, "HTTP " + statut, null);
        }
        // Autres 4xx, et 3xx (redirections non suivies) : la demande elle-même est refusée.
        throw new ProviderException.Rejected(code, "HTTP " + statut);
    }

    /** Envoie la requête sous un délai global, et annule l'échange s'il est dépassé. */
    private HttpResponse<String> envoyer(HttpRequest requete) {
        CompletableFuture<HttpResponse<String>> futur =
                client.sendAsync(requete, HttpResponse.BodyHandlers.ofString());
        try {
            return futur.get(deadline.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            futur.cancel(true);
            throw new ProviderException.Transient(code, "délai global de " + deadline + " dépassé", e);
        } catch (InterruptedException e) {
            futur.cancel(true);
            Thread.currentThread().interrupt();
            throw new ProviderException.Transient(code, "appel interrompu", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            // HttpTimeoutException (silence), ConnectException, connexion coupée : tous des IOException.
            if (cause instanceof IOException) {
                throw new ProviderException.Transient(code, cause.getClass().getSimpleName(), cause);
            }
            throw new ProviderException.Transient(code, "erreur inattendue : " + cause, cause);
        }
    }

    private String corps(Payment payment) {
        Map<String, Object> champs = new LinkedHashMap<>();
        champs.put("paymentId", payment.getId().toString());
        champs.put("amount", payment.getAmount());
        champs.put("currency", payment.getCurrency());
        champs.put("payerPhone", payment.getPayerPhone());
        champs.put("merchantReference", payment.getMerchantReference());
        return json(champs);
    }

    private String json(Map<String, Object> champs) {
        try {
            return json.writeValueAsString(champs);
        } catch (IOException e) {
            throw new IllegalStateException("Sérialisation impossible", e);
        }
    }

    /**
     * Lit la référence dans une réponse 2xx. Absente ou illisible : {@code Transient}, car l'opérateur a
     * peut-être accepté. La reprise, avec la même clé d'idempotence, permettra de la récupérer.
     */
    private String reference(String corps) {
        try {
            JsonNode noeud = json.readTree(corps);
            JsonNode reference = noeud == null ? null : noeud.get("reference");
            if (reference == null || !reference.isTextual() || reference.asText().isBlank()) {
                throw new ProviderException.Transient(code, "réponse 2xx sans référence", null);
            }
            return reference.asText();
        } catch (IOException e) {
            throw new ProviderException.Transient(code, "réponse 2xx illisible", e);
        }
    }
}
