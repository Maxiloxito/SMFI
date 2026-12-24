package cl.smfi.db

import cl.smfi.config.AppConfig
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.Flyway
import javax.sql.DataSource

object Database {
    fun dataSource(cfg: AppConfig): HikariDataSource {
        val hikari = HikariConfig().apply {
            jdbcUrl = cfg.dbUrl
            username = cfg.dbUser
            password = cfg.dbPassword
            maximumPoolSize = cfg.dbMaxPoolSize
            driverClassName = if (cfg.dbUrl.startsWith("jdbc:h2")) "org.h2.Driver" else "org.mariadb.jdbc.Driver"
        }
        return HikariDataSource(hikari)
    }

    fun migrate(cfg: AppConfig) {
        Flyway.configure()
            .dataSource(cfg.dbUrl, cfg.dbMigrationUser, cfg.dbMigrationPassword)
            .locations("classpath:db/migration")
            .load()
            .migrate()
    }

    fun migrate(dataSource: DataSource) {
        Flyway.configure()
            .dataSource(dataSource)
            .locations("classpath:db/migration")
            .load()
            .migrate()
    }
}
