package tg.nexuspay.postgres;

import org.springframework.boot.testcontainers.context.ImportTestcontainers;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Rejoue sur PostgreSQL les tests de {@link tg.nexuspay.RapprochementTest} : le verrou {@code SELECT … FOR UPDATE}
 * sur la ligne d'exécution et la création concurrente de cette ligne (une violation de clé primaire invalide toute
 * la transaction PostgreSQL, d'où sa transaction séparée).
 */
@Testcontainers(disabledWithoutDocker = true)
@ImportTestcontainers(PostgresConteneur.class)
class RapprochementPostgresTest extends tg.nexuspay.RapprochementTest implements SurPostgres {
}
