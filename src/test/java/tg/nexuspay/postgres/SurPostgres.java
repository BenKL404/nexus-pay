package tg.nexuspay.postgres;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Garde-fou : la classe qui l'implémente tourne bien sur PostgreSQL 16, et pas sur H2.
 * <p>
 * Sans lui, un {@code @ServiceConnection} ignoré laisserait la configuration H2 de
 * {@code application.properties} prendre le relais, et ces tests repasseraient en silence ce que les
 * tests H2 vérifient déjà.
 * <p>
 * Une méthode {@code @Test default} dans une interface : JUnit 5 l'exécute pour chaque classe qui
 * l'implémente. Le paramètre {@code @Autowired} est fourni par l'extension Spring.
 */
public interface SurPostgres {

    @Test
    default void laBaseEstBienPostgreSQL16(@Autowired DataSource dataSource) throws Exception {
        try (Connection c = dataSource.getConnection()) {
            DatabaseMetaData meta = c.getMetaData();
            assertThat(meta.getDatabaseProductName()).isEqualTo("PostgreSQL");
            assertThat(meta.getDatabaseMajorVersion()).isEqualTo(16);
        }
    }
}
