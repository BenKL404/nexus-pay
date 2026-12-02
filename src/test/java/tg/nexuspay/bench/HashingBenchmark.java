package tg.nexuspay.bench;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import tg.nexuspay.common.Hashing;

/**
 * Faut-il mettre en cache les {@code MessageDigest} / {@code Mac} de {@link Hashing} ?
 * <p>
 * Compare le code actuel (une instance neuve par appel) à une instance réutilisée par thread
 * ({@code Scope.Thread} : chaque thread de mesure a la sienne, ce que ferait un cache {@code ThreadLocal}).
 * Les entrées ont la taille des vraies : une empreinte de requête, un corps de webhook.
 * <p>
 * Chaque méthode <b>renvoie</b> son résultat : JMH le consomme, ce qui empêche le JIT de supprimer un
 * calcul dont personne n'utilise le résultat — l'erreur classique d'une mesure « à la main ».
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class HashingBenchmark {

    private final String empreinte = "5000|TMONEY|+22890123456|CMD-1042";
    private final byte[] webhook =
            "{\"providerReference\": \"TM-4f1c2a9e-8b7d-4e21-9c3a-1d2e3f4a5b6c\", \"status\": \"SUCCESS\"}"
                    .getBytes(StandardCharsets.UTF_8);

    private MessageDigest digestReutilise;
    private Mac macReutilise;

    @Setup
    public void preparer() throws Exception {
        digestReutilise = MessageDigest.getInstance("SHA-256");
        macReutilise = Mac.getInstance("HmacSHA256");
        macReutilise.init(new SecretKeySpec("dev-tmoney-secret".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
    }

    @Benchmark
    public String sha256_instanceNeuve() {
        return Hashing.sha256Hex(empreinte);
    }

    @Benchmark
    public String sha256_instanceReutilisee() {
        return HexFormat.of().formatHex(digestReutilise.digest(empreinte.getBytes(StandardCharsets.UTF_8)));
    }

    @Benchmark
    public String hmac_instanceNeuve() {
        return Hashing.hmacSha256Hex("dev-tmoney-secret", webhook);
    }

    @Benchmark
    public String hmac_instanceReutilisee() {
        return HexFormat.of().formatHex(macReutilise.doFinal(webhook));
    }
}
