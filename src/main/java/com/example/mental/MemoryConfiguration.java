package com.example.mental;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@Profile("mysql-memory")
@EnableScheduling
class MemoryConfiguration {
    @Bean
    org.springframework.boot.actuate.health.HealthIndicator conversationDatabase(javax.sql.DataSource pool) {
        return () -> {
            try (var connection = pool.getConnection()) {
                return connection.isValid(2) ? org.springframework.boot.actuate.health.Health.up().build()
                    : org.springframework.boot.actuate.health.Health.down().build();
            } catch (java.sql.SQLException e) {
                return org.springframework.boot.actuate.health.Health.down().build();
            }
        };
    }

    @Bean(destroyMethod = "close")
    HikariDataSource memoryDataSource(@Value("${MEMORY_MYSQL_URL}") String url,
                                      @Value("${MEMORY_MYSQL_USER}") String user,
                                      @Value("${MEMORY_MYSQL_PASSWORD}") String password,
                                      @Value("${MEMORY_MIGRATE:true}") boolean migrateOnStart) {
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(8);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(3000);
        config.addDataSourceProperty("connectTimeout", 3000);
        config.addDataSourceProperty("socketTimeout", 5000);
        var pool = new HikariDataSource(config);
        try {
            if (migrateOnStart) migrate(pool);
            return pool;
        } catch (RuntimeException e) {
            pool.close();
            throw e;
        }
    }

    static void migrate(javax.sql.DataSource pool) {
        Flyway.configure().dataSource(pool).locations("classpath:db/migration/memory")
            .baselineOnMigrate(true).baselineVersion("0").load().migrate();
    }
}
