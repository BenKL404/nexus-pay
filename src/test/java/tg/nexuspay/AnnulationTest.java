package tg.nexuspay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import tg.nexuspay.api.CreatePaymentRequest;
import tg.nexuspay.common.Hashing;
import tg.nexuspay.outbox.OutboxDispatcher;
import tg.nexuspay.payment.LateSuccessRecorder;
import tg.nexuspay.payment.Payment;
import tg.nexuspay.payment.PaymentRepository;
import tg.nexuspay.payment.PaymentService;
import tg.nexuspay.payment.PaymentStatus;
import tg.nexuspay.provider.MockTMoneyProvider;
import tg.nexuspay.provider.ProviderCode;
import tg.nexuspay.provider.ProviderException;

/**
 * Annulation d'un paiement {@code PENDING} par le marchand ({@code POST /api/v1/payments/{id}/cancel}).
 * <p>
 * Le point délicat est l'outbox : un paiement annulé ne doit <b>jamais</b> provoquer d'appel opérateur, qu'il soit
 * annulé avant l'appel, pendant (reprise interdite), ou que sa tâche soit reprise après coup. Les {@code verify} de
 * l'espion portent sur l'id du paiement du test (base partagée).
 * <p>
 * Rejoué sur PostgreSQL par {@code AnnulationPostgresTest}.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(AuthentificationDeTest.class)
public class AnnulationTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    PaymentService paymentService;

    @Autowired
    PaymentRepository payments;

    @Autowired
    OutboxDispatcher dispatcher;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    org.springframework.transaction.support.TransactionTemplate tx;

    @MockitoSpyBean
    MockTMoneyProvider tmoney;

    private UUID creer() {
        return paymentService.create(MarchandsDeTest.A, UUID.randomUUID().toString(),
                new CreatePaymentRequest(5000L, ProviderCode.TMONEY, "+22890123456", "ANNUL")).payment().getId();
    }

    private void dispatcherTout() {
        while (!dispatcher.dispatchDue().isEmpty()) {
            // jusqu'à épuisement (base partagée)
        }
    }

    private static Payment le(UUID id) {
        return argThat(p -> p != null && id.equals(p.getId()));
    }

    private Payment paiement(UUID id) {
        return payments.findById(id).orElseThrow();
    }

    private String tache(UUID id) {
        return jdbc.queryForObject("SELECT status FROM outbox_tasks WHERE payment_id = ?", String.class, id);
    }

    private List<String> audit(UUID id, String action) {
        return jdbc.queryForList("SELECT details FROM audit_events WHERE payment_id = ? AND action = ?", String.class, id, action);
    }

    private int webhook(String reference, PaymentStatus statut) throws Exception {
        String corps = "{\"providerReference\": \"" + reference + "\", \"status\": \"" + statut + "\"}";
        return mvc.perform(post("/api/v1/webhooks/tmoney")
                        .header("X-NexusPay-Signature", Hashing.hmacSha256Hex("test-tmoney-secret", corps.getBytes(StandardCharsets.UTF_8)))
                        .contentType("application/json")
                        .content(corps))
                .andReturn().getResponse().getStatus();
    }

    @Test
    void annuleAvantLAppelOperateurQuiNEstJamaisFait() throws Exception {
        UUID id = creer();

        mvc.perform(post("/api/v1/payments/{id}/cancel", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.cancelledAt").isNotEmpty())
                .andExpect(jsonPath("$.expiredAt").isEmpty())
                .andExpect(jsonPath("$.providerReference").isEmpty());
        assertThat(tache(id)).as("close dès l'annulation : elle ne compte plus dans l'arriéré de l'outbox")
                .isEqualTo("FAILED");

        dispatcherTout();
        verify(tmoney, never()).initiate(le(id));
        assertThat(tache(id)).isEqualTo("FAILED");
        assertThat(audit(id, "PAYMENT_CANCELLED")).containsExactly("annulé par le marchand avant l'appel opérateur");
    }

    @Test
    void annulerDeuxFoisRenvoieLeMemePaiement() throws Exception {
        UUID id = creer();
        mvc.perform(post("/api/v1/payments/{id}/cancel", id)).andExpect(status().isOk());
        String seconde = mvc.perform(post("/api/v1/payments/{id}/cancel", id)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // Comparé à une relecture et non à la première réponse : celle-ci porte les nanosecondes de l'horloge,
        // la base n'en garde que les microsecondes (comme pour toute réponse qui suit une écriture).
        String relu = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/payments/{id}", id))
                .andReturn().getResponse().getContentAsString();
        assertThat(seconde).isEqualTo(relu);
        assertThat(audit(id, "PAYMENT_CANCELLED")).hasSize(1);
    }

    @Test
    void unPaiementDejaFinalNeSAnnulePas() throws Exception {
        UUID id = creer();
        dispatcherTout();
        assertThat(webhook(paiement(id).getProviderReference(), PaymentStatus.SUCCESS)).isEqualTo(200);

        mvc.perform(post("/api/v1/payments/{id}/cancel", id))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"))
                .andExpect(jsonPath("$.detail").value("Le paiement est déjà SUCCESS et ne peut plus changer."));
        assertThat(paiement(id).getStatus()).isEqualTo(PaymentStatus.SUCCESS);
    }

    @Test
    void lePaiementDUnAutreMarchandEstIntrouvable() throws Exception {
        UUID id = creer();
        mvc.perform(post("/api/v1/payments/{id}/cancel", id).header("Authorization", "Bearer " + MarchandsDeTest.CLE_B))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/payments/{id}/cancel", UUID.randomUUID())).andExpect(status().isNotFound());
        assertThat(paiement(id).getStatus()).isEqualTo(PaymentStatus.PENDING);
    }

    @Test
    void validationApresAnnulationEstTraceePourRemboursement() throws Exception {
        UUID id = creer();
        dispatcherTout();
        String reference = paiement(id).getProviderReference();
        mvc.perform(post("/api/v1/payments/{id}/cancel", id)).andExpect(status().isOk());
        assertThat(audit(id, "PAYMENT_CANCELLED").getFirst()).contains("déjà transmise");

        assertThat(webhook(reference, PaymentStatus.SUCCESS)).isEqualTo(409);
        assertThat(webhook(reference, PaymentStatus.SUCCESS)).isEqualTo(409); // renvoyé par l'opérateur

        assertThat(paiement(id).getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(audit(id, LateSuccessRecorder.ACTION_ANNULATION)).hasSize(1).first().asString()
                .contains("après annulation le");
        assertThat(audit(id, LateSuccessRecorder.ACTION)).isEmpty();
        // Le FAILED de l'opérateur confirme simplement le statut : pas d'anomalie.
        assertThat(webhook(reference, PaymentStatus.FAILED)).isEqualTo(200);
    }

    @Test
    void annuleDurantUnAppelReussiLaReferenceEstGardee() {
        UUID id = creer();
        doAnswer(appel -> {
            paymentService.annuler(MarchandsDeTest.A, id); // le marchand annule pendant que l'opérateur répond
            return appel.callRealMethod();
        }).when(tmoney).initiate(le(id));

        dispatcherTout();

        Payment p = paiement(id);
        assertThat(p.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(p.getCancelledAt()).isNotNull();
        assertThat(p.getProviderReference()).as("pour reconnaître un SUCCESS tardif").isNotNull();
        assertThat(tache(id)).isEqualTo("DONE");
        verify(tmoney, times(1)).initiate(le(id));
    }

    @Test
    void annuleDurantUnAppelEchoueAucuneReprise() {
        UUID id = creer();
        doAnswer(appel -> {
            paymentService.annuler(MarchandsDeTest.A, id);
            throw new ProviderException.Transient(ProviderCode.TMONEY, "opérateur indisponible", null);
        }).when(tmoney).initiate(le(id));

        List<OutboxDispatcher.Outcome> resultats = dispatcher.dispatchDue();
        dispatcherTout();

        assertThat(resultats).filteredOn(o -> o.paymentId().equals(id)).singleElement()
                .isInstanceOf(OutboxDispatcher.Outcome.Cancelled.class);
        assertThat(tache(id)).isEqualTo("FAILED");
        verify(tmoney, times(1)).initiate(le(id));
        assertThat(audit(id, "PAYMENT_FAILED")).as("pas de second passage en FAILED").isEmpty();
    }

    /**
     * Tâche encore réclamable alors que le paiement est déjà annulé (annulation pendant un appel dont le worker a
     * ensuite disparu, bail expiré) : la reprise ne doit pas rappeler l'opérateur. Reproduit en annulant le paiement
     * sans toucher à sa tâche.
     */
    @Test
    void repriseDUneTacheDontLePaiementEstAnnuleNAppellePasLOperateur() {
        UUID id = creer();
        tx.executeWithoutResult(s -> paiement(id).cancel(java.time.Clock.systemUTC()));
        assertThat(tache(id)).isEqualTo("PENDING");

        dispatcherTout();

        verify(tmoney, never()).initiate(le(id));
        assertThat(tache(id)).isEqualTo("FAILED");
    }
}
