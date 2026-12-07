package tg.nexuspay.reconciliation;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tg.nexuspay.audit.AuditService;
import tg.nexuspay.payment.Payment;
import tg.nexuspay.payment.PaymentRepository;
import tg.nexuspay.provider.ProviderCode;

/**
 * Rapproche nos paiements d'une journée avec le relevé de l'opérateur, et enregistre les écarts pour un humain.
 * <p>
 * <b>Aucune correction automatique</b> : un statut final reste définitif (voir la machine à états de
 * {@code Payment}). Un écart se traite à la main : remboursement, relance de l'opérateur…
 * <p>
 * Déroulement, sur le modèle de l'outbox :
 * <ol>
 *   <li>les relevés de J et J+1 sont lus <b>hors transaction</b> (appel réseau) ;</li>
 *   <li>la ligne d'exécution {@code (opérateur, jour)} est créée si besoin, dans une transaction courte. Deux
 *       instances peuvent tenter l'insertion ensemble : la perdante échoue sur la clé primaire, dans sa propre
 *       transaction, sans conséquence (piège PostgreSQL : jamais « insérer puis rattraper » dans la transaction
 *       principale) ;</li>
 *   <li>dans une seule transaction : verrou sur cette ligne ({@code SELECT … FOR UPDATE}), comparaison, remplacement
 *       des écarts de l'exécution précédente, mise à jour de la ligne, audit. Deux exécutions simultanées du même jour
 *       passent l'une après l'autre : jamais d'écarts en double.</li>
 * </ol>
 * Relevé de J ou de J+1 indisponible : statut {@code RELEVE_INDISPONIBLE}, et les écarts d'une exécution précédente
 * sont conservés. Sans le relevé du lendemain, un paiement de fin de journée serait déclaré absent à tort.
 */
@Service
public class RapprochementService {

    /** Le Togo est à UTC+0 toute l'année ; le jour civil est celui de Lomé. */
    public static final ZoneId LOME = ZoneId.of("Africa/Lome");

    private static final Logger log = LoggerFactory.getLogger(RapprochementService.class);

    public enum Statut { EN_COURS, OK, ECARTS, RELEVE_INDISPONIBLE, ECHEC }

    public record Resultat(ProviderCode provider, LocalDate jour, Statut statut, List<Ecart> ecarts, String detail) {
    }

    private final RelevesOperateurs releves;
    private final PaymentRepository payments;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final AuditService audit;
    private final Clock clock;

    public RapprochementService(RelevesOperateurs releves, PaymentRepository payments, JdbcTemplate jdbc,
                                TransactionTemplate tx, AuditService audit, Clock clock) {
        this.releves = releves;
        this.payments = payments;
        this.jdbc = jdbc;
        this.tx = tx;
        this.audit = audit;
        this.clock = clock;
    }

    public Resultat rapprocher(ProviderCode operateur, LocalDate jour) {
        List<LigneReleve> duJour;
        List<LigneReleve> duLendemain;
        try {
            ReleveOperateur source = releves.pour(operateur).orElseThrow(() -> new ReleveOperateur.ReleveIndisponible(
                    "aucune source de relevés pour " + operateur + " (format opérateur non encore connu)"));
            duJour = source.lignes(jour);
            duLendemain = source.lignes(jour.plusDays(1));
        } catch (ReleveOperateur.ReleveIndisponible e) {
            log.warn("Rapprochement {} du {} : relevé indisponible : {}", operateur, jour, e.getMessage());
            return terminerSansComparaison(operateur, jour, Statut.RELEVE_INDISPONIBLE, e.getMessage());
        }

        garantirLigne(operateur, jour);
        try {
            return tx.execute(s -> comparerEtEnregistrer(operateur, jour, duJour, duLendemain));
        } catch (RuntimeException e) {
            log.error("Rapprochement {} du {} en échec", operateur, jour, e);
            return terminerSansComparaison(operateur, jour, Statut.ECHEC, e.getClass().getSimpleName());
        }
    }

