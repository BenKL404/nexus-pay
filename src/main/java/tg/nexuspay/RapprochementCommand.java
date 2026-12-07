package tg.nexuspay;

import java.io.PrintStream;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import tg.nexuspay.provider.ProviderCode;
import tg.nexuspay.reconciliation.Ecart;
import tg.nexuspay.reconciliation.RapprochementService;

/**
 * Rapprochement à la demande d'un jour passé :
 * <pre>
 *   java -jar nexus-pay.jar --rapprocher=2026-12-05 [--operateur=TMONEY]
 * </pre>
 * Rejouable : une nouvelle exécution remplace les écarts de la précédente. L'option figure dans
 * {@link MerchantAdminCommand#COMMANDES} (démarrage sans serveur web, une seule commande par appel) ;
 * {@code MerchantAdminCommand} la laisse à ce composant.
 */
@Component
public class RapprochementCommand implements ApplicationRunner {

    static final String OPTION_OPERATEUR = "operateur";

    private final RapprochementService service;
    private final PrintStream sortie;

    @Autowired
    public RapprochementCommand(RapprochementService service) {
        this(service, System.out);
    }

    RapprochementCommand(RapprochementService service, PrintStream sortie) {
        this.service = service;
        this.sortie = sortie;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!args.containsOption(MerchantAdminCommand.OPTION_RAPPROCHER)) {
            return;
        }
        LocalDate jour = jour(args);
        List<ProviderCode> operateurs = args.containsOption(OPTION_OPERATEUR)
                ? List.of(operateur(args)) : List.of(ProviderCode.values());
        sortie.println();
        for (ProviderCode operateur : operateurs) {
            RapprochementService.Resultat r = service.rapprocher(operateur, jour);
            sortie.println("Rapprochement " + operateur + " du " + jour + " : " + r.statut()
                    + (r.detail() == null ? "" : " (" + r.detail() + ")"));
            for (Ecart e : r.ecarts()) {
                sortie.println("  " + e.type() + " référence=" + e.providerReference()
                        + (e.paymentId() == null ? "" : " paiement=" + e.paymentId()));
            }
        }
        sortie.println();
    }

    private static LocalDate jour(ApplicationArguments args) {
        String valeur = valeur(args, MerchantAdminCommand.OPTION_RAPPROCHER);
        try {
            return LocalDate.parse(valeur);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("--" + MerchantAdminCommand.OPTION_RAPPROCHER
                    + " attend une date AAAA-MM-JJ : " + valeur);
        }
    }

    private static ProviderCode operateur(ApplicationArguments args) {
        String valeur = valeur(args, OPTION_OPERATEUR);
        try {
            return ProviderCode.valueOf(valeur);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("--" + OPTION_OPERATEUR + " attend l'un de "
                    + List.of(ProviderCode.values()) + " : " + valeur);
        }
    }

    private static String valeur(ApplicationArguments args, String option) {
        var valeurs = args.getOptionValues(option);
        if (valeurs == null || valeurs.isEmpty() || valeurs.getFirst().isBlank()) {
            throw new IllegalArgumentException("--" + option + " attend une valeur, par exemple --" + option + "=…");
        }
        return valeurs.getFirst();
    }
}
