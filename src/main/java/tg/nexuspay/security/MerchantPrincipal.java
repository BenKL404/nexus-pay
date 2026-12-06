package tg.nexuspay.security;

import java.util.UUID;

/**
 * Le marchand authentifié pour la requête en cours. Récupéré dans un contrôleur par
 * {@code @AuthenticationPrincipal MerchantPrincipal marchand}.
 */
public record MerchantPrincipal(UUID merchantId, String name) {
}
