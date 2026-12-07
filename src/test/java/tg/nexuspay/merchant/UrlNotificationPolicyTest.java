package tg.nexuspay.merchant;

import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Une URL de notification ne doit pas faire envoyer de requête vers un service interne (SSRF). Uniquement des
 * adresses littérales et {@code localhost} (résolu par {@code /etc/hosts}) : aucun appel au DNS.
 */
class UrlNotificationPolicyTest {

    private final UrlNotificationPolicy production = new UrlNotificationPolicy(false);
    private final UrlNotificationPolicy developpement = new UrlNotificationPolicy(true);

    /**
     * Formes d'écriture comprises. {@code InetAddress} lit « 2130706433 » et « 127.1 » comme 127.0.0.1, mais
     * {@code java.net.URI} n'y voit pas d'hôte (dernier libellé numérique) : refusées comme mal formées, et le
     * client HTTP ne pourrait pas les joindre non plus.
     */
    private static final List<String> INTERNES = List.of(
            "https://127.0.0.1/n", "https://127.1/n", "https://2130706433/n", "https://localhost:8443/n",
            "https://0.0.0.0/n", "https://10.1.2.3/n", "https://172.16.0.1/n", "https://172.31.255.255/n",
            "https://192.168.1.1/n", "https://169.254.169.254/latest/meta-data", "https://100.64.0.1/n",
            "https://198.18.0.1/n", "https://224.0.0.1/n", "https://255.255.255.255/n",
            "https://[::1]/n", "https://[::]/n", "https://[fd00::1]/n", "https://[fe80::1]/n",
            "https://[::ffff:127.0.0.1]/n", "https://[::ffff:a9fe:a9fe]/n", "https://[64:ff9b::a9fe:a9fe]/n",
            "https://[::7f00:1]/n");

    private static final List<String> PUBLIQUES = List.of(
            "https://8.8.8.8/n", "https://172.32.0.1/n", "https://100.128.0.1/n", "https://[2606:4700::1111]/n",
            "https://[64:ff9b::808:808]/n");

    @Test
    void adressesInternesRefuseesAvantEnvoiEtALEnregistrement() {
        for (String url : INTERNES) {
            assertThatThrownBy(() -> production.verifierAvantEnvoi(url)).as(url)
                    .isInstanceOf(UrlNotificationPolicy.UrlRefusee.class);
            assertThatThrownBy(() -> production.verifierEnregistrement(url)).as(url)
                    .isInstanceOf(UrlNotificationPolicy.UrlRefusee.class);
        }
    }

    @Test
    void leRefusNommeLAdresseInterne() {
        assertThatThrownBy(() -> production.verifierAvantEnvoi("https://169.254.169.254/latest/meta-data"))
                .hasMessageContaining("adresse interne");
        assertThatThrownBy(() -> production.verifierEnregistrement("https://localhost/n"))
                .hasMessageContaining("adresse interne");
    }

    @Test
    void adressesPubliquesAcceptees() {
        for (String url : PUBLIQUES) {
            assertThatNoException().as(url).isThrownBy(() -> production.verifierAvantEnvoi(url));
            assertThatNoException().as(url).isThrownBy(() -> production.verifierEnregistrement(url));
        }
    }

    @Test
    void httpRefuse() {
        assertThatThrownBy(() -> production.verifierEnregistrement("http://8.8.8.8/n"))
                .hasMessageContaining("https");
        assertThatThrownBy(() -> production.verifierAvantEnvoi("http://8.8.8.8/n"))
                .hasMessageContaining("https");
    }

    /** Hôte pas encore déclaré : accepté à l'enregistrement, refusé à l'envoi tant qu'il ne se résout pas. */
    @Test
    void hoteInconnu() {
        String url = "https://nexuspay-test.invalid/n";
        assertThatNoException().isThrownBy(() -> production.verifierEnregistrement(url));
        assertThatThrownBy(() -> production.verifierAvantEnvoi(url)).hasMessageContaining("introuvable");
    }

    /** Une URL peut porter un jeton : le message ne la recopie jamais. */
    @Test
    void leMessageNeRecopiePasLURL() {
        assertThatThrownBy(() -> production.verifierAvantEnvoi("https://127.0.0.1/n?jeton=secret123"))
                .message().doesNotContain("secret123").doesNotContain("127.0.0.1");
    }

    @Test
    void enDeveloppementToutEstAccepteSaufUneURLMalFormee() {
        for (String url : List.of("http://127.0.0.1:8090/", "https://169.254.169.254/", "http://localhost/")) {
            assertThatNoException().as(url).isThrownBy(() -> developpement.verifierAvantEnvoi(url));
            assertThatNoException().as(url).isThrownBy(() -> developpement.verifierEnregistrement(url));
        }
        for (String url : List.of("ftp://8.8.8.8", "pas une url", "https:///sans-hote")) {
            assertThatThrownBy(() -> developpement.verifierEnregistrement(url)).as(url)
                    .isInstanceOf(UrlNotificationPolicy.UrlRefusee.class);
        }
    }
}
