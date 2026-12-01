package tg.nexuspay.exercices;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * En production, l'horloge vient d'un bean. Ce test vérifie qu'il existe et qu'il est en UTC.
 * <p>
 * Pourquoi un fichier à part plutôt qu'une classe imbriquée dans {@code Exercice1ClockTest} ?
 * Parce que Surefire ne découvre que les classes dont le nom correspond à ses motifs
 * ({@code *Test}, {@code Test*}, {@code *Tests}, {@code *TestCase}). Une classe statique imbriquée
 * aurait compilé sans jamais être exécutée — un test fantôme, pire que pas de test.
 */
@SpringBootTest
class HorlogeBeanTest {

    @Autowired
    Clock horloge;

    @Test
    void leContexteExposeUneHorlogeEnUtc() {
        assertThat(horloge).isNotNull();
        assertThat(horloge.getZone()).isEqualTo(ZoneOffset.UTC);
    }
}
