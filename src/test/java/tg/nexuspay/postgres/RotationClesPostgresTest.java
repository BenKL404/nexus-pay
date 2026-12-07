package tg.nexuspay.postgres;

import org.springframework.boot.testcontainers.context.ImportTestcontainers;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Rejoue sur PostgreSQL les tests de {@link tg.nexuspay.RotationClesTest}, dont la migration {@code V10} (reprise des
 * clés existantes et suppression des colonnes de {@code merchants}) et la mise à jour conditionnelle des dates
 * d'expiration.
 */
@Testcontainers(disabledWithoutDocker = true)
@ImportTestcontainers(PostgresConteneur.class)
class RotationClesPostgresTest extends tg.nexuspay.RotationClesTest implements SurPostgres {
}
