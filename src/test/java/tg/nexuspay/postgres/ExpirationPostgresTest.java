package tg.nexuspay.postgres;

import org.springframework.boot.testcontainers.context.ImportTestcontainers;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Rejoue sur PostgreSQL les tests de {@link tg.nexuspay.ExpirationTest}, en particulier la course entre
 * expiration et validation : le verrou optimiste et la transaction séparée de l'anomalie dépendent du
 * comportement réel de la base.
 */
@Testcontainers(disabledWithoutDocker = true)
@ImportTestcontainers(PostgresConteneur.class)
class ExpirationPostgresTest extends tg.nexuspay.ExpirationTest implements SurPostgres {
}
