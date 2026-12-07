package tg.nexuspay.payment;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import tg.nexuspay.provider.ProviderCode;

public interface PaymentRepository extends JpaRepository<Payment, UUID> {

    /**
     * Paiement verrouillé jusqu'à la fin de la transaction ({@code SELECT … FOR UPDATE}). Sert à sérialiser les
     * demandes de remboursement d'un même paiement : sans verrou, deux demandes simultanées liraient le même
     * montant engagé et pourraient ensemble dépasser le montant du paiement.
     */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p where p.id = :id")
    Optional<Payment> findLockedById(UUID id);

    Optional<Payment> findByProviderReference(String providerReference);

    /** Paiements transmis à cet opérateur (référence connue) et créés dans [{@code debut}, {@code fin}) : rapprochement. */
    @Query("""
            select p from Payment p
             where p.provider = :provider
               and p.providerReference is not null
               and p.createdAt >= :debut and p.createdAt < :fin
            """)
    java.util.List<Payment> findTransmisEntre(ProviderCode provider, java.time.Instant debut, java.time.Instant fin);

    /** Paiements d'un marchand portant sa référence de commande, du plus récent au plus ancien (index {@code V8}). */
    java.util.List<Payment> findByMerchantIdAndMerchantReferenceOrderByCreatedAtDesc(
            UUID merchantId, String merchantReference, org.springframework.data.domain.Limit limit);

    /** Transmis à l'opérateur (référence connue) et toujours PENDING : en attente du client. */
    @Query("""
            select count(p) from Payment p
             where p.status = tg.nexuspay.payment.PaymentStatus.PENDING
               and p.provider = :provider
               and p.providerReference is not null
            """)
    long countAwaitingCustomer(ProviderCode provider);

    /**
     * Paiements à expirer : toujours PENDING, <b>déjà transmis à l'opérateur</b> (référence connue), créés
     * avant {@code limite}. Un paiement sans référence est encore entre les mains de l'outbox : l'expirer
     * risquerait qu'il soit envoyé au client <em>après</em> son expiration.
     */
    @Query("""
            select p.id from Payment p
             where p.status = tg.nexuspay.payment.PaymentStatus.PENDING
               and p.providerReference is not null
               and p.createdAt < :limite
             order by p.createdAt
            """)
    java.util.List<java.util.UUID> findExpirable(java.time.Instant limite, org.springframework.data.domain.Limit limit);
}
