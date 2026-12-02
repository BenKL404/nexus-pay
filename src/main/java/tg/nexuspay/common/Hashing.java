package tg.nexuspay.common;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Utilitaires de hachage et de signature.
 * <p>
 * <b>Une instance de {@code MessageDigest} / {@code Mac} par appel, volontairement.</b>
 * <ul>
 *   <li>Ces classes ne sont pas sûres entre threads. Avec un {@code MessageDigest} statique partagé,
 *       {@code Exercice8HachageTest} plante à chaque passage ({@code ArrayIndexOutOfBoundsException} dans le
 *       tampon interne de 64 octets).</li>
 *   <li>Le gain d'un cache a été mesuré avec JMH ({@code HashingBenchmark}, chantier 8) : SHA-256 150 ns
 *       contre 124 ns, HMAC 832 ns contre 268 ns. Moins d'une demi-microseconde par requête, quand une
 *       requête coûte des millisecondes en base. Et un cache {@code ThreadLocal} ne réutiliserait rien
 *       si les requêtes tournent sur des threads virtuels, créés à chaque fois.</li>
 * </ul>
 * Ne pas « optimiser » sans refaire la mesure.
 */
public final class Hashing {

    private Hashing() {
    }

    public static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String hmacSha256Hex(String secret, byte[] payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(payload));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Comparaison en temps constant, pour ne pas laisser deviner une signature par mesure du temps de réponse.
     */
    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
