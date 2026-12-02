package tg.nexuspay.postgres;

import org.springframework.boot.testcontainers.context.ImportTestcontainers;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Rejoue sur PostgreSQL tous les tests de {@link tg.nexuspay.exercices.Exercice4ConcurrenceTest} : l'idempotence sous 20 requêtes simultanées.
 * <p>
 * Héritage plutôt que copie : chaque méthode de test du parent est exécutée ici, seule la base change.
 * Les comportements de verrouillage et d'isolation diffèrent entre H2 et PostgreSQL ; ce sont justement
 * eux que ces tests mettent à l'épreuve.
 * <p>
 * Ignoré, et non en échec, si Docker n'est pas disponible.
 */
@Testcontainers(disabledWithoutDocker = true)
@ImportTestcontainers(PostgresConteneur.class)
class ConcurrencePostgresTest extends tg.nexuspay.exercices.Exercice4ConcurrenceTest implements SurPostgres {
}
