package tg.nexuspay.api;

import java.util.Locale;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tg.nexuspay.common.NotFoundException;
import tg.nexuspay.provider.ProviderCode;
import tg.nexuspay.webhook.WebhookService;

@RestController
@RequestMapping("/api/v1/webhooks")
public class WebhookController {

    public static final String SIGNATURE_HEADER = "X-NexusPay-Signature";

    private final WebhookService webhookService;

    public WebhookController(WebhookService webhookService) {
        this.webhookService = webhookService;
    }

    /**
     * Le corps est lu en octets bruts : la signature porte sur les octets exacts envoyés par l'opérateur.
     * <p>
     * {@code 200} avec le paiement si le statut a été appliqué ; {@code 202 Accepted} si la référence n'est
     * pas encore connue et que la notification a été mise de côté. Dans les deux cas, l'opérateur n'a pas à
     * relancer.
     */
    @PostMapping("/{provider}")
    public ResponseEntity<PaymentResponse> receive(@PathVariable String provider,
                                                   @RequestHeader(value = SIGNATURE_HEADER, required = false) String signature,
                                                   @RequestBody byte[] rawBody) {
        return switch (webhookService.handle(parse(provider), rawBody, signature)) {
            case WebhookService.Resultat.Applique a -> ResponseEntity.ok(PaymentResponse.from(a.payment()));
            case WebhookService.Resultat.MiseDeCote m -> ResponseEntity.accepted().build();
        };
    }

    private ProviderCode parse(String provider) {
        try {
            return ProviderCode.valueOf(provider.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new NotFoundException("Opérateur inconnu : " + provider);
        }
    }
}
