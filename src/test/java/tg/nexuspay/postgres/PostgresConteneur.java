package tg.nexuspay.postgres;

import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;

/**
 * Un PostgreSQL 16 dans Docker, la base de production — et non H2 qui l'imite.
 * <p>
 * Importé par {@code @ImportTestcontainers(PostgresConteneur.class)}. Le champ est statique : le conteneur
 * démarre une seule fois pour toutes les classes qui l'importent.
 * <p>
 * <b>Il n'est jamais arrêté avant la fin de la JVM</b> ({@link ConteneurPartage#stop()} ne fait rien ; Ryuk, le
 * conteneur compagnon de Testcontainers, le supprime à la fin). Sans cela, il était arrêté puis redémarré sur un
 * <em>autre port</em> dès qu'un contexte Spring se fermait (Spring Boot gère le conteneur importé comme un bean) :
 * c'est le cas de {@code NotificationTest}, en {@code @DirtiesContext}. Or Spring met en cache les contextes de
 * test, et deux classes de configuration identique en partagent un : celui-ci pointait encore vers l'ancien port.
 * Constaté avec {@code AnnulationPostgresTest}, créé avant la fermeture, puis réutilisé après par
 * {@code WebhookAnticipePostgresTest} : « Connection refused » sur ses 8 tests.
 * <p>
 * {@link ServiceConnection} fournit à Spring l'URL, l'utilisateur et le mot de passe du conteneur ; ils
 * l'emportent sur {@code spring.datasource.*} de {@code application.properties} (qui pointe vers H2).
 * <p>
 * Même version majeure que {@code docker-compose.yml} : tester sur la base qu'on exploite.
 */
public interface PostgresConteneur {

    @Container
    @ServiceConnection
    ConteneurPartage POSTGRES = new ConteneurPartage();

    /** PostgreSQL 16 qu'aucune classe ni aucun contexte de test ne peut arrêter. */
    final class ConteneurPartage extends PostgreSQLContainer<ConteneurPartage> {

        ConteneurPartage() {
            super("postgres:16");
        }

        @Override
        public void stop() {
            // Volontairement vide : voir la Javadoc de PostgresConteneur.
        }
    }
}
