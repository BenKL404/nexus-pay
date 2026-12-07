package tg.nexuspay.api;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tg.nexuspay.common.NotFoundException;
import tg.nexuspay.provider.ProviderCode;
import tg.nexuspay.webhook.WebhookProperties;
import tg.nexuspay.webhook.WebhookService;
import tg.nexuspay.webhook.WebhookTooLargeException;

@RestController
@RequestMapping("/api/v1/webhooks")
public class WebhookController {

    public static final String SIGNATURE_HEADER = "X-NexusPay-Signature";

    private final WebhookService webhookService;
    private final WebhookProperties properties;

    public WebhookController(WebhookService webhookService, WebhookProperties properties) {
        this.webhookService = webhookService;
        this.properties = properties;
    }

    /**
     * Le corps est lu en octets bruts : la signature porte sur les octets exacts envoyés par l'opérateur.
     * Il est lu <b>borné</b> ({@link #lireCorps}) : cette route est ouverte à tous, et la signature ne peut
     * être vérifiée qu'une fois le corps en mémoire.
     * <p>
     * {@code 200} avec le paiement si le statut a été appliqué ; {@code 202 Accepted} si la référence n'est
     * pas encore connue et que la notification a été mise de côté. Dans les deux cas, l'opérateur n'a pas à
     * relancer.
     */
    @PostMapping("/{provider}")
    public ResponseEntity<PaymentResponse> receive(@PathVariable String provider,
                                                   @RequestHeader(value = SIGNATURE_HEADER, required = false) String signature,
                                                   HttpServletRequest request) throws IOException {
        ProviderCode code = parse(provider);
        byte[] rawBody = lireCorps(request);
        return switch (webhookService.handle(code, rawBody, signature)) {
            case WebhookService.Resultat.Applique a -> ResponseEntity.ok(PaymentResponse.from(a.payment()));
            case WebhookService.Resultat.MiseDeCote m -> ResponseEntity.accepted().build();
        };
    }

    /**
     * Lit au plus {@code max-body-size} octets, à l'identique. Un {@code Content-Length} annoncé trop grand
     * est refusé sans rien lire ; un corps sans longueur annoncée (envoi par morceaux) est coupé dès le
     * premier octet de trop. Ne pas revenir à {@code @RequestBody byte[]}, qui lit tout le corps.
     */
    private byte[] lireCorps(HttpServletRequest request) throws IOException {
        int max = properties.maxBodyBytes();
        if (request.getContentLengthLong() > max) {
            throw new WebhookTooLargeException(max);
        }
        try (InputStream in = request.getInputStream()) {
            byte[] corps = in.readNBytes(max + 1);
            if (corps.length > max) {
                throw new WebhookTooLargeException(max);
            }
            return corps;
        }
    }

    private ProviderCode parse(String provider) {
        try {
            return ProviderCode.valueOf(provider.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new NotFoundException("Opérateur inconnu : " + provider);
        }
    }
}
