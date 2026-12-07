package tg.nexuspay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.MeterRegistry;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.convention.TestBean;
import tg.nexuspay.exercices.TestClock;
import tg.nexuspay.merchant.MerchantService;
import tg.nexuspay.payment.Payment;
import tg.nexuspay.payment.PaymentRepository;
import tg.nexuspay.payment.PaymentStatus;
import tg.nexuspay.provider.ProviderCode;
import tg.nexuspay.reconciliation.Ecart;
import tg.nexuspay.reconciliation.LigneReleve;
import tg.nexuspay.reconciliation.RapprochementService;
import tg.nexuspay.reconciliation.RapprochementService.Statut;
import tg.nexuspay.reconciliation.ReleveOperateur;

/**
 * Rapprochement de bout en bout, avec un faux relevé T-Money programmable ({@link FauxReleve}). Flooz n'a pas de
 * source : c'est la situation réelle tant que le format des relevés n'est pas connu.
 * <p>
 * Chaque test prend son propre jour, en 2031 : aucun autre test ne crée de paiement à ces dates (base partagée).
 * Rejoué sur PostgreSQL par {@code RapprochementPostgresTest} (verrou {@code FOR UPDATE}, insertions concurrentes).
 */
@SpringBootTest
@Import(RapprochementTest.FauxReleve.class) // explicite : une configuration imbriquée n'est pas vue par la sous-classe PostgreSQL
public class RapprochementTest {

    private static final TestClock HORLOGE = TestClock.at(Instant.parse("2031-06-01T04:30:00Z"));

    @TestBean
    Clock clock;

    static Clock clock() {
        return HORLOGE;
    }

    /** Relevés T-Money programmés par jour ; un jour absent de la table est « indisponible ». */
    static final Map<LocalDate, List<LigneReleve>> RELEVES = new ConcurrentHashMap<>();

    @TestConfiguration
    static class FauxReleve {
        @Bean
        ReleveOperateur releveTMoney() {
            return new ReleveOperateur() {
                @Override
                public ProviderCode code() {
                    return ProviderCode.TMONEY;
                }

                @Override
                public List<LigneReleve> lignes(LocalDate jour) {
                    List<LigneReleve> l = RELEVES.get(jour);
                    if (l == null) {
                        throw new ReleveIndisponible("relevé du " + jour + " pas encore publié");
                    }
                    return l;
                }
            };
        }
    }

    @Autowired
    RapprochementService service;

    @Autowired
    PaymentRepository payments;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MeterRegistry metrics;

    @Autowired
    MerchantService merchantService;

    /** Paiement T-Money transmis, créé à l'instant donné, avec une référence unique. */
    private Payment paiement(String instant, PaymentStatus statut, long montant) {
        Clock a = Clock.fixed(Instant.parse(instant), ZoneOffset.UTC);
        Payment p = Payment.create(MarchandsDeTest.A, montant, ProviderCode.TMONEY, "+22890123456", "RAP", a);
        p.attachProviderReference("RAP-" + UUID.randomUUID(), a);
        if (statut != PaymentStatus.PENDING) {
            p.complete(statut, a);
        }
        return payments.save(p);
    }

    private static LigneReleve ligne(Payment p, PaymentStatus statut, long montant) {
        return new LigneReleve(p.getProviderReference(), statut, montant, p.getCreatedAt());
    }

    private List<Map<String, Object>> ecartsEnBase(LocalDate jour) {
        return jdbc.queryForList("SELECT * FROM reconciliation_discrepancies WHERE provider = 'TMONEY' AND run_day = ?",
                Date.valueOf(jour));
    }

    private Map<String, Object> execution(ProviderCode operateur, LocalDate jour) {
        return jdbc.queryForMap("SELECT * FROM reconciliation_runs WHERE provider = ? AND run_day = ?", operateur.name(),
                Date.valueOf(jour));
    }

