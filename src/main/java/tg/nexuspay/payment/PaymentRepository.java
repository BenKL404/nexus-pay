package tg.nexuspay.payment;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import tg.nexuspay.provider.ProviderCode;

public interface PaymentRepository extends JpaRepository<Payment, UUID> {

    Optional<Payment> findByProviderReference(String providerReference);

    /** Transmis à l'opérateur (référence connue) et toujours PENDING : en attente du client. */
    @Query("""
            select count(p) from Payment p
             where p.status = tg.nexuspay.payment.PaymentStatus.PENDING
               and p.provider = :provider
               and p.providerReference is not null
            """)
    long countAwaitingCustomer(ProviderCode provider);
}
