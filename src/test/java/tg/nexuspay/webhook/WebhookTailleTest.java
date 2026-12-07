package tg.nexuspay.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import tg.nexuspay.api.WebhookController;
import tg.nexuspay.common.Hashing;

/**
 * La route des webhooks est ouverte à tous et la signature ne se vérifie qu'une fois le corps lu : sa
 * lecture doit être bornée. Vrai serveur HTTP, parce que MockMvc annonce toujours la longueur du corps et
 * ne peut pas envoyer un corps par morceaux (sans {@code Content-Length}).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WebhookTailleTest {

    @LocalServerPort
    int port;

    @Autowired
    WebhookProperties properties;

    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    private byte[] corps(int taille) {
        byte[] corps = new byte[taille];
        Arrays.fill(corps, (byte) ' ');
        corps[0] = '{';
        corps[taille - 1] = '}';
        return corps;
    }

    private HttpResponse<String> envoyer(HttpRequest.BodyPublisher publication, byte[] corps) throws Exception {
        HttpRequest requete = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/webhooks/tmoney"))
                .header("Content-Type", "application/json")
                // Signature valide : le refus ne doit pas venir d'elle.
                .header(WebhookController.SIGNATURE_HEADER,
                        Hashing.hmacSha256Hex(properties.secretFor(tg.nexuspay.provider.ProviderCode.TMONEY), corps))
                .POST(publication)
                .build();
        return client.send(requete, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void corpsTropGrandAnnonceRefuseEn413() throws Exception {
        byte[] corps = corps(properties.maxBodyBytes() + 1);
        HttpResponse<String> reponse = envoyer(HttpRequest.BodyPublishers.ofByteArray(corps), corps);
        assertThat(reponse.statusCode()).isEqualTo(413);
        assertThat(reponse.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(reponse.body()).contains("\"code\":\"PAYLOAD_TOO_LARGE\"");
    }

    /** Sans longueur annoncée : la lecture s'arrête au premier octet de trop. */
    @Test
    void corpsTropGrandParMorceauxRefuseEn413() throws Exception {
        byte[] corps = corps(properties.maxBodyBytes() + 1);
        HttpResponse<String> reponse = envoyer(
                HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(corps)), corps);
        assertThat(reponse.statusCode()).isEqualTo(413);
        assertThat(reponse.body()).contains("\"code\":\"PAYLOAD_TOO_LARGE\"");
    }

    /** La limite est incluse : un corps de la taille maximale est lu, puis refusé parce que ce n'est pas un webhook. */
    @Test
    void corpsALaTailleMaximaleAccepte() throws Exception {
        byte[] corps = corps(properties.maxBodyBytes());
        HttpResponse<String> annonce = envoyer(HttpRequest.BodyPublishers.ofByteArray(corps), corps);
        HttpResponse<String> morceaux = envoyer(
                HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(corps)), corps);
        for (HttpResponse<String> reponse : java.util.List.of(annonce, morceaux)) {
            assertThat(reponse.statusCode()).isEqualTo(400);
            assertThat(reponse.body()).contains("\"code\":\"INVALID_WEBHOOK\"");
        }
    }
}
