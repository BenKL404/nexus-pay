package tg.nexuspay.merchant;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Destinations autorisées pour les notifications aux marchands : {@code https} vers une adresse publique.
 * <p>
 * Nexus Pay envoie des requêtes {@code POST} vers une URL fournie de l'extérieur, depuis son propre réseau. Sans
 * ce contrôle, une URL de notification pourrait viser un service interne (base, supervision sur 8081, service de
 * métadonnées du cloud en {@code 169.254.169.254}) : contrefaçon de requête côté serveur (SSRF).
 * <p>
 * Deux contrôles :
 * <ul>
 *   <li><b>à l'enregistrement</b> ({@link #verifierEnregistrement}) : schéma, et adresses de l'hôte s'il se
 *       résout déjà (un hôte encore inconnu est accepté : il peut être créé plus tard) ;</li>
 *   <li><b>avant chaque envoi</b> ({@link #verifierAvantEnvoi}) : l'hôte est résolu et <em>toutes</em> ses
 *       adresses doivent être publiques. Un nom peut changer de résolution après l'enregistrement.</li>
 * </ul>
 * Limite connue : le client HTTP résout l'hôte une seconde fois. Les deux résolutions passent par le cache de
 * la JVM (30 s par défaut pour une réponse positive), ce qui réduit fortement la fenêtre d'un « DNS
 * rebinding » sans la fermer. Le filtrage du trafic sortant au niveau du réseau reste la vraie défense.
 * <p>
 * {@code nexuspay.notifications.allow-insecure-urls=true} (profil {@code dev}, tests) lève les deux contrôles :
 * les récepteurs d'exemple du guide écoutent en {@code http://127.0.0.1}. Jamais en production.
 */
@Component
public class UrlNotificationPolicy {

    /** Refus d'une destination. Le message ne recopie jamais l'URL, qui peut porter un jeton. */
    public static class UrlRefusee extends IllegalArgumentException {
        UrlRefusee(String message) {
            super(message);
        }
    }

    private static final String URL_COMPLETE = "L'URL de notification doit être une URL http(s) complète.";

    private final boolean autoriserNonSures;

    public UrlNotificationPolicy(@Value("${nexuspay.notifications.allow-insecure-urls:false}") boolean autoriserNonSures) {
        this.autoriserNonSures = autoriserNonSures;
    }

    /** À la création du compte ou au changement d'URL. */
    public URI verifierEnregistrement(String url) {
        URI uri = analyser(url);
        if (url.length() > 500) {
            throw new UrlRefusee("L'URL de notification ne doit pas dépasser 500 caractères.");
        }
        if (autoriserNonSures) {
            return uri;
        }
        exigerHttps(uri);
        try {
            exigerPubliques(InetAddress.getAllByName(uri.getHost()));
        } catch (UnknownHostException e) {
            // Hôte pas encore déclaré : accepté, le contrôle avant envoi s'appliquera.
        }
        return uri;
    }

    /** Juste avant d'envoyer : résout l'hôte maintenant. */
    public void verifierAvantEnvoi(String url) {
        URI uri = analyser(url);
        if (autoriserNonSures) {
            return;
        }
        exigerHttps(uri);
        try {
            exigerPubliques(InetAddress.getAllByName(uri.getHost()));
        } catch (UnknownHostException e) {
            throw new UrlRefusee("Hôte de l'URL de notification introuvable.");
        }
    }

    private static URI analyser(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new UrlRefusee(URL_COMPLETE);
        }
        if (!"https".equals(uri.getScheme()) && !"http".equals(uri.getScheme()) || uri.getHost() == null) {
            throw new UrlRefusee(URL_COMPLETE);
        }
        return uri;
    }

    private static void exigerHttps(URI uri) {
        if (!"https".equals(uri.getScheme())) {
            throw new UrlRefusee("L'URL de notification doit être en https.");
        }
    }

    private static void exigerPubliques(InetAddress[] adresses) {
        if (Arrays.stream(adresses).anyMatch(UrlNotificationPolicy::interne)) {
            throw new UrlRefusee("L'URL de notification désigne une adresse interne (boucle locale, réseau privé, "
                    + "lien local ou réservée).");
        }
    }

    /** Adresse non routable sur Internet, ou qui désigne la machine ou son réseau. */
    static boolean interne(InetAddress a) {
        if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress()
                || a.isMulticastAddress()) {
            return true; // 0.0.0.0, 127/8, ::1, 169.254/16 (métadonnées cloud), fe80::/10, 10/8, 172.16/12, 192.168/16
        }
        byte[] b = a.getAddress();
        if (a instanceof Inet4Address) {
            return ipv4Reservee(b);
        }
        if ((b[0] & 0xfe) == 0xfc) {
            return true; // fc00::/7, adresses uniques locales (isSiteLocalAddress ne couvre que fec0::/10)
        }
        // Une adresse IPv4 cachée dans une IPv6 : NAT64 (64:ff9b::/96) ou « compatible IPv4 » (::a.b.c.d).
        // (::ffff:a.b.c.d est déjà convertie en Inet4Address par la JVM.) Les « compatibles IPv4 », obsolètes, sont
        // toutes refusées.
        boolean nat64 = b[0] == 0x00 && b[1] == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b
                && Arrays.equals(b, 4, 12, new byte[8], 0, 8);
        boolean compatible = Arrays.equals(b, 0, 12, new byte[12], 0, 12);
        return compatible || nat64 && ipv4Reservee(Arrays.copyOfRange(b, 12, 16));
    }

    private static boolean ipv4Reservee(byte[] b) {
        int o0 = b[0] & 0xff;
        int o1 = b[1] & 0xff;
        return o0 == 0 || o0 == 10 || o0 == 127                     // « ce réseau », privé, boucle locale
                || o0 == 100 && (o1 & 0xc0) == 64                    // 100.64/10, NAT des opérateurs
                || o0 == 169 && o1 == 254                             // lien local, métadonnées cloud
                || o0 == 172 && (o1 & 0xf0) == 16                     // 172.16/12
                || o0 == 192 && o1 == 168                             // 192.168/16
                || o0 == 192 && o1 == 0 && (b[2] & 0xff) == 0         // 192.0.0/24, protocole IETF
                || o0 == 198 && (o1 & 0xfe) == 18                     // 198.18/15, bancs d'essai
                || o0 >= 224;                                          // multidiffusion, réservé, diffusion
    }
}
