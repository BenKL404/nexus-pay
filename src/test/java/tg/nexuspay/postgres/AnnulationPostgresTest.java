package tg.nexuspay.postgres;

import org.springframework.boot.testcontainers.context.ImportTestcontainers;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Rejoue sur PostgreSQL les tests de {@link tg.nexuspay.AnnulationTest} (verrous et UPDATE conditionnels de l'outbox). */
@Testcontainers(disabledWithoutDocker = true)
@ImportTestcontainers(PostgresConteneur.class)
class AnnulationPostgresTest extends tg.nexuspay.AnnulationTest implements SurPostgres {
}
