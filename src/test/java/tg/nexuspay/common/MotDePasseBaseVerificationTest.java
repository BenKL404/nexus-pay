package tg.nexuspay.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;

/**
 * Le mot de passe de base {@code nexuspay} est public (docker-compose.yml) : refusé au démarrage hors profil
 * {@code dev}. Testé par de vrais démarrages, pour vérifier aussi l'enregistrement dans {@code spring.factories}
 * et la lecture de {@code application.yml} et {@code application-dev.yml}. Application vide : aucune base.
 */
class MotDePasseBaseVerificationTest {

    @Configuration
    static class Vide {
    }

    private static ConfigurableApplicationContext demarrer(String... args) {
        SpringApplication application = new SpringApplication(Vide.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        return application.run(args);
    }

    @Test
    void motDePassePublicRefuseAuDemarrage() {
        assertThatThrownBy(() -> demarrer("--spring.datasource.password=nexuspay"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("DB_PASSWORD")
                .hasMessageNotContaining("nexuspay");
    }

    /**
     * Le cas de production : {@code DB_PASSWORD=nexuspay}, lu à travers {@code ${DB_PASSWORD:}} de
     * application.yml. Exige que le contrôle passe <em>après</em> le chargement des fichiers de configuration
     * (propriété système plutôt que variable d'environnement, qu'un test ne peut pas modifier). Seul
     * application.yml est chargé : l'application.properties des tests fixe un mot de passe vide qui le masquerait.
     */
    @Test
    void motDePassePublicParDbPasswordRefuse() {
        System.setProperty("DB_PASSWORD", "nexuspay");
        try {
            assertThatThrownBy(() -> demarrer("--spring.config.location=classpath:application.yml"))
                    .isInstanceOf(IllegalStateException.class);
            // Témoin : sans DB_PASSWORD, le même démarrage réussit (mot de passe vide).
            System.clearProperty("DB_PASSWORD");
            demarrer("--spring.config.location=classpath:application.yml").close();
        } finally {
            System.clearProperty("DB_PASSWORD");
        }
    }

    @Test
    void profilDevAccepteEtFournitLeMotDePasseDeDeveloppement() {
        try (ConfigurableApplicationContext ctx = demarrer("--spring.profiles.active=dev")) {
            assertThat(ctx.getEnvironment().getProperty("spring.datasource.password")).isEqualTo("nexuspay");
        }
    }

    @Test
    void autreMotDePasseOuVideAccepte() {
        try (ConfigurableApplicationContext ctx = demarrer("--spring.datasource.password=un-vrai-mot-de-passe")) {
            assertThat(ctx.isActive()).isTrue();
        }
        try (ConfigurableApplicationContext ctx = demarrer()) {
            assertThat(ctx.getEnvironment().getProperty("spring.datasource.password")).isEmpty();
        }
    }
}
