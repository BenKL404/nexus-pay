package tg.nexuspay.exercices;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import tg.nexuspay.common.Hashing;

/**
 * Chantier 8 — {@link Hashing} sous concurrence.
 * <p>
 * {@code MessageDigest} et {@code Mac} ne sont <b>pas</b> sûrs entre threads : ils accumulent les
 * octets dans un état interne entre {@code update} et {@code digest}. {@code Hashing} en crée donc une
 * instance par appel. Ce test calcule 20 000 empreintes en parallèle et les compare aux mêmes calculs
 * faits d'abord sur un seul thread.
 * <p>
 * Vérifié par sabotage : avec un {@code MessageDigest} statique partagé, ce test échoue (voir
 * EXERCICES.md pour les chiffres).
 */
class Exercice8HachageTest {

    private static final int CALCULS = 20_000;

    @Test
    void lesEmpreintesCalculeesEnParalleleSontExactes() throws Exception {
        List<String> entrees = new ArrayList<>(CALCULS);
        List<String> sha = new ArrayList<>(CALCULS);
        List<String> hmac = new ArrayList<>(CALCULS);
        for (int i = 0; i < CALCULS; i++) {
            String e = "5000|TMONEY|+22890123456|CMD-" + i;
            entrees.add(e);
            sha.add(Hashing.sha256Hex(e));
            hmac.add(Hashing.hmacSha256Hex("secret", e.getBytes(StandardCharsets.UTF_8)));
        }

        CountDownLatch depart = new CountDownLatch(1);
        List<Future<Boolean>> futurs = new ArrayList<>(CALCULS);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < CALCULS; i++) {
                int n = i;
                futurs.add(executor.submit(() -> {
                    depart.await();
                    String e = entrees.get(n);
                    return Hashing.sha256Hex(e).equals(sha.get(n))
                            && Hashing.hmacSha256Hex("secret", e.getBytes(StandardCharsets.UTF_8)).equals(hmac.get(n));
                }));
            }
            depart.countDown();
        }

        long fausses = 0;
        for (Future<Boolean> f : futurs) {
            if (!f.get()) {
                fausses++;
            }
        }
        assertThat(fausses).as("empreintes fausses sur " + CALCULS).isZero();
    }
}
