package tg.nexuspay.exercices;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import tg.nexuspay.outbox.OutboxProperties;
import tg.nexuspay.provider.HttpPaymentProvider;
import tg.nexuspay.provider.MockTMoneyProvider;
import tg.nexuspay.provider.OperatorProperties;
import tg.nexuspay.provider.OperatorsConfiguration;
import tg.nexuspay.provider.PaymentProvider;
import tg.nexuspay.provider.ProviderRegistry;

/**
 * Le câblage des opérateurs et ses contrôles au démarrage.
 * <p>
 * {@link ApplicationContextRunner} démarre un mini-contexte avec seulement les classes demandées, en
 * quelques millisecondes, et permet de tester qu'un contexte <em>refuse</em> de démarrer — ce qu'un
 * {@code @SpringBootTest} ne sait pas faire (il échouerait avant d'atteindre le test).
 */
class Exercice6ConfigurationTest {

    @Configuration
    @EnableConfigurationProperties({OperatorProperties.class, OutboxProperties.class})
    static class Proprietes {
    }

    private final ApplicationContextRunner contexte = new ApplicationContextRunner()
            .withUserConfiguration(Proprietes.class, OperatorsConfiguration.class)
            .withBean(ObjectMapper.class);

    @Test
    void parDefautAucunClientHttpNEstCree() {
        contexte.run(ctx -> assertThat(ctx).hasNotFailed().doesNotHaveBean(PaymentProvider.class));
    }

    @Test
    void enModeHttpLeClientEstCree() {
        contexte.withPropertyValues(
                        "nexuspay.operators.tmoney.mode=http",
                        "nexuspay.operators.tmoney.base-url=https://sandbox.example.test")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBeansOfType(PaymentProvider.class).values())
                            .singleElement().isInstanceOf(HttpPaymentProvider.class);
                });
    }

    /** {@code ${TMONEY_BASE_URL:}} sans variable donne une chaîne vide : refusé au démarrage, pas au 1er paiement. */
    @Test
    void uneUrlDeBaseVideEmpecheLeDemarrage() {
        contexte.withPropertyValues("nexuspay.operators.tmoney.mode=http", "nexuspay.operators.tmoney.base-url=")
                .run(ctx -> assertThat(ctx).hasFailed().getFailure()
                        .rootCause().hasMessageContaining("base-url doit être une URL http(s) complète"));
    }

    /** Le bail de l'outbox (30 s par défaut) doit dépasser le délai d'un appel. */
    @Test
    void unDelaiSuperieurAuBailEmpecheLeDemarrage() {
        contexte.withPropertyValues(
                        "nexuspay.operators.flooz.mode=http",
                        "nexuspay.operators.flooz.base-url=https://sandbox.example.test",
                        "nexuspay.operators.flooz.deadline=PT45S")
                .run(ctx -> assertThat(ctx).hasFailed().getFailure()
                        .rootCause().hasMessageContaining("supérieur ou égal au bail"));
    }

    /**
     * Deux adaptateurs pour le même opérateur (par exemple le simulateur resté actif à côté du client
     * HTTP) : sans contrôle, le second écraserait le premier dans la map, en silence.
     */
    @Test
    void deuxAdaptateursPourLeMemeOperateurEmpechentLeDemarrage() {
        assertThatThrownBy(() -> new ProviderRegistry(List.of(new MockTMoneyProvider(), new MockTMoneyProvider())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Deux adaptateurs pour TMONEY");
    }
}
