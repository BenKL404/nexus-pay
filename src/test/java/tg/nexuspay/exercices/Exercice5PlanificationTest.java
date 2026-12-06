package tg.nexuspay.exercices;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import tg.nexuspay.api.CreatePaymentRequest;
import tg.nexuspay.payment.PaymentRepository;
import tg.nexuspay.payment.PaymentService;
import tg.nexuspay.provider.ProviderCode;

/**
 * Les autres tests désactivent la tâche de fond et appellent le dispatcher eux-mêmes. Celui-ci
 * l'active, comme en production, et vérifie qu'un paiement reçoit sa référence sans que personne
 * n'appelle le dispatcher : il prouve que {@code @EnableScheduling}, la condition
 * {@code scheduling-enabled} et la lecture de {@code poll-interval} sont bien câblés.
 * <p>
 * {@code @DirtiesContext} : Spring garde les contextes de test en cache d'une classe à l'autre. Sans
 * fermeture, ce planificateur continuerait de tourner pendant les tests suivants et traiterait leurs
 * tâches dans leur dos, avec ses propres beans — leurs espions ne verraient jamais les appels.
 */
@SpringBootTest(properties = {
        "nexuspay.outbox.scheduling-enabled=true",
        "nexuspay.outbox.poll-interval=PT0.1S"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class Exercice5PlanificationTest {

    @Autowired
    PaymentService paymentService;

    @Autowired
    PaymentRepository payments;

    @Test
    void laTacheDeFondInitieLePaiementSansIntervention() throws Exception {
        UUID id = paymentService.create(tg.nexuspay.MarchandsDeTest.A, UUID.randomUUID().toString(), new CreatePaymentRequest(
                5000L, ProviderCode.FLOOZ, "+22896123456", "PLANIF-" + UUID.randomUUID()))
                .payment().getId();

        // Attente active bornée : un test asynchrone ne doit jamais attendre indéfiniment.
        long limite = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        String reference = null;
        while (reference == null && System.nanoTime() < limite) {
            Thread.sleep(50);
            reference = payments.findById(id).orElseThrow().getProviderReference();
        }

        assertThat(reference).as("référence posée par la tâche de fond en moins de 5 s").startsWith("FZ-");
    }
}
