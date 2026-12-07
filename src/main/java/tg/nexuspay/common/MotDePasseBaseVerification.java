package tg.nexuspay.common;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * Refuse de démarrer avec le mot de passe de base de données du développement, {@code nexuspay}, écrit dans
 * {@code docker-compose.yml} et le profil {@code dev}, donc public.
 * <p>
 * Contrôle fait sur l'environnement, <b>avant la création de tout bean</b> : une vérification dans un bean
 * ordinaire pourrait arriver après Flyway, qui se serait déjà connecté et aurait migré la base. Enregistré
 * dans {@code META-INF/spring.factories}. S'applique aussi au mode commande, qui se connecte à la même base.
 * <p>
 * {@code nexuspay.database.allow-dev-password=true} (profil {@code dev}) lève le refus. Un mot de passe vide
 * n'est pas refusé : il peut être légitime (authentification par certificat ou par le système).
 */
public class MotDePasseBaseVerification implements EnvironmentPostProcessor, Ordered {

    static final String MOT_DE_PASSE_PUBLIC = "nexuspay";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        boolean autorise = environment.getProperty("nexuspay.database.allow-dev-password", Boolean.class, false);
        if (!autorise && MOT_DE_PASSE_PUBLIC.equals(environment.getProperty("spring.datasource.password"))) {
            throw new IllegalStateException("Mot de passe de base de données de développement (public) : définir "
                    + "DB_PASSWORD, ou utiliser le profil dev (SPRING_PROFILES_ACTIVE=dev) hors production");
        }
    }

    /** Après le chargement de application.yml et des profils. */
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
