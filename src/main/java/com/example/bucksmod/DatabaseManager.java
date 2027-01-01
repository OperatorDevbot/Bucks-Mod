
package com.example.bucksmod;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

public final class DatabaseManager {

    private static final int CURRENT_SCHEMA_VERSION = 2;

    private static Connection connection;

    private DatabaseManager() {}

    public static synchronized void connect() throws SQLException {
        BucksConfig config = BucksConfig.get();

        String url = "jdbc:mariadb://"
                + config.databaseHost + ":"
                + config.databasePort + "/"
                + config.databaseName;

        Connection newConnection = DriverManager.getConnection(
                url,
                config.databaseUsername,
                config.databasePassword
        );

        try {
            connection = newConnection;

            BucksMod.LOGGER.info(
                    "Connected to Bucks MariaDB database."
            );

            runMigrations(newConnection);

            BucksMod.LOGGER.info(
                    "Bucks database schema is up to date. Version: {}",
                    CURRENT_SCHEMA_VERSION
            );

        } catch (SQLException e) {
            try {
                newConnection.close();
            } catch (SQLException closeError) {
                e.addSuppressed(closeError);
            }

            connection = null;
            throw e;
        }
    }

    private static void runMigrations(Connection conn)
            throws SQLException {

        createVersionTable(conn);

        int version = getSchemaVersion(conn);

        if (version > CURRENT_SCHEMA_VERSION) {
            throw new SQLException(
                    "Database schema is newer than this Bucks Mod version. "
                    + "Database version: " + version
                    + ", supported version: " + CURRENT_SCHEMA_VERSION
            );
        }

        while (version < CURRENT_SCHEMA_VERSION) {
            int nextVersion = version + 1;

            BucksMod.LOGGER.info(
                    "Applying Bucks database migration {}",
                    nextVersion
            );

            switch (nextVersion) {
                case 1 -> migrationV1(conn);
                case 2 -> migrationV2(conn);
                default -> throw new SQLException(
                        "Unknown Bucks database migration: " + nextVersion
                );
            }

            setSchemaVersion(conn, nextVersion);
            version = nextVersion;
        }
    }

    private static void createVersionTable(Connection conn)
            throws SQLException {

        try (Statement statement = conn.createStatement()) {
            statement.execute("""
                CREATE TABLE IF NOT EXISTS bucks_schema_version (
                    id TINYINT PRIMARY KEY,
                    version INT NOT NULL,
                    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                        ON UPDATE CURRENT_TIMESTAMP
                )
                """);

            statement.execute("""
                INSERT IGNORE INTO bucks_schema_version (id, version)
                VALUES (1, 0)
                """);
        }
    }

    private static int getSchemaVersion(Connection conn)
            throws SQLException {

        try (PreparedStatement statement = conn.prepareStatement(
                "SELECT version FROM bucks_schema_version WHERE id = 1"
        ); ResultSet result = statement.executeQuery()) {

            if (!result.next()) {
                throw new SQLException(
                        "Bucks database schema version is missing."
                );
            }

            return result.getInt("version");
        }
    }

    private static void setSchemaVersion(
            Connection conn,
            int version
    ) throws SQLException {

        try (PreparedStatement statement = conn.prepareStatement("""
                UPDATE bucks_schema_version
                SET version = ?
                WHERE id = 1
                """)) {

            statement.setInt(1, version);
            statement.executeUpdate();
        }
    }

    /*
     * Migration 1:
     * Create the original Bucks economy tables if they do not exist.
     */
    private static void migrationV1(Connection conn)
            throws SQLException {

        try (Statement statement = conn.createStatement()) {

            statement.execute("""
                CREATE TABLE IF NOT EXISTS players (
                    uuid CHAR(36) PRIMARY KEY,
                    username VARCHAR(16) NOT NULL,
                    balance INT NOT NULL DEFAULT 1000,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                        ON UPDATE CURRENT_TIMESTAMP
                )
                """);

            statement.execute("""
                CREATE TABLE IF NOT EXISTS transactions (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    player1 VARCHAR(64) NOT NULL,
                    type VARCHAR(64) NOT NULL,
                    player2 VARCHAR(64) NOT NULL DEFAULT '',
                    amount INT NOT NULL,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    INDEX idx_transactions_created (created_at)
                )
                """);

            statement.execute("""
                CREATE TABLE IF NOT EXISTS payment_requests (
                    receiver_uuid CHAR(36) PRIMARY KEY,
                    requester_uuid CHAR(36) NOT NULL,
                    amount INT NOT NULL,
                    expires_at BIGINT NOT NULL
                )
                """);

            statement.execute("""
                CREATE TABLE IF NOT EXISTS economy_settings (
                    setting_key VARCHAR(64) PRIMARY KEY,
                    setting_value VARCHAR(255) NOT NULL
                )
                """);
        }
    }

    /*
     * Migration 2:
     * Add UUID references to transaction history.
     * Existing historical records remain intact.
     */
    private static void migrationV2(Connection conn)
            throws SQLException {

        addColumnIfMissing(
                conn,
                "transactions",
                "player1_uuid",
                "CHAR(36) NULL"
        );

        addColumnIfMissing(
                conn,
                "transactions",
                "player2_uuid",
                "CHAR(36) NULL"
        );

        addIndexIfMissing(
                conn,
                "transactions",
                "idx_transactions_player1_uuid",
                "player1_uuid"
        );

        addIndexIfMissing(
                conn,
                "transactions",
                "idx_transactions_player2_uuid",
                "player2_uuid"
        );
    }

    private static void addColumnIfMissing(
            Connection conn,
            String table,
            String column,
            String definition
    ) throws SQLException {

        String sql = """
                SELECT COUNT(*)
                FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE()
                  AND TABLE_NAME = ?
                  AND COLUMN_NAME = ?
                """;

        try (PreparedStatement statement = conn.prepareStatement(sql)) {
            statement.setString(1, table);
            statement.setString(2, column);

            try (ResultSet result = statement.executeQuery()) {
                result.next();

                if (result.getInt(1) > 0) {
                    return;
                }
            }
        }

        try (Statement statement = conn.createStatement()) {
            statement.execute(
                    "ALTER TABLE `" + table + "` ADD COLUMN `"
                            + column + "` " + definition
            );
        }
    }

    private static void addIndexIfMissing(
            Connection conn,
            String table,
            String index,
            String column
    ) throws SQLException {

        String sql = """
                SELECT COUNT(*)
                FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE()
                  AND TABLE_NAME = ?
                  AND INDEX_NAME = ?
                """;

        try (PreparedStatement statement = conn.prepareStatement(sql)) {
            statement.setString(1, table);
            statement.setString(2, index);

            try (ResultSet result = statement.executeQuery()) {
                result.next();

                if (result.getInt(1) > 0) {
                    return;
                }
            }
        }

        try (Statement statement = conn.createStatement()) {
            statement.execute(
                    "CREATE INDEX `" + index + "` ON `" + table
                            + "` (`" + column + "`)"
            );
        }
    }

    public static synchronized Connection getConnection() {
        return connection;
    }

    public static synchronized void disconnect() {
        if (connection != null) {
            try {
                connection.close();
                BucksMod.LOGGER.info(
                        "Disconnected from Bucks MariaDB."
                );
            } catch (SQLException e) {
                BucksMod.LOGGER.error(
                        "Could not close MariaDB connection",
                        e
                );
            } finally {
                connection = null;
            }
        }
    }

    public static synchronized boolean isConnected() {
        try {
            return connection != null && connection.isValid(2);
        } catch (SQLException e) {
            return false;
        }
    }
}
