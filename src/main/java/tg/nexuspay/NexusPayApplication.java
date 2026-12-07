package tg.nexuspay;

import java.util.Arrays;
import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * {@code UserDetailsServiceAutoConfiguration} exclue : sans elle, Spring Security crée un utilisateur
 * « user » avec un mot de passe aléatoire écrit dans les journaux au démarrage. Il ne sert à rien ici
 * (l'authentification passe par les clés d'API) et un mot de passe dans un journal est une mauvaise
 * habitude.
 */
@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
@ConfigurationPropertiesScan
public class NexusPayApplication {

    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(NexusPayApplication.class);
        if (Arrays.stream(args).anyMatch(a -> MerchantAdminCommand.COMMANDES.stream().anyMatch(c -> a.startsWith("--" + c)))) {
            // Commande d'administration : pas de serveur web ni de tâche de fond, puis on s'arrête.
            application.setWebApplicationType(WebApplicationType.NONE);
            application.setDefaultProperties(Map.of("nexuspay.outbox.scheduling-enabled", "false",
                    "nexuspay.reconciliation.scheduling-enabled", "false",
                    // Pas de serveur web : aucun webhook reçu, les secrets ne servent pas.
                    "nexuspay.webhooks.allow-dev-secrets", "true"));
            System.exit(SpringApplication.exit(application.run(args)));
        }
        application.run(args);
    }
}
