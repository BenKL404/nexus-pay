package tg.nexuspay.postgres;

import org.springframework.boot.testcontainers.context.ImportTestcontainers;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Rejoue sur PostgreSQL les tests de {@link tg.nexuspay.AuthentificationTest}, notamment la clé
 * d'idempotence composée (marchand, clé) introduite par la migration V5.
 */
@Testcontainers(disabledWithoutDocker = true)
@ImportTestcontainers(PostgresConteneur.class)
class AuthentificationPostgresTest extends tg.nexuspay.AuthentificationTest implements SurPostgres {
}
