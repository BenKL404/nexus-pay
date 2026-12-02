package tg.nexuspay.postgres;

import org.springframework.boot.testcontainers.context.ImportTestcontainers;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Rejoue sur PostgreSQL tous les tests de {@link tg.nexuspay.PaymentApiTest} : l'API (création, rejeu, webhooks, audit).
 * <p>
 * Héritage plutôt que copie : chaque méthode de test du parent est exécutée ici, seule la base change.
 * Les comportements de verrouillage et d'isolation diffèrent entre H2 et PostgreSQL ; ce sont justement
 * eux que ces tests mettent à l'épreuve.
 * <p>
 * Ignoré, et non en échec, si Docker n'est pas disponible.
 */
@Testcontainers(disabledWithoutDocker = true)
@ImportTestcontainers(PostgresConteneur.class)
class PaymentApiPostgresTest extends tg.nexuspay.PaymentApiTest implements SurPostgres {
}