    private Resultat comparerEtEnregistrer(ProviderCode operateur, LocalDate jour, List<LigneReleve> duJour,
                                           List<LigneReleve> duLendemain) {
        verrouiller(operateur, jour);
        Instant debut = jour.atStartOfDay(LOME).toInstant();
        Instant fin = jour.plusDays(1).atStartOfDay(LOME).toInstant();
        List<Payment> nosPaiements = payments.findTransmisEntre(operateur, debut, fin);
        List<Ecart> ecarts = Rapprocheur.comparer(nosPaiements, duJour, duLendemain,
                reference -> payments.findByProviderReference(reference).filter(p -> p.getProvider() == operateur));

        jdbc.update("DELETE FROM reconciliation_discrepancies WHERE provider = ? AND run_day = ?", operateur.name(), Date.valueOf(jour));
        for (Ecart e : ecarts) {
            jdbc.update("""
                    INSERT INTO reconciliation_discrepancies (provider, run_day, type, provider_reference, payment_id,
                        our_status, their_status, our_amount, their_amount) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, operateur.name(), Date.valueOf(jour), e.type().name(), e.providerReference(), e.paymentId(),
                    e.notreStatut() == null ? null : e.notreStatut().name(),
                    e.leurStatut() == null ? null : e.leurStatut().name(), e.notreMontant(), e.leurMontant());
        }
        Statut statut = ecarts.isEmpty() ? Statut.OK : Statut.ECARTS;
        jdbc.update("""
                UPDATE reconciliation_runs SET status = ?, statement_lines = ?, payments = ?, discrepancies = ?,
                    detail = NULL, updated_at = ? WHERE provider = ? AND run_day = ?
                """, statut.name(), duJour.size(), nosPaiements.size(), ecarts.size(), Timestamp.from(clock.instant()),
                operateur.name(), Date.valueOf(jour));
        audit.record("RECONCILIATION_RUN", null, "provider=" + operateur + " jour=" + jour + " statut=" + statut
                + " lignes=" + duJour.size() + " paiements=" + nosPaiements.size() + " écarts=" + ecarts.size());
        if (!ecarts.isEmpty()) {
            log.warn("Rapprochement {} du {} : {} écart(s) à examiner (table reconciliation_discrepancies)",
                    operateur, jour, ecarts.size());
        }
        return new Resultat(operateur, jour, statut, ecarts, null);
    }

    private Resultat terminerSansComparaison(ProviderCode operateur, LocalDate jour, Statut statut, String detail) {
        String tronque = detail == null ? null : detail.substring(0, Math.min(detail.length(), 500));
        garantirLigne(operateur, jour);
        tx.executeWithoutResult(s -> {
            verrouiller(operateur, jour);
            jdbc.update("UPDATE reconciliation_runs SET status = ?, detail = ?, updated_at = ? WHERE provider = ? AND run_day = ?",
                    statut.name(), tronque, Timestamp.from(clock.instant()), operateur.name(), Date.valueOf(jour));
            audit.record("RECONCILIATION_RUN", null, "provider=" + operateur + " jour=" + jour + " statut=" + statut
                    + " : " + tronque);
        });
        return new Resultat(operateur, jour, statut, List.of(), tronque);
    }

    /** Crée la ligne d'exécution si elle n'existe pas, dans sa propre transaction. */
    private void garantirLigne(ProviderCode operateur, LocalDate jour) {
        try {
            tx.executeWithoutResult(s -> {
                Long n = jdbc.queryForObject("SELECT COUNT(*) FROM reconciliation_runs WHERE provider = ? AND run_day = ?",
                        Long.class, operateur.name(), Date.valueOf(jour));
                if (n == null || n == 0) {
                    jdbc.update("INSERT INTO reconciliation_runs (provider, run_day, status, updated_at) VALUES (?, ?, ?, ?)",
                            operateur.name(), Date.valueOf(jour), Statut.EN_COURS.name(), Timestamp.from(clock.instant()));
                }
            });
        } catch (DataIntegrityViolationException e) {
            // Une autre instance l'a créée au même moment : elle existe, c'est tout ce qu'on voulait.
        }
    }

    private void verrouiller(ProviderCode operateur, LocalDate jour) {
        jdbc.queryForObject("SELECT status FROM reconciliation_runs WHERE provider = ? AND run_day = ? FOR UPDATE",
                String.class, operateur.name(), Date.valueOf(jour));
    }
}