    @Test
    void ecartsDetectesEnregistresEtTraces() {
        LocalDate jour = LocalDate.parse("2031-05-10");
        Payment conforme = paiement("2031-05-10T09:00:00Z", PaymentStatus.SUCCESS, 5000);
        Payment statut = paiement("2031-05-10T10:00:00Z", PaymentStatus.FAILED, 5000);
        Payment montant = paiement("2031-05-10T11:00:00Z", PaymentStatus.SUCCESS, 5000);
        Payment absent = paiement("2031-05-10T12:00:00Z", PaymentStatus.SUCCESS, 7000);
        Payment tardif = paiement("2031-05-10T23:59:30Z", PaymentStatus.SUCCESS, 2000);
        Payment veille = paiement("2031-05-09T23:59:00Z", PaymentStatus.SUCCESS, 3000);
        RELEVES.put(jour, List.of(
                ligne(conforme, PaymentStatus.SUCCESS, 5000),
                ligne(statut, PaymentStatus.SUCCESS, 5000),
                ligne(montant, PaymentStatus.SUCCESS, 4500),
                ligne(veille, PaymentStatus.SUCCESS, 3000),
                new LigneReleve("INCONNUE-" + UUID.randomUUID(), PaymentStatus.SUCCESS, 1500, Instant.parse("2031-05-10T13:00:00Z"))));
        RELEVES.put(jour.plusDays(1), List.of(ligne(tardif, PaymentStatus.SUCCESS, 2000)));

        RapprochementService.Resultat r = service.rapprocher(ProviderCode.TMONEY, jour);

        assertThat(r.statut()).isEqualTo(Statut.ECARTS);
        assertThat(r.ecarts()).extracting(Ecart::type).containsExactlyInAnyOrder(Ecart.Type.STATUT_DIFFERENT,
                Ecart.Type.MONTANT_DIFFERENT, Ecart.Type.ABSENT_CHEZ_NOUS, Ecart.Type.ABSENT_CHEZ_OPERATEUR);
        assertThat(ecartsEnBase(jour)).extracting(m -> m.get("type"), m -> m.get("provider_reference"))
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple("STATUT_DIFFERENT", statut.getProviderReference()),
                        org.assertj.core.groups.Tuple.tuple("MONTANT_DIFFERENT", montant.getProviderReference()),
                        org.assertj.core.groups.Tuple.tuple("ABSENT_CHEZ_NOUS", r.ecarts().stream()
                                .filter(e -> e.type() == Ecart.Type.ABSENT_CHEZ_NOUS).findFirst().orElseThrow().providerReference()),
                        org.assertj.core.groups.Tuple.tuple("ABSENT_CHEZ_OPERATEUR", absent.getProviderReference()));

