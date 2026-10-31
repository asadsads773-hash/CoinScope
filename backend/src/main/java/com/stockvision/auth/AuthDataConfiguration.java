package com.stockvision.auth;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManagerFactory;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.session.jdbc.config.annotation.SpringSessionDataSource;
import org.springframework.session.jdbc.config.annotation.SpringSessionTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;

/** Research data may use a different DB, while both API instances share login identities/sessions. */
@Configuration(proxyBeanMethods = false)
public class AuthDataConfiguration {
    @Bean @Primary @ConfigurationProperties("spring.datasource.hikari")
    DataSource dataSource(DataSourceProperties properties) {
        return properties.initializeDataSourceBuilder().type(HikariDataSource.class).build();
    }

    @Bean @SpringSessionDataSource
    DataSource authDataSource(@Value("${coinscope.auth.datasource.url}") String url,
            @Value("${coinscope.auth.datasource.username}") String username,
            @Value("${coinscope.auth.datasource.password}") String password) {
        var source = new HikariDataSource();
        source.setJdbcUrl(url); source.setUsername(username); source.setPassword(password);
        source.setMaximumPoolSize(5); source.setMinimumIdle(1); source.setPoolName("coinscope-auth");
        initializeSessionSchema(new JdbcTemplate(source));
        return source;
    }

    @Bean @Primary
    JdbcTemplate jdbcTemplate(@Qualifier("dataSource") DataSource source) { return new JdbcTemplate(source); }

    @Bean
    JdbcTemplate authJdbcTemplate(@Qualifier("authDataSource") DataSource source) { return new JdbcTemplate(source); }

    @Bean @Primary
    PlatformTransactionManager transactionManager(EntityManagerFactory factory) { return new JpaTransactionManager(factory); }

    @Bean @SpringSessionTransactionManager
    PlatformTransactionManager authTransactionManager(@Qualifier("authDataSource") DataSource source) {
        return new DataSourceTransactionManager(source);
    }

    private static void initializeSessionSchema(JdbcTemplate jdbc) {
        // MySQL schema from Spring Session, with idempotent additive creation for shared deployments.
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS SPRING_SESSION (
                PRIMARY_ID CHAR(36) NOT NULL PRIMARY KEY,
                SESSION_ID CHAR(36) NOT NULL,
                CREATION_TIME BIGINT NOT NULL,
                LAST_ACCESS_TIME BIGINT NOT NULL,
                MAX_INACTIVE_INTERVAL INT NOT NULL,
                EXPIRY_TIME BIGINT NOT NULL,
                PRINCIPAL_NAME VARCHAR(100),
                UNIQUE INDEX SPRING_SESSION_IX1 (SESSION_ID),
                INDEX SPRING_SESSION_IX2 (EXPIRY_TIME),
                INDEX SPRING_SESSION_IX3 (PRINCIPAL_NAME)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS SPRING_SESSION_ATTRIBUTES (
                SESSION_PRIMARY_ID CHAR(36) NOT NULL,
                ATTRIBUTE_NAME VARCHAR(200) NOT NULL,
                ATTRIBUTE_BYTES BLOB NOT NULL,
                PRIMARY KEY (SESSION_PRIMARY_ID, ATTRIBUTE_NAME),
                FOREIGN KEY (SESSION_PRIMARY_ID) REFERENCES SPRING_SESSION(PRIMARY_ID) ON DELETE CASCADE
            ) ENGINE=InnoDB
            """);
    }
}
