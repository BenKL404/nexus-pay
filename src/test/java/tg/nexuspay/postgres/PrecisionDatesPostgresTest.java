package tg.nexuspay.postgres;

import org.springframework.boot.testcontainers.context.ImportTestcontainers;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Rejoue {@link tg.nexuspay.PrecisionDatesTest} sur PostgreSQL, qui arrondit (et non tronque) à la microseconde. */
@Testcontainers(disabledWithoutDocker = true)
@ImportTestcontainers(PostgresConteneur.class)
class PrecisionDatesPostgresTest extends tg.nexuspay.PrecisionDatesTest implements SurPostgres {
}
