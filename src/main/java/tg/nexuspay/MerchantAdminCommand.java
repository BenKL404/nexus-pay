package tg.nexuspay;

import java.io.PrintStream;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import tg.nexuspay.merchant.MerchantService;

/**
 * Commandes d'administration des comptes marchands :
 * <pre>
 *   java -jar nexus-pay.jar --creer-marchand="Boutique Kofi" [--url-notification=https://…]
 *   java -jar nexus-pay.jar --changer-url-notification=&lt;id du marchand&gt; --url-notification=https://…
 *   java -jar nexus-pay.jar --renouveler-cle=&lt;id du marchand&gt; [--recouvrement=P7D]
 *   java -jar nexus-pay.jar --renouveler-secret=&lt;id du marchand&gt; [--recouvrement=P7D]
 *   java -jar nexus-pay.jar --desactiver-marchand=&lt;id du marchand&gt;
 *   java -jar nexus-pay.jar --reactiver-marchand=&lt;id du marchand&gt;
 *   java -jar nexus-pay.jar --rapprocher=AAAA-MM-JJ [--operateur=TMONEY]   (voir RapprochementCommand)
 * </pre>
 * La création affiche la clé d'API et le secret de notification. <b>Ils ne seront plus jamais affichés</b> :
 * seule l'empreinte de la clé est conservée. Sans l'une de ces options, ce composant ne fait rien.
 */
@Component
public class MerchantAdminCommand implements ApplicationRunner {

    static final String OPTION = "creer-marchand";
    static final String OPTION_URL = "url-notification";
    static final String OPTION_CHANGER_URL = "changer-url-notification";

    /** Options qui font démarrer l'application en mode commande (voir {@code NexusPayApplication.main}). */
    static final String OPTION_RENOUVELER_CLE = "renouveler-cle";
    static final String OPTION_RENOUVELER_SECRET = "renouveler-secret";
    static final String OPTION_RECOUVREMENT = "recouvrement";
    static final String OPTION_DESACTIVER = "desactiver-marchand";
    static final String OPTION_REACTIVER = "reactiver-marchand";
    /** Traitée par {@link RapprochementCommand} ; listée ici pour le mode commande et la règle « une seule à la fois ». */
    static final String OPTION_RAPPROCHER = "rapprocher";
    static final java.util.List<String> COMMANDES = java.util.List.of(
            OPTION, OPTION_CHANGER_URL, OPTION_RENOUVELER_CLE, OPTION_RENOUVELER_SECRET, OPTION_DESACTIVER,
            OPTION_REACTIVER, OPTION_RAPPROCHER);

    private final MerchantService merchants;
    private final PrintStream sortie;

    /**
     * {@code @Autowired} obligatoire ici : avec deux constructeurs, Spring ne sait pas lequel utiliser,
     * cherche un constructeur sans argument et échoue au démarrage. Le second sert aux tests, pour capturer
     * l'affichage.
     */
    @Autowired
    public MerchantAdminCommand(MerchantService merchants) {
        this(merchants, System.out);
    }

    MerchantAdminCommand(MerchantService merchants, PrintStream sortie) {
        this.merchants = merchants;
        this.sortie = sortie;
    }

    @Override
    public void run(ApplicationArguments args) {
        List<String> demandees = COMMANDES.stream().filter(args::containsOption).toList();
        if (demandees.size() > 1) {
            throw new IllegalArgumentException("Une seule commande à la fois : " + demandees);
        }
        if (demandees.isEmpty()) {
            return;
        }
        switch (demandees.getFirst()) {
            case OPTION_CHANGER_URL -> changerUrl(args);
            case OPTION_RENOUVELER_CLE -> renouvelerCle(args);
            case OPTION_RENOUVELER_SECRET -> renouvelerSecret(args);
            case OPTION_DESACTIVER -> activer(args, OPTION_DESACTIVER, false);
            case OPTION_REACTIVER -> activer(args, OPTION_REACTIVER, true);
            case OPTION_RAPPROCHER -> { } // RapprochementCommand
            default -> creer(args);
        }
    }

    private void renouvelerCle(ApplicationArguments args) {
        java.time.Duration recouvrement = recouvrement(args);
        MerchantService.NouvelleCle n = merchants.renouvelerCle(identifiant(args, OPTION_RENOUVELER_CLE), recouvrement);
        // Sur la sortie standard, jamais dans les journaux (voir la création).
        sortie.println();
        sortie.println("Clé d'API renouvelée pour " + n.marchand().getName() + " (" + n.marchand().getId() + ") :");
        sortie.println("  nouvelle clé d'API    : " + n.cleApi());
        for (String ancienne : n.anciensPrefixes()) {
            sortie.println("  ancienne clé          : " + ancienne + "… " + (recouvrement.isZero()
                    ? "refusée dès maintenant" : "acceptée jusqu'au " + n.finAnciennes() + " (UTC)"));
        }
        if (!n.marchand().isActive()) {
            sortie.println("  attention             : le compte est désactivé, la nouvelle clé sera refusée aussi.");
        }
        sortie.println();
        sortie.println("Transmettez la nouvelle clé au marchand par un canal sûr. Elle ne sera plus jamais affichée.");
        sortie.println();
    }

