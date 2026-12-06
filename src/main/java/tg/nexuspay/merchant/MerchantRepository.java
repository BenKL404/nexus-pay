package tg.nexuspay.merchant;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface MerchantRepository extends JpaRepository<Merchant, UUID> {

    /** Marchand actif dont la clé d'API a cette empreinte. Un marchand désactivé n'est jamais renvoyé. */
    Optional<Merchant> findByApiKeyHashAndActiveTrue(String apiKeyHash);
}
