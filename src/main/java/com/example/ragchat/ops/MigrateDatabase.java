package com.example.ragchat.ops;

import javax.sql.DataSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Updates the database and then exits: runs the Flyway migrations as the database's owner and gives the service its own,
 * restricted user. The cluster runs it in a start-up container, so the running service never holds the owner's password.
 *
 * <pre>java -Dloader.main=com.example.ragchat.ops.MigrateDatabase -cp app.jar org.springframework.boot.loader.launch.PropertiesLauncher</pre>
 *
 * <p>It reads the same {@code application.yml} (so Flyway behaves as it does in the service), connects with
 * {@code spring.datasource.*} and needs {@code app.db.app-password} (environment: APP_DB_APP_PASSWORD).
 *
 * <p>Deliberately not annotated as a component: the service must not pick it up.
 */
@ImportAutoConfiguration({DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class})
public class MigrateDatabase {

    public static void main(String[] args) {
        SpringApplication migration = new SpringApplication(MigrateDatabase.class);
        migration.setWebApplicationType(WebApplicationType.NONE);
        try (ConfigurableApplicationContext context = migration.run(args)) {   // Flyway has migrated once this returns
            var env = context.getEnvironment();
            AppRole.grant(context.getBean(DataSource.class), env.getProperty("app.db.app-user", "rag_app"),
                    env.getRequiredProperty("app.db.app-password"));
        }
    }
}