    private void renouvelerSecret(ApplicationArguments args) {
        MerchantService.NouveauSecret n = merchants.renouvelerSecret(identifiant(args, OPTION_RENOUVELER_SECRET),
                recouvrement(args));
        sortie.println();
        sortie.println("Secret de notification renouvelé pour " + n.marchand().getName() + " (" + n.marchand().getId() + ") :");
        sortie.println("  nouveau secret        : " + n.secret());
        sortie.println("  ancien secret         : " + (n.finAncien() == null
                ? "ne signe plus aucune notification"
                : "signe aussi chaque notification jusqu'au " + n.finAncien() + " (UTC)"));
        sortie.println();
        sortie.println("Transmettez le nouveau secret au marchand par un canal sûr. Il ne sera plus jamais affiché.");
        sortie.println();
    }

    /** Durée ISO 8601 de {@code --recouvrement}, zéro si l'option est absente. */
    private static java.time.Duration recouvrement(ApplicationArguments args) {
        if (!args.containsOption(OPTION_RECOUVREMENT)) {
            return java.time.Duration.ZERO;
        }
        String valeur = premiere(args, OPTION_RECOUVREMENT);
        try {
            return java.time.Duration.parse(valeur);
        } catch (java.time.format.DateTimeParseException e) {
            throw new IllegalArgumentException("--" + OPTION_RECOUVREMENT + " attend une durée ISO 8601, par exemple"
                    + " PT24H ou P7D : " + valeur);
        }
    }

    private void activer(ApplicationArguments args, String option, boolean actif) {
        java.util.UUID id = identifiant(args, option);
        boolean change = merchants.activer(id, actif);
        sortie.println();
        if (!change) {
            sortie.println("Le marchand " + id + " était déjà " + (actif ? "actif" : "désactivé") + " : rien n'a changé.");
        } else if (actif) {
            sortie.println("Marchand " + id + " réactivé : sa clé d'API est de nouveau acceptée.");
        } else {
            sortie.println("Marchand " + id + " désactivé : sa clé d'API est refusée (401) dès maintenant.");
            sortie.println("Ses paiements en cours continuent d'être traités et notifiés.");
        }
        sortie.println();
    }

    private void creer(ApplicationArguments args) {
        String nom = premiere(args, OPTION);
        String url = args.containsOption(OPTION_URL) ? premiere(args, OPTION_URL) : null;
        MerchantService.NouveauMarchand n = merchants.creer(nom, url);

        // Sur la sortie standard, pas dans les journaux : les journaux sont conservés et centralisés,
        // une clé d'API n'a rien à y faire.
        sortie.println();
        sortie.println("Marchand créé : " + n.marchand().getName());
        sortie.println("  identifiant           : " + n.marchand().getId());
        sortie.println("  clé d'API             : " + n.cleApi());
        sortie.println("  secret de notification: " + n.secretNotification());
        sortie.println("  URL de notification   : " + (n.marchand().getNotificationUrl() == null
                ? "(aucune)" : n.marchand().getNotificationUrl()));
        sortie.println();
        sortie.println("Transmettez la clé et le secret au marchand par un canal sûr.");
        sortie.println("Ils ne seront plus jamais affichés : seule l'empreinte de la clé est conservée.");
        sortie.println();
    }

    private void changerUrl(ApplicationArguments args) {
        java.util.UUID id = identifiant(args, OPTION_CHANGER_URL);
        if (!args.containsOption(OPTION_URL)) {
            throw new IllegalArgumentException("--" + OPTION_CHANGER_URL + " exige --" + OPTION_URL + "=https://…");
        }
        var m = merchants.changerUrlNotification(id, premiere(args, OPTION_URL));
        sortie.println();
        sortie.println("URL de notification modifiée pour " + m.getName() + " (" + m.getId() + ") :");
        sortie.println("  " + m.getNotificationUrl());
        sortie.println("Les notifications en attente partiront vers cette URL à leur prochaine tentative.");
        sortie.println();
    }

    private static java.util.UUID identifiant(ApplicationArguments args, String option) {
        try {
            return java.util.UUID.fromString(premiere(args, option));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("--" + option + " attend l'identifiant (UUID) du marchand.");
        }
    }

    private static String premiere(ApplicationArguments args, String option) {
        var valeurs = args.getOptionValues(option);
        if (valeurs == null || valeurs.isEmpty() || valeurs.getFirst().isBlank()) {
            throw new IllegalArgumentException("--" + option + " attend une valeur, par exemple --" + option + "=…");
        }
        return valeurs.getFirst();
    }
}
