package tg.nexuspay.postgres;

import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;

/**
 * Un PostgreSQL 16 dans Docker, la base de production — et non H2 qui l'imite.
 * <p>
 * Importé par {@code @ImportTestcontainers(PostgresConteneur.class)}. Le champ est statique : le conteneur
 * démarre une seule fois pour toutes les classes qui l'importent, puis Testcontainers l'arrête à la fin.
 * <p>
 * {@link ServiceConnection} fournit à Spring l'URL, l'utilisateur et le mot de passe du conteneur ; ils
 * l'emportent sur {@code spring.datasource.*} de {@code application.properties} (qui pointe vers H2).
 * <p>
 * Même version majeure que {@code docker-compose.yml} : tester sur la base qu'on exploite.
 */
public interface PostgresConteneur {

    @Container
    @ServiceConnection
    PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");
}
