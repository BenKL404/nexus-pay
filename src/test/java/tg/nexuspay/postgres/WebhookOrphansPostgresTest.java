package tg.nexuspay.postgres;

import org.springframework.boot.testcontainers.context.ImportTestcontainers;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Rejoue sur PostgreSQL les tests de {@link tg.nexuspay.WebhookOrphansTest} : le second archivage d'une même
 * référence vérifie qu'aucune contrainte n'invalide la transaction (H2 laisserait continuer).
 */
@Testcontainers(disabledWithoutDocker = true)
@ImportTestcontainers(PostgresConteneur.class)
class WebhookOrphansPostgresTest extends tg.nexuspay.WebhookOrphansTest implements SurPostgres {
}
