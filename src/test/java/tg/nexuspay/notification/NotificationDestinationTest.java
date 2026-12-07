package tg.nexuspay.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import tg.nexuspay.exercices.FauxOperateur;
import tg.nexuspay.merchant.UrlNotificationPolicy;

/**
 * La destination est vérifiée avant toute connexion : un marchand à une adresse interne ne reçoit rien. Le
 * second test prouve que, sans le contrôle, ce même marchand aurait bien reçu la requête.
 */
class NotificationDestinationTest {

    private static final FauxOperateur MARCHAND = demarrer();
    private static final NotificationProperties REGLAGES = new NotificationProperties(20, 8, Duration.ofSeconds(10),
            Duration.ofHours(1), Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofSeconds(30));

    private static FauxOperateur demarrer() {
        try {
            return new FauxOperateur();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void arreter() {
        MARCHAND.close();
    }

    private static MerchantNotification notification() {
        return MerchantNotification.create(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "payment.succeeded", "{}", Clock.systemUTC());
    }

    @Test
    void adresseInterneRefuseeSansConnexion() {
        MerchantNotification n = notification();
        MARCHAND.pour(n.getId().toString(), FauxOperateur.repond(204, ""));
        NotificationSender sender = new NotificationSender(REGLAGES, Clock.systemUTC(), new UrlNotificationPolicy(false));

        assertThatThrownBy(() -> sender.envoyer(n, MARCHAND.url() + "/notifications", List.of("secret")))
                .isInstanceOf(NotificationSender.EchecEnvoi.class)
                .hasMessageStartingWith("destination refusée");
        assertThat(MARCHAND.recuesPour(n.getId().toString())).isEmpty();
    }

    @Test
    void sansLeControleLaRequeteSeraitPartie() {
        MerchantNotification n = notification();
        MARCHAND.pour(n.getId().toString(), FauxOperateur.repond(204, ""));
        NotificationSender sender = new NotificationSender(REGLAGES, Clock.systemUTC(), new UrlNotificationPolicy(true));

        sender.envoyer(n, MARCHAND.url() + "/notifications", List.of("secret"));
        assertThat(MARCHAND.recuesPour(n.getId().toString())).hasSize(1);
    }
}
