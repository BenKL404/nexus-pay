package tg.nexuspay.postgres;

import org.springframework.boot.testcontainers.context.ImportTestcontainers;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Rejoue sur PostgreSQL les tests de {@link tg.nexuspay.WebhookAnticipeTest} : mise de côté, rejeu,
 * réconciliations concurrentes. C'est sur ces points que PostgreSQL et H2 diffèrent (une violation de
 * contrainte invalide toute la transaction sur PostgreSQL, pas sur H2).
 */
@Testcontainers(disabledWithoutDocker = true)
@ImportTestcontainers(PostgresConteneur.class)
class WebhookAnticipePostgresTest extends tg.nexuspay.WebhookAnticipeTest implements SurPostgres {
}
