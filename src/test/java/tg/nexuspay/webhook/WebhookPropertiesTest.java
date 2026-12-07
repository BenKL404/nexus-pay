package tg.nexuspay.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNoException;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.unit.DataSize;

/**
 * Les secrets de webhook de développement sont dans le dépôt : avec eux, n'importe qui forge un webhook
 * {@code SUCCESS}. L'application doit refuser de démarrer avec eux, sauf drapeau explicite.
 */
class WebhookPropertiesTest {

    private static final String LONG_T = "a".repeat(WebhookProperties.LONGUEUR_MIN);
    private static final String LONG_F = "b".repeat(WebhookProperties.LONGUEUR_MIN);
    private static final DataSize TAILLE = DataSize.ofKilobytes(16);

    @Test
    void secretDeDeveloppementRefuseSansDrapeau() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new WebhookProperties("dev-tmoney-secret", LONG_F, TAILLE, false))
                .withMessageContaining("TMONEY_WEBHOOK_SECRET")
                .withMessageNotContaining("dev-tmoney-secret");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new WebhookProperties(LONG_T, "dev-flooz-secret", TAILLE, false))
                .withMessageContaining("FLOOZ_WEBHOOK_SECRET");
    }

    @Test
    void secretTropCourtRefuseSansDrapeau() {
        String court = "x".repeat(WebhookProperties.LONGUEUR_MIN - 1);
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new WebhookProperties(LONG_T, court, TAILLE, false))
                .withMessageContaining("trop court")
                .withMessageNotContaining(court);
    }

    @Test
    void secretAbsentRefuseMemeAvecDrapeau() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new WebhookProperties(" ", LONG_F, TAILLE, true))
                .withMessageContaining("absent");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new WebhookProperties(LONG_T, null, TAILLE, true));
    }

    @Test
    void secretsAcceptes() {
        assertThatNoException().isThrownBy(() -> new WebhookProperties(LONG_T, LONG_F, TAILLE, false));
        assertThatNoException().isThrownBy(
                () -> new WebhookProperties("dev-tmoney-secret", "court", TAILLE, true));
    }

    @Test
    void tailleMaximaleNulleRefusee() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new WebhookProperties(LONG_T, LONG_F, DataSize.ofBytes(0), false));
    }

    // --- Par la liaison Spring, comme au démarrage ---

    @Configuration
    @EnableConfigurationProperties(WebhookProperties.class)
    static class Config {
    }

    private final ApplicationContextRunner contexte = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ConfigurationPropertiesAutoConfiguration.class))
            .withUserConfiguration(Config.class);

    /** Les valeurs par défaut de application.yml, sans variable d'environnement : refus de démarrer. */
    @Test
    void demarrageRefuseAvecLesValeursParDefautDeProduction() {
        contexte.withPropertyValues("nexuspay.webhooks.tmoney-secret=dev-tmoney-secret",
                        "nexuspay.webhooks.flooz-secret=dev-flooz-secret")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void demarrageAccepteAvecLeDrapeauOuDeVraisSecrets() {
        contexte.withPropertyValues("nexuspay.webhooks.tmoney-secret=dev-tmoney-secret",
                        "nexuspay.webhooks.flooz-secret=dev-flooz-secret",
                        "nexuspay.webhooks.allow-dev-secrets=true")
                .run(ctx -> assertThat(ctx).hasNotFailed());
        contexte.withPropertyValues("nexuspay.webhooks.tmoney-secret=" + LONG_T,
                        "nexuspay.webhooks.flooz-secret=" + LONG_F)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(WebhookProperties.class).maxBodyBytes()).isEqualTo(16 * 1024);
                });
    }
}
