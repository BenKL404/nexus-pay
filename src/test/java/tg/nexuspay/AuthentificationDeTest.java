package tg.nexuspay;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcBuilderCustomizer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Ajoute la clé d'API du marchand de test A à <em>toutes</em> les requêtes MockMvc de la classe qui
 * l'importe ({@code @Import(AuthentificationDeTest.class)}).
 * <p>
 * Pour une requête précise, un en-tête {@code Authorization} explicite remplace celui-ci (MockMvc
 * n'ajoute un en-tête par défaut que s'il est absent). Pour tester l'absence de clé, il faut un
 * {@code MockMvc} construit sans cette configuration (voir {@code AuthentificationTest}).
 * <p>
 * Import explicite plutôt que détection automatique : une configuration de test découverte par le scan
 * s'appliquerait à tous les tests sans qu'on le voie en les lisant.
 */
@TestConfiguration
public class AuthentificationDeTest {

    @Bean
    MockMvcBuilderCustomizer cleApiDuMarchandA() {
        return builder -> builder.defaultRequest(get("/").header("Authorization", MarchandsDeTest.bearer(MarchandsDeTest.CLE_A)));
    }
}
