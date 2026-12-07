package tg.nexuspay.merchant;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface MerchantApiKeyRepository extends JpaRepository<MerchantApiKey, Long> {

    /** Marchand <b>actif</b> possédant une clé de cette empreinte, encore valide à {@code maintenant}. */
    @Query("""
            select m from MerchantApiKey k, Merchant m
             where m.id = k.merchantId
               and k.keyHash = :keyHash
               and m.active = true
               and (k.expiresAt is null or k.expiresAt > :maintenant)
            """)
    Optional<Merchant> marchandActifPourCle(String keyHash, Instant maintenant);

    /** Clés encore valides à {@code maintenant}, les plus anciennes d'abord. */
    @Query("""
            select k from MerchantApiKey k
             where k.merchantId = :merchantId
               and (k.expiresAt is null or k.expiresAt > :maintenant)
             order by k.createdAt, k.id
            """)
    List<MerchantApiKey> clesValides(UUID merchantId, Instant maintenant);

    /**
     * Fixe la fin de validité des clés du marchand à {@code fin} au plus tard : une clé qui expirait plus tôt
     * garde sa date. Une rotation ne peut donc jamais prolonger une ancienne clé.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update MerchantApiKey k set k.expiresAt = :fin
             where k.merchantId = :merchantId
               and (k.expiresAt is null or k.expiresAt > :fin)
            """)
    int expirerAuPlusTard(UUID merchantId, Instant fin);
}
