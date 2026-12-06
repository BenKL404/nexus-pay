package tg.nexuspay.postgres;

import org.springframework.boot.testcontainers.context.ImportTestcontainers;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Rejoue sur PostgreSQL les tests de {@link tg.nexuspay.NotificationTest}. */
@Testcontainers(disabledWithoutDocker = true)
@ImportTestcontainers(PostgresConteneur.class)
class NotificationPostgresTest extends tg.nexuspay.NotificationTest implements SurPostgres {
}