        Map<String, Object> run = execution(ProviderCode.TMONEY, jour);
        assertThat(run.get("status")).isEqualTo("ECARTS");
        assertThat(((Number) run.get("statement_lines")).intValue()).isEqualTo(5);
        assertThat(((Number) run.get("payments")).intValue()).isEqualTo(5); // la veille n'en fait pas partie
        assertThat(((Number) run.get("discrepancies")).intValue()).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_events WHERE action = 'RECONCILIATION_RUN'"
                + " AND details LIKE ?", Long.class, "provider=TMONEY jour=" + jour + " statut=ECARTS%")).isEqualTo(1);

        // Aucune correction automatique : les statuts n'ont pas bougé.
        assertThat(payments.findById(statut.getId()).orElseThrow().getStatus()).isEqualTo(PaymentStatus.FAILED);
    }

    @Test
    void doublonDuReleveEstSignale() {
        LocalDate jour = LocalDate.parse("2031-05-12");
        Payment p = paiement("2031-05-12T09:00:00Z", PaymentStatus.SUCCESS, 5000);
        RELEVES.put(jour, List.of(ligne(p, PaymentStatus.SUCCESS, 5000), ligne(p, PaymentStatus.SUCCESS, 5000)));
        RELEVES.put(jour.plusDays(1), List.of());

        assertThat(service.rapprocher(ProviderCode.TMONEY, jour).ecarts()).extracting(Ecart::type)
                .containsExactly(Ecart.Type.DOUBLON_RELEVE);
    }

    @Test
    void rejouerRemplaceLesEcartsSansLesDoubler() {
        LocalDate jour = LocalDate.parse("2031-05-14");
        Payment p = paiement("2031-05-14T09:00:00Z", PaymentStatus.SUCCESS, 5000);
        RELEVES.put(jour, List.of(ligne(p, PaymentStatus.FAILED, 5000)));
        RELEVES.put(jour.plusDays(1), List.of());

        service.rapprocher(ProviderCode.TMONEY, jour);
        service.rapprocher(ProviderCode.TMONEY, jour);
        assertThat(ecartsEnBase(jour)).hasSize(1);

        // Relevé corrigé par l'opérateur : la nouvelle exécution efface l'écart.
        RELEVES.put(jour, List.of(ligne(p, PaymentStatus.SUCCESS, 5000)));
        assertThat(service.rapprocher(ProviderCode.TMONEY, jour).statut()).isEqualTo(Statut.OK);
        assertThat(ecartsEnBase(jour)).isEmpty();
        assertThat(execution(ProviderCode.TMONEY, jour).get("status")).isEqualTo("OK");
    }

    @Test
    void releveIndisponibleConserveLesEcartsPrecedents() {
        LocalDate jour = LocalDate.parse("2031-05-16");
        Payment p = paiement("2031-05-16T09:00:00Z", PaymentStatus.SUCCESS, 5000);
        RELEVES.put(jour, List.of(ligne(p, PaymentStatus.SUCCESS, 9000)));
        RELEVES.put(jour.plusDays(1), List.of());
        service.rapprocher(ProviderCode.TMONEY, jour);

        // Le relevé du lendemain devient illisible : on ne compare pas, et on ne perd rien.
        RELEVES.remove(jour.plusDays(1));
        RapprochementService.Resultat r = service.rapprocher(ProviderCode.TMONEY, jour);

        assertThat(r.statut()).isEqualTo(Statut.RELEVE_INDISPONIBLE);
        assertThat(r.detail()).contains("pas encore publié");
        assertThat(ecartsEnBase(jour)).hasSize(1);
        assertThat(execution(ProviderCode.TMONEY, jour).get("status")).isEqualTo("RELEVE_INDISPONIBLE");
    }

    @Test
    void operateurSansSourceDeReleves() {
        LocalDate jour = LocalDate.parse("2031-05-18");
        RapprochementService.Resultat r = service.rapprocher(ProviderCode.FLOOZ, jour);

        assertThat(r.statut()).isEqualTo(Statut.RELEVE_INDISPONIBLE);
        assertThat(r.detail()).contains("aucune source de relevés pour FLOOZ");
        assertThat(execution(ProviderCode.FLOOZ, jour).get("status")).isEqualTo("RELEVE_INDISPONIBLE");
    }

    /**
     * Dix exécutions simultanées du même jour : le verrou sur la ligne d'exécution les fait passer l'une après
     * l'autre, chacune remplaçant les écarts de la précédente. Sans lui, deux {@code DELETE} pourraient précéder
     * deux séries d'{@code INSERT}, et les écarts seraient doublés.
     */
    @Test
    void executionsSimultaneesNeDoublentPasLesEcarts() throws Exception {
        LocalDate jour = LocalDate.parse("2031-05-20");
        List<Payment> nos = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            nos.add(paiement("2031-05-20T1" + i + ":00:00Z", PaymentStatus.SUCCESS, 5000));
        }
        RELEVES.put(jour, nos.stream().map(p -> ligne(p, PaymentStatus.FAILED, 5000)).toList());
        RELEVES.put(jour.plusDays(1), List.of());

        CountDownLatch depart = new CountDownLatch(1);
        List<Future<RapprochementService.Resultat>> resultats = new ArrayList<>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 10; i++) {
                resultats.add(executor.submit(() -> {
                    depart.await();
                    return service.rapprocher(ProviderCode.TMONEY, jour);
                }));
            }
            depart.countDown();
        }
        for (Future<RapprochementService.Resultat> f : resultats) {
            assertThat(f.get().statut()).isEqualTo(Statut.ECARTS);
        }
        assertThat(ecartsEnBase(jour)).hasSize(5);
    }

    @Test
    void jaugeDesEcartsRecents() {
        LocalDate jour = LocalDate.parse("2031-05-28"); // dans la fenêtre de 7 jours de l'horloge (1er juin)
        double avant = metrics.get("nexuspay.reconciliation.discrepancies").tag("type", "ABSENT_CHEZ_OPERATEUR").gauge().value();
        paiement("2031-05-28T09:00:00Z", PaymentStatus.SUCCESS, 5000);
        paiement("2031-05-28T10:00:00Z", PaymentStatus.FAILED, 5000);
        RELEVES.put(jour, List.of());
        RELEVES.put(jour.plusDays(1), List.of());

        service.rapprocher(ProviderCode.TMONEY, jour);

        assertThat(metrics.get("nexuspay.reconciliation.discrepancies").tag("type", "ABSENT_CHEZ_OPERATEUR").gauge().value())
                .isEqualTo(avant + 2);
        // Hors fenêtre : les écarts du 10 mai (premier test) ne sont pas comptés, même s'ils sont en base.
    }

    @Test
    void commandeRapprocher() {
        ByteArrayOutputStream capture = new ByteArrayOutputStream();
        new RapprochementCommand(service, new PrintStream(capture, true, StandardCharsets.UTF_8))
                .run(new DefaultApplicationArguments("--rapprocher=2031-05-22", "--operateur=FLOOZ"));

        assertThat(capture.toString(StandardCharsets.UTF_8))
                .contains("Rapprochement FLOOZ du 2031-05-22 : RELEVE_INDISPONIBLE")
                .doesNotContain("TMONEY");

        assertThatThrownBy(() -> new RapprochementCommand(service)
                .run(new DefaultApplicationArguments("--rapprocher=22/05/2031")))
                .hasMessageContaining("AAAA-MM-JJ");
        assertThatThrownBy(() -> new RapprochementCommand(service)
                .run(new DefaultApplicationArguments("--rapprocher=2031-05-22", "--operateur=ORANGE")))
                .hasMessageContaining("TMONEY");
        // Une seule commande par appel, y compris avec les commandes des comptes marchands.
        assertThatThrownBy(() -> new MerchantAdminCommand(merchantService).run(new DefaultApplicationArguments(
                "--rapprocher=2031-05-22", "--desactiver-marchand=" + MarchandsDeTest.A)))
                .hasMessageContaining("Une seule commande");
    }
}
