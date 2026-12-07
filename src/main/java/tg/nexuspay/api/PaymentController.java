package tg.nexuspay.api;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tg.nexuspay.audit.AuditEvent;
import tg.nexuspay.audit.AuditEventRepository;
import tg.nexuspay.payment.PaymentMetrics;
import tg.nexuspay.payment.PaymentService;
import tg.nexuspay.security.MerchantPrincipal;

@RestController
@RequestMapping("/api/v1/payments")
public class PaymentController {

    public static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    public static final String REPLAYED_HEADER = "Idempotent-Replayed";

    private final PaymentService paymentService;
    private final AuditEventRepository auditEvents;
    private final MeterRegistry metrics;
    private final PaymentMetrics paymentMetrics;

    public PaymentController(PaymentService paymentService, AuditEventRepository auditEvents, MeterRegistry metrics,
                             PaymentMetrics paymentMetrics) {
        this.paymentService = paymentService;
        this.auditEvents = auditEvents;
        this.metrics = metrics;
        this.paymentMetrics = paymentMetrics;
    }

    /**
     * 201 à la création, 200 avec l'en-tête Idempotent-Replayed quand la même requête est rejouée.
     */
    @PostMapping
    public ResponseEntity<PaymentResponse> create(
            @AuthenticationPrincipal MerchantPrincipal marchand,
            @RequestHeader(IDEMPOTENCY_KEY) @NotBlank @Size(max = 100) String idempotencyKey,
            @Valid @RequestBody CreatePaymentRequest request) {
        PaymentService.CreateResult result = paymentService.create(marchand.merchantId(), idempotencyKey, request);
        PaymentResponse body = PaymentResponse.from(result.payment());
        if (result.replayed()) {
            return ResponseEntity.ok().header(REPLAYED_HEADER, "true").body(body);
        }
        // Compté ici et non dans PaymentService : quand create() rend la main, la transaction est
        // validée. Compter à l'intérieur compterait aussi les créations ensuite annulées par un rollback.
        // Un rejeu n'est pas une création et n'est pas compté.
        // Nom : « nexuspay.payments », publié « nexuspay_payments_total ». Ne pas l'appeler
        // « nexuspay.payments.created » : Prometheus réserve le suffixe _created (date de création de
        // chaque compteur) et Micrometer le retire du nom — vérifié, on obtenait le même nom publié, mais
        // un code qui annonce un nom qui n'existe pas trompe le lecteur.
        Counter.builder("nexuspay.payments")
                .description("Paiements créés (hors rejeux idempotents)")
                .tag("provider", body.provider().name())
                .register(metrics)
                .increment();
        paymentMetrics.cree(body.provider(), body.amount());
        return ResponseEntity.created(URI.create("/api/v1/payments/" + body.id())).body(body);
    }

    /**
     * Recherche par référence de commande, pour retrouver un paiement dont on a perdu l'{@code id}. Toujours
     * une liste (vide si rien ne correspond), limitée aux paiements du marchand authentifié.
     */
    @GetMapping
    public List<PaymentResponse> search(
            @AuthenticationPrincipal MerchantPrincipal marchand,
            @RequestParam
            @NotBlank(message = "ne doit pas être vide")
            @Size(max = 64, message = "ne doit pas dépasser 64 caractères") String merchantReference) {
        return paymentService.findByMerchantReference(marchand.merchantId(), merchantReference).stream()
                .map(PaymentResponse::from)
                .toList();
    }

    @GetMapping("/{id}")
    public PaymentResponse get(@AuthenticationPrincipal MerchantPrincipal marchand, @PathVariable UUID id) {
        return PaymentResponse.from(paymentService.getForMerchant(marchand.merchantId(), id));
    }

    /**
     * Annule un paiement encore {@code PENDING} (voir {@link PaymentService#annuler}). Pas de corps ni de clé
     * d'idempotence : l'opération est idempotente par nature, la rejouer renvoie le même paiement annulé.
     */
    @PostMapping("/{id}/cancel")
    public PaymentResponse cancel(@AuthenticationPrincipal MerchantPrincipal marchand, @PathVariable UUID id) {
        return PaymentResponse.from(paymentService.annuler(marchand.merchantId(), id));
    }

    @GetMapping("/{id}/audit")
    public List<AuditEntry> audit(@AuthenticationPrincipal MerchantPrincipal marchand, @PathVariable UUID id) {
        paymentService.getForMerchant(marchand.merchantId(), id); // 404 si inexistant ou d'un autre marchand
        return auditEvents.findByPaymentIdOrderByIdAsc(id).stream().map(AuditEntry::from).toList();
    }

    public record AuditEntry(java.time.Instant occurredAt, String action, String details) {
        static AuditEntry from(AuditEvent e) {
            return new AuditEntry(e.getOccurredAt(), e.getAction(), e.getDetails());
        }
    }
}
