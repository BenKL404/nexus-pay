package tg.nexuspay.api;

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
import org.springframework.web.bind.annotation.RestController;
import tg.nexuspay.refund.RefundService;
import tg.nexuspay.security.MerchantPrincipal;

/**
 * Remboursements d'un paiement. Sous {@code /api/v1/payments/**} : authentification par clé d'API, et le paiement
 * d'un autre marchand répond 404.
 */
@RestController
@RequestMapping("/api/v1/payments/{paymentId}/refunds")
public class RefundController {

    private final RefundService refundService;

    public RefundController(RefundService refundService) {
        this.refundService = refundService;
    }

    /** 201 à la création (remboursement {@code PENDING}), 200 avec {@code Idempotent-Replayed} pour un rejeu. */
    @PostMapping
    public ResponseEntity<RefundResponse> create(
            @AuthenticationPrincipal MerchantPrincipal marchand,
            @PathVariable UUID paymentId,
            @RequestHeader(PaymentController.IDEMPOTENCY_KEY) @NotBlank @Size(max = 100) String idempotencyKey,
            @Valid @RequestBody CreateRefundRequest request) {
        RefundService.CreateResult result = refundService.create(marchand.merchantId(), paymentId, idempotencyKey, request);
        RefundResponse body = RefundResponse.from(result.refund());
        if (result.replayed()) {
            return ResponseEntity.ok().header(PaymentController.REPLAYED_HEADER, "true").body(body);
        }
        return ResponseEntity.created(URI.create("/api/v1/payments/" + paymentId + "/refunds/" + body.id())).body(body);
    }

    @GetMapping
    public List<RefundResponse> list(@AuthenticationPrincipal MerchantPrincipal marchand, @PathVariable UUID paymentId) {
        return refundService.list(marchand.merchantId(), paymentId).stream().map(RefundResponse::from).toList();
    }

    @GetMapping("/{refundId}")
    public RefundResponse get(@AuthenticationPrincipal MerchantPrincipal marchand, @PathVariable UUID paymentId,
                              @PathVariable UUID refundId) {
        return RefundResponse.from(refundService.get(marchand.merchantId(), paymentId, refundId));
    }
}
