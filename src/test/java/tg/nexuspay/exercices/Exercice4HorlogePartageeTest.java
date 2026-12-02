package tg.nexuspay.exercices;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.RepeatedTest;

/**
 * Chantier 4, seconde partie — une {@link TestClock} partagée entre threads.
 * <p>
 * 10 000 threads virtuels avancent chacun l'horloge d'une seconde, tous en même temps. À la fin,
 * l'horloge doit avoir avancé d'exactement 10 000 secondes.
 */
class Exercice4HorlogePartageeTest {

    private static final int THREADS = 10_000;
    private static final Instant T0 = Instant.parse("2026-12-01T10:00:00Z");

    @RepeatedTest(5)
    void aucuneSecondeNEstPerdueQuandDixMilleThreadsAvancentLHorloge() throws Exception {
        TestClock horloge = TestClock.at(T0);
        CountDownLatch depart = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < THREADS; i++) {
                executor.submit(() -> {
                    depart.await();
                    horloge.avance(Duration.ofSeconds(1));
                    return null;
                });
            }
            depart.countDown();
        }

        long avancee = Duration.between(T0, horloge.instant()).toSeconds();
        System.out.println("[chantier 4] horloge partagee : " + avancee + " s sur " + THREADS);
        assertThat(avancee).isEqualTo(THREADS);
    }
}
