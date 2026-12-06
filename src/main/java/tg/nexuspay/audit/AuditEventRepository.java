package tg.nexuspay.audit;

import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AuditEventRepository extends JpaRepository<AuditEvent, Long> {

    List<AuditEvent> findByPaymentIdOrderByIdAsc(UUID paymentId);

    boolean existsByPaymentIdAndAction(UUID paymentId, String action);
}
