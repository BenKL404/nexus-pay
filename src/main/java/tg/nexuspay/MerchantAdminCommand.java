package tg.nexuspay;

import java.io.PrintStream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import tg.nexuspay.merchant.MerchantService;

/**
 * Crée un compte marchand depuis la ligne de commande :
 * <pre>
 *   java -jar nexus-pay.jar --creer-marchand="Boutique Kofi" [--url-notification=https://…]
 * </pre>
 * Affiche la clé d'API et le secret de notification. <b>Ils ne seront plus jamais affichés</b> : seule
 * l'empreinte de la clé est conservée. Sans l'option, ce composant ne fait rien.
 */
@Component
public class MerchantAdminCommand implements ApplicationRunner {

    static final String OPTION = "creer-marchand";
    static final String OPTION_URL = "url-notification";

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
        if (!args.containsOption(OPTION)) {
            return;
        }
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

    private static String premiere(ApplicationArguments args, String option) {
        var valeurs = args.getOptionValues(option);
        if (valeurs == null || valeurs.isEmpty() || valeurs.getFirst().isBlank()) {
            throw new IllegalArgumentException("--" + option + " attend une valeur, par exemple --" + option + "=…");
        }
        return valeurs.getFirst();
    }
}
