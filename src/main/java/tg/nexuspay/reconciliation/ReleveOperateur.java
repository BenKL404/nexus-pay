package tg.nexuspay.reconciliation;

import java.time.LocalDate;
import java.util.List;
import tg.nexuspay.provider.ProviderCode;

/**
 * Accès au relevé quotidien d'un opérateur.
 * <p>
 * <b>Aucune implémentation de production pour l'instant</b> : le format des relevés T-Money et Flooz n'est pas
 * connu (pas d'accès sandbox, issue #8). Un opérateur sans implémentation est rapproché avec le statut
 * {@code RELEVE_INDISPONIBLE}. Pour en brancher un : un {@code @Component} qui implémente cette interface,
 * découvert par {@link RelevesOperateurs} comme les adaptateurs de paiement par {@code ProviderRegistry}.
 * <p>
 * Appelé <b>hors transaction</b> : c'est un appel réseau.
 */
public interface ReleveOperateur {

    ProviderCode code();

    /**
     * Opérations de la journée {@code jour} (jour civil à Lomé, UTC+0).
     *
     * @throws ReleveIndisponible si le relevé n'est pas (encore) publié ou ne peut pas être lu
     */
    List<LigneReleve> lignes(LocalDate jour);

    /** Relevé absent ou illisible. Le message va dans {@code reconciliation_runs.detail} : pas de donnée personnelle. */
    final class ReleveIndisponible extends RuntimeException {
        public ReleveIndisponible(String message) {
            super(message);
        }
    }
}
