package tg.nexuspay.postgres;

import org.springframework.boot.testcontainers.context.ImportTestcontainers;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Rejoue sur PostgreSQL les tests de {@link tg.nexuspay.RemboursementTest} : verrou {@code FOR UPDATE} sur le
 * paiement sous demandes simultanées, migration de la contrainte d'unicité des notifications.
 */
@Testcontainers(disabledWithoutDocker = true)
@ImportTestcontainers(PostgresConteneur.class)
class RemboursementPostgresTest extends tg.nexuspay.RemboursementTest implements SurPostgres {
}
