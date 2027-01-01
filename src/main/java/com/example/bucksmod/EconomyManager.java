
package com.example.bucksmod;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

public final class EconomyManager {

    private static final Gson GSON = new Gson();

    private static final Type SAVE_TYPE =
            new TypeToken<Map<String, Integer>>() {}.getType();

    private static final Type RECORDS_TYPE =
            new TypeToken<List<TransactionRecord>>() {}.getType();

    private static final String IMPORT_SETTING = "json_import_complete";
    private static final String PAYOUT_SETTING = "next_daily_payout_at_ms";

    private final Map<UUID, Integer> balances = new ConcurrentHashMap<>();
    private final Map<UUID, String> usernames = new ConcurrentHashMap<>();
    private final Map<UUID, RequestData> pendingRequests =
            new ConcurrentHashMap<>();

    private final List<TransactionRecord> records = new ArrayList<>();

    private volatile Path saveFile;
    private volatile Path recordsFile;
    private volatile Path payoutFile;

    private long nextDailyPayoutAtMs;

    private boolean databaseMode;

    private int startingBalance() {
        return BucksConfig.get().startingBalance;
    }

    public static final class RequestData {
        public final UUID requester;
        public final int amount;
        public final long expiresAtMs;

        public RequestData(UUID requester, int amount, long expiresAtMs) {
            this.requester = requester;
            this.amount = amount;
            this.expiresAtMs = expiresAtMs;
        }

        public boolean expired() {
            return System.currentTimeMillis() > expiresAtMs;
        }
    }

    public static final class TransactionRecord {
        public String player1;
        public String type;
        public String player2;
        public int amount;

        public TransactionRecord(
                String player1,
                String type,
                String player2,
                int amount
        ) {
            this.player1 = player1;
            this.type = type;
            this.player2 = player2;
            this.amount = amount;
        }
    }

    // ---------------------------------------------------------------------
    // Loading
    // ---------------------------------------------------------------------

    public synchronized void load(Path worldDir) {
        Path dataDir = worldDir.resolve("data");

        saveFile = dataDir.resolve("bucks.json");
        recordsFile = dataDir.resolve("bucks-records.json");
        payoutFile = dataDir.resolve("bucks-payout-v2.json");

        balances.clear();
        usernames.clear();
        pendingRequests.clear();

        synchronized (records) {
            records.clear();
        }

        databaseMode = BucksConfig.get().databaseEnabled;

        if (databaseMode) {
            if (!DatabaseManager.isConnected()) {
                throw new IllegalStateException(
                        "Database mode is enabled, but MariaDB is not connected."
                );
            }

            loadDatabase();
        } else {
            loadJsonBalances();
            loadJsonRecords();
            loadJsonPayoutSchedule();
        }
    }

    private void loadJsonBalances() {
        if (!Files.exists(saveFile)) return;

        try {
            Map<String, Integer> loaded =
                    GSON.fromJson(Files.readString(saveFile), SAVE_TYPE);

            if (loaded != null) {
                loaded.forEach((key, value) -> {
                    try {
                        if (key != null && value != null) {
                            balances.put(UUID.fromString(key), value);
                        }
                    } catch (IllegalArgumentException ignored) {
                        // Ignore malformed UUIDs.
                    }
                });
            }
        } catch (IOException | RuntimeException e) {
            BucksMod.LOGGER.error(
                    "Could not read bucks.json.",
                    e
            );
        }
    }

    private void loadJsonRecords() {
        if (!Files.exists(recordsFile)) return;

        try {
            List<TransactionRecord> loaded =
                    GSON.fromJson(Files.readString(recordsFile), RECORDS_TYPE);

            if (loaded != null) {
                synchronized (records) {
                    int limit = Math.min(
                            BucksConfig.get().maximumRecords,
                            loaded.size()
                    );

                    records.addAll(loaded.subList(0, Math.max(0, limit)));
                }
            }
        } catch (IOException | RuntimeException e) {
            BucksMod.LOGGER.error(
                    "Could not load transaction records.",
                    e
            );
        }
    }

    private void loadJsonPayoutSchedule() {
        if (Files.exists(payoutFile)) {
            try {
                nextDailyPayoutAtMs = Long.parseLong(
                        Files.readString(payoutFile).trim()
                );
                return;
            } catch (IOException | NumberFormatException e) {
                BucksMod.LOGGER.error(
                        "Could not load daily payout schedule.",
                        e
                );
            }
        }

        nextDailyPayoutAtMs = nextNoonPayoutTime();
        savePayoutSchedule();
    }

    private void loadDatabase() {
        try {
            importJsonIfNeeded();

            Connection conn = requireConnection();

            try (Statement statement = conn.createStatement();
                 ResultSet result = statement.executeQuery(
                         "SELECT uuid, username, balance FROM players"
                 )) {

                while (result.next()) {
                    UUID uuid = UUID.fromString(result.getString("uuid"));

                    balances.put(uuid, result.getInt("balance"));
                    usernames.put(uuid, result.getString("username"));
                }
            }

            loadDatabaseRecords();
            loadDatabaseRequests();
            loadDatabasePayoutSchedule();

            BucksMod.LOGGER.info(
                    "Loaded {} Bucks accounts from MariaDB.",
                    balances.size()
            );

        } catch (SQLException e) {
            throw new IllegalStateException(
                    "Could not load Bucks economy data from MariaDB.",
                    e
            );
        }
    }

    // ---------------------------------------------------------------------
    // One-time JSON import
    // ---------------------------------------------------------------------

    private void importJsonIfNeeded() throws SQLException {
        Connection conn = requireConnection();

        if (getSetting(IMPORT_SETTING) != null) {
            return;
        }

        int playerCount = countRows("players");
        int transactionCount = countRows("transactions");

        if (playerCount > 0 || transactionCount > 0) {
            BucksMod.LOGGER.warn(
                    "JSON import skipped because the database already "
                    + "contains economy data. Existing database data was preserved."
            );

            setSetting(IMPORT_SETTING, "skipped_existing_database_data");
            return;
        }

        Map<UUID, Integer> jsonBalances = readJsonBalances();
        List<TransactionRecord> jsonRecords = readJsonRecords();
        long payoutTime = readJsonPayoutTime();

        boolean previousAutoCommit = conn.getAutoCommit();

        try {
            conn.setAutoCommit(false);

            try (PreparedStatement statement = conn.prepareStatement("""
                    INSERT INTO players (uuid, username, balance)
                    VALUES (?, ?, ?)
                    """)) {

                for (Map.Entry<UUID, Integer> entry : jsonBalances.entrySet()) {
                    statement.setString(1, entry.getKey().toString());
                    statement.setString(2, "Unknown");
                    statement.setInt(3, entry.getValue());
                    statement.addBatch();
                }

                statement.executeBatch();
            }

            try (PreparedStatement statement = conn.prepareStatement("""
                    INSERT INTO transactions
                    (player1, type, player2, amount)
                    VALUES (?, ?, ?, ?)
                    """)) {

                for (TransactionRecord record : jsonRecords) {
                    statement.setString(1, safeName(record.player1));
                    statement.setString(2, safeName(record.type));
                    statement.setString(3, safeName(record.player2));
                    statement.setInt(4, record.amount);
                    statement.addBatch();
                }

                statement.executeBatch();
            }

            try (PreparedStatement statement = conn.prepareStatement("""
                    INSERT INTO economy_settings (setting_key, setting_value)
                    VALUES (?, ?)
                    ON DUPLICATE KEY UPDATE setting_value = VALUES(setting_value)
                    """)) {

                statement.setString(1, PAYOUT_SETTING);
                statement.setString(2, String.valueOf(payoutTime));
                statement.executeUpdate();

                statement.setString(1, IMPORT_SETTING);
                statement.setString(2, "complete");
                statement.executeUpdate();
            }

            conn.commit();

            BucksMod.LOGGER.info(
                    "Imported {} player balances and {} transaction records "
                    + "from JSON into MariaDB.",
                    jsonBalances.size(),
                    jsonRecords.size()
            );

        } catch (SQLException e) {
            conn.rollback();
            throw e;
        } finally {
            conn.setAutoCommit(previousAutoCommit);
        }
    }

    private Map<UUID, Integer> readJsonBalances() {
        Map<UUID, Integer> loaded = new HashMap<>();

        if (!Files.exists(saveFile)) return loaded;

        try {
            Map<String, Integer> data =
                    GSON.fromJson(Files.readString(saveFile), SAVE_TYPE);

            if (data != null) {
                data.forEach((key, value) -> {
                    try {
                        if (key != null && value != null) {
                            loaded.put(UUID.fromString(key), value);
                        }
                    } catch (IllegalArgumentException ignored) {
                        // Ignore malformed UUIDs.
                    }
                });
            }
        } catch (IOException | RuntimeException e) {
            BucksMod.LOGGER.error(
                    "Could not read JSON balances for database import.",
                    e
            );
        }

        return loaded;
    }

    private List<TransactionRecord> readJsonRecords() {
        if (!Files.exists(recordsFile)) return new ArrayList<>();

        try {
            List<TransactionRecord> loaded =
                    GSON.fromJson(Files.readString(recordsFile), RECORDS_TYPE);

            return loaded == null ? new ArrayList<>() : loaded;
        } catch (IOException | RuntimeException e) {
            BucksMod.LOGGER.error(
                    "Could not read JSON records for database import.",
                    e
            );
            return new ArrayList<>();
        }
    }

    private long readJsonPayoutTime() {
        if (Files.exists(payoutFile)) {
            try {
                return Long.parseLong(Files.readString(payoutFile).trim());
            } catch (IOException | NumberFormatException ignored) {
                // Try the legacy schedule below.
            }
        }

        Path legacyFile = saveFile.getParent().resolve("bucks-payout.json");

        if (Files.exists(legacyFile)) {
            try {
                return Long.parseLong(Files.readString(legacyFile).trim());
            } catch (IOException | NumberFormatException e) {
                BucksMod.LOGGER.warn(
                        "Could not read legacy payout schedule; creating a new one."
                );
            }
        }

        return nextNoonPayoutTime();
    }

    private int countRows(String table) throws SQLException {
        // Table names here are fixed internal constants.
        try (Statement statement = requireConnection().createStatement();
             ResultSet result = statement.executeQuery(
                     "SELECT COUNT(*) FROM `" + table + "`"
             )) {

            result.next();
            return result.getInt(1);
        }
    }

    // ---------------------------------------------------------------------
    // Database loading and settings
    // ---------------------------------------------------------------------

    private void loadDatabaseRecords() throws SQLException {
        synchronized (records) {
            records.clear();

            try (PreparedStatement statement = requireConnection()
                    .prepareStatement("""
                            SELECT player1, type, player2, amount
                            FROM transactions
                            ORDER BY id DESC
                            LIMIT ?
                            """)) {

                statement.setInt(1, Math.max(0, BucksConfig.get().maximumRecords));

                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        records.add(new TransactionRecord(
                                result.getString("player1"),
                                result.getString("type"),
                                result.getString("player2"),
                                result.getInt("amount")
                        ));
                    }
                }
            }
        }
    }

    private void loadDatabaseRequests() throws SQLException {
        pendingRequests.clear();

        try (PreparedStatement statement = requireConnection()
                .prepareStatement("""
                        SELECT receiver_uuid, requester_uuid, amount, expires_at
                        FROM payment_requests
                        """);
             ResultSet result = statement.executeQuery()) {

            while (result.next()) {
                UUID receiver = UUID.fromString(
                        result.getString("receiver_uuid")
                );

                UUID requester = UUID.fromString(
                        result.getString("requester_uuid")
                );

                RequestData request = new RequestData(
                        requester,
                        result.getInt("amount"),
                        result.getLong("expires_at")
                );

                if (!request.expired()) {
                    pendingRequests.put(receiver, request);
                }
            }
        }

        try (PreparedStatement statement = requireConnection()
                .prepareStatement("""
                        DELETE FROM payment_requests
                        WHERE expires_at < ?
                        """)) {

            statement.setLong(1, System.currentTimeMillis());
            statement.executeUpdate();
        }
    }

    private void loadDatabasePayoutSchedule() throws SQLException {
        String value = getSetting(PAYOUT_SETTING);

        if (value != null) {
            try {
                nextDailyPayoutAtMs = Long.parseLong(value);
                return;
            } catch (NumberFormatException e) {
                BucksMod.LOGGER.error(
                        "Invalid payout schedule in MariaDB.",
                        e
                );
            }
        }

        nextDailyPayoutAtMs = nextNoonPayoutTime();
        savePayoutSchedule();
    }

    private String getSetting(String key) throws SQLException {
        try (PreparedStatement statement = requireConnection()
                .prepareStatement("""
                        SELECT setting_value
                        FROM economy_settings
                        WHERE setting_key = ?
                        """)) {

            statement.setString(1, key);

            try (ResultSet result = statement.executeQuery()) {
                return result.next()
                        ? result.getString("setting_value")
                        : null;
            }
        }
    }

    private void setSetting(String key, String value) throws SQLException {
        try (PreparedStatement statement = requireConnection()
                .prepareStatement("""
                        INSERT INTO economy_settings (setting_key, setting_value)
                        VALUES (?, ?)
                        ON DUPLICATE KEY UPDATE setting_value = VALUES(setting_value)
                        """)) {

            statement.setString(1, key);
            statement.setString(2, value);
            statement.executeUpdate();
        }
    }

    private Connection requireConnection() throws SQLException {
        Connection conn = DatabaseManager.getConnection();

        if (conn == null || conn.isClosed()) {
            throw new SQLException("Bucks MariaDB connection is not available.");
        }

        return conn;
    }

    private String safeName(String value) {
        if (value == null) return "";
        return value.length() > 16 ? value.substring(0, 16) : value;
    }

    // ---------------------------------------------------------------------
    // Saving
    // ---------------------------------------------------------------------

    public synchronized void save() {
        if (databaseMode) {
            // Database mutations are persisted immediately.
            return;
        }

        Path file = saveFile;
        if (file == null) return;

        try {
            Files.createDirectories(file.getParent());

            Map<String, Integer> output = balances.entrySet().stream()
                    .collect(Collectors.toMap(
                            entry -> entry.getKey().toString(),
                            Map.Entry::getValue
                    ));

            Files.writeString(file, GSON.toJson(output));

        } catch (IOException e) {
            BucksMod.LOGGER.error("Could not save bucks.json.", e);
        }
    }

    private void saveRecords() {
        if (databaseMode) return;
        if (recordsFile == null) return;

        try {
            Files.createDirectories(recordsFile.getParent());

            synchronized (records) {
                Files.writeString(recordsFile, GSON.toJson(records));
            }
        } catch (IOException e) {
            BucksMod.LOGGER.error(
                    "Could not save transaction records.",
                    e
            );
        }
    }

    // ---------------------------------------------------------------------
    // Player accounts and balances
    // ---------------------------------------------------------------------

    public synchronized int getBalance(UUID uuid) {
        return balances.getOrDefault(uuid, startingBalance());
    }

    private synchronized void setBalance(UUID uuid, int amount) {
        if (databaseMode) {
            persistBalance(uuid, amount);
        }

        balances.put(uuid, amount);
    }

    private void persistBalance(UUID uuid, int amount) {
        try {
            String username = usernames.getOrDefault(uuid, "Unknown");

            try (PreparedStatement statement = requireConnection()
                    .prepareStatement("""
                            INSERT INTO players (uuid, username, balance)
                            VALUES (?, ?, ?)
                            ON DUPLICATE KEY UPDATE balance = VALUES(balance)
                            """)) {

                statement.setString(1, uuid.toString());
                statement.setString(2, safeName(username));
                statement.setInt(3, amount);
                statement.executeUpdate();
            }

        } catch (SQLException e) {
            throw new IllegalStateException(
                    "Could not save player balance to MariaDB.",
                    e
            );
        }
    }

    public synchronized void registerPlayer(UUID uuid) {
        registerPlayer(uuid, "Unknown");
    }

    public synchronized void registerPlayer(UUID uuid, String username) {
        String safeUsername = safeName(username);

        if (safeUsername.isBlank()) {
            safeUsername = "Unknown";
        }

        usernames.put(uuid, safeUsername);

        if (databaseMode) {
            try (PreparedStatement statement = requireConnection()
                    .prepareStatement("""
                            INSERT INTO players (uuid, username, balance)
                            VALUES (?, ?, ?)
                            ON DUPLICATE KEY UPDATE username = VALUES(username)
                            """)) {

                statement.setString(1, uuid.toString());
                statement.setString(2, safeUsername);
                statement.setInt(3, startingBalance());
                statement.executeUpdate();

            } catch (SQLException e) {
                throw new IllegalStateException(
                        "Could not register player in MariaDB.",
                        e
                );
            }
        }

        if (balances.putIfAbsent(uuid, startingBalance()) == null) {
            BucksMod.LOGGER.info(
                    "Registered new Bucks account: {}",
                    safeUsername
            );

            if (!databaseMode) {
                save();
            }
        }
    }

    public synchronized String transfer(
            UUID sender,
            UUID receiver,
            int amount
    ) {
        if (amount <= 0 || sender.equals(receiver)) {
            return "card_declined";
        }

        int from = getBalance(sender);
        int to = getBalance(receiver);

        if (from < -100) return "card_declined";

        long newSenderBalance = (long) from - amount;
        long newReceiverBalance = (long) to + amount;

        if (newSenderBalance < -100
                || newSenderBalance > Integer.MAX_VALUE
                || newReceiverBalance > Integer.MAX_VALUE) {
            return "card_declined";
        }

        int updatedSender = (int) newSenderBalance;
        int updatedReceiver = (int) newReceiverBalance;

        if (databaseMode) {
            Connection conn;

            try {
                conn = requireConnection();

                boolean previousAutoCommit = conn.getAutoCommit();

                try {
                    conn.setAutoCommit(false);

                    writeBalance(conn, sender, updatedSender);
                    writeBalance(conn, receiver, updatedReceiver);

                    conn.commit();

                } catch (SQLException e) {
                    conn.rollback();
                    throw e;
                } finally {
                    conn.setAutoCommit(previousAutoCommit);
                }

            } catch (SQLException e) {
                BucksMod.LOGGER.error("Could not complete Bucks transfer.", e);
                return "card_declined";
            }
        }

        balances.put(sender, updatedSender);
        balances.put(receiver, updatedReceiver);

        if (!databaseMode) save();

        return null;
    }

    private void writeBalance(
            Connection conn,
            UUID uuid,
            int amount
    ) throws SQLException {

        try (PreparedStatement statement = conn.prepareStatement("""
                INSERT INTO players (uuid, username, balance)
                VALUES (?, ?, ?)
                ON DUPLICATE KEY UPDATE balance = VALUES(balance)
                """)) {

            statement.setString(1, uuid.toString());
            statement.setString(
                    2,
                    safeName(usernames.getOrDefault(uuid, "Unknown"))
            );
            statement.setInt(3, amount);
            statement.executeUpdate();
        }
    }

    public synchronized int addBalance(UUID uuid, int amount) {
        if (amount <= 0) return getBalance(uuid);

        int current = getBalance(uuid);

        long updated = (long) current + amount;
        updated = Math.min(updated, BucksConfig.get().maximumBalance);
        updated = Math.min(updated, Integer.MAX_VALUE);

        setBalance(uuid, (int) updated);

        if (!databaseMode) save();

        return getBalance(uuid);
    }

    public synchronized int removeBalance(UUID uuid, int amount) {
        if (amount <= 0) return getBalance(uuid);

        int current = getBalance(uuid);

        if (current < amount) {
            return current;
        }

        setBalance(uuid, current - amount);

        if (!databaseMode) save();

        return getBalance(uuid);
    }

    public synchronized void resetBalance(UUID uuid) {
        setBalance(uuid, startingBalance());

        if (!databaseMode) save();
    }

    public Collection<UUID> getAllPlayerUUIDs() {
        return Collections.unmodifiableList(
                new ArrayList<>(balances.keySet())
        );
    }

    // ---------------------------------------------------------------------
    // Transaction records
    // ---------------------------------------------------------------------

    public synchronized void addRecord(
            String player1,
            String type,
            String player2,
            int amount
    ) {
        TransactionRecord record = new TransactionRecord(
                safeName(player1),
                safeName(type),
                safeName(player2),
                amount
        );

        if (databaseMode) {
            insertDatabaseRecord(record);
        }

        synchronized (records) {
            records.add(0, record);

            while (records.size() > BucksConfig.get().maximumRecords) {
                records.remove(records.size() - 1);
            }
        }

        saveRecords();
    }

    private void insertDatabaseRecord(TransactionRecord record) {
        try (PreparedStatement statement = requireConnection()
                .prepareStatement("""
                        INSERT INTO transactions
                        (player1, type, player2, amount)
                        VALUES (?, ?, ?, ?)
                        """)) {

            statement.setString(1, safeName(record.player1));
            statement.setString(2, safeName(record.type));
            statement.setString(3, safeName(record.player2));
            statement.setInt(4, record.amount);

            statement.executeUpdate();

        } catch (SQLException e) {
            throw new IllegalStateException(
                    "Could not save transaction record to MariaDB.",
                    e
            );
        }
    }

    public List<TransactionRecord> getRecentRecords() {
        synchronized (records) {
            return new ArrayList<>(records);
        }
    }

    // ---------------------------------------------------------------------
    // Payment requests
    // ---------------------------------------------------------------------

    public synchronized String request(
            UUID requester,
            UUID receiver,
            int amount
    ) {
        if (amount <= 0) return "invalid_amount";
        if (requester.equals(receiver)) return "self";

        RequestData existing = pendingRequests.get(receiver);

        if (existing != null && !existing.expired()) {
            return "already_pending";
        }

        long expiry = System.currentTimeMillis()
                + BucksConfig.get().requestExpirySeconds * 1000L;

        RequestData request = new RequestData(
                requester,
                amount,
                expiry
        );

        if (databaseMode) {
            try (PreparedStatement statement = requireConnection()
                    .prepareStatement("""
                            INSERT INTO payment_requests
                            (receiver_uuid, requester_uuid, amount, expires_at)
                            VALUES (?, ?, ?, ?)
                            ON DUPLICATE KEY UPDATE
                                requester_uuid = VALUES(requester_uuid),
                                amount = VALUES(amount),
                                expires_at = VALUES(expires_at)
                            """)) {

                statement.setString(1, receiver.toString());
                statement.setString(2, requester.toString());
                statement.setInt(3, amount);
                statement.setLong(4, expiry);
                statement.executeUpdate();

            } catch (SQLException e) {
                BucksMod.LOGGER.error(
                        "Could not save payment request.",
                        e
                );
                return "already_pending";
            }
        }

        pendingRequests.put(receiver, request);

        return null;
    }

    public synchronized String accept(UUID receiver) {
        RequestData request = pendingRequests.get(receiver);

        if (request == null) return "none";

        if (request.expired()) {
            pendingRequests.remove(receiver);
            deleteDatabaseRequest(receiver);
            return "expired";
        }

        String result = transfer(
                receiver,
                request.requester,
                request.amount
        );

        if (result != null) {
            return result;
        }

        pendingRequests.remove(receiver);
        deleteDatabaseRequest(receiver);

        return null;
    }

    private void deleteDatabaseRequest(UUID receiver) {
        if (!databaseMode) return;

        try (PreparedStatement statement = requireConnection()
                .prepareStatement("""
                        DELETE FROM payment_requests
                        WHERE receiver_uuid = ?
                        """)) {

            statement.setString(1, receiver.toString());
            statement.executeUpdate();

        } catch (SQLException e) {
            BucksMod.LOGGER.error(
                    "Could not delete payment request.",
                    e
            );
        }
    }

    public RequestData getPendingRequestOf(UUID receiver) {
        return pendingRequests.get(receiver);
    }

    public boolean expireIfDue(UUID receiver) {
        RequestData request = pendingRequests.get(receiver);

        if (request != null
                && request.expired()
                && pendingRequests.remove(receiver, request)) {

            deleteDatabaseRequest(receiver);
            return true;
        }

        return false;
    }

    // ---------------------------------------------------------------------
    // Daily payout schedule
    // ---------------------------------------------------------------------

    private void savePayoutSchedule() {
        if (databaseMode) {
            try {
                setSetting(
                        PAYOUT_SETTING,
                        String.valueOf(nextDailyPayoutAtMs)
                );
            } catch (SQLException e) {
                BucksMod.LOGGER.error(
                        "Could not save payout schedule to MariaDB.",
                        e
                );
            }

            return;
        }

        if (payoutFile == null) return;

        try {
            Files.createDirectories(payoutFile.getParent());

            Files.writeString(
                    payoutFile,
                    String.valueOf(nextDailyPayoutAtMs)
            );

        } catch (IOException e) {
            BucksMod.LOGGER.error(
                    "Could not save daily payout schedule.",
                    e
            );
        }
    }

    public synchronized void processDailyPayouts(MinecraftServer server) {
        if (nextDailyPayoutAtMs <= 0) return;

        var config = BucksConfig.get();

        if (!config.payoutEnabled) return;

        long now = System.currentTimeMillis();

        while (now >= nextDailyPayoutAtMs) {

            for (Map.Entry<UUID, Integer> entry :
                    new ArrayList<>(balances.entrySet())) {

                UUID uuid = entry.getKey();
                int balance = getBalance(uuid);

                if (balance < config.minimumBalance || balance <= 0) {
                    continue;
                }

                if (config.onlineOnly
                        && server.getPlayerList().getPlayer(uuid) == null) {
                    continue;
                }

                int payout = (int) (
                        (long) balance * config.payoutPercentage / 100.0
                );

                if (payout <= 0) continue;

                long updated = (long) balance + payout;

                int cappedBalance = (int) Math.min(
                        updated,
                        config.maximumBalance
                );

                int actualPayout = cappedBalance - balance;

                if (actualPayout <= 0) continue;

                setBalance(uuid, cappedBalance);

                ServerPlayer player =
                        server.getPlayerList().getPlayer(uuid);

                String playerName = player != null
                        ? player.getName().getString()
                        : usernames.getOrDefault(uuid, uuid.toString());

                addRecord(
                        playerName,
                        "Daily payout",
                        "",
                        actualPayout
                );

                BucksMod.LOGGER.info(
                        "Daily payout: {} received {} Bucks",
                        playerName,
                        actualPayout
                );
            }

            if (!databaseMode) save();

            nextDailyPayoutAtMs = Instant
                    .ofEpochMilli(nextDailyPayoutAtMs)
                    .atZone(ZoneId.of(config.timezone))
                    .plusDays(1)
                    .toInstant()
                    .toEpochMilli();

            savePayoutSchedule();
        }
    }

    private long nextNoonPayoutTime() {
        var config = BucksConfig.get();

        ZoneId zone = ZoneId.of(config.timezone);
        LocalTime time = LocalTime.parse(config.payoutTime);
        ZonedDateTime now = ZonedDateTime.now(zone);

        ZonedDateTime next = now.toLocalDate()
                .atTime(time)
                .atZone(zone);

        if (!next.isAfter(now)) {
            next = next.plusDays(1);
        }

        return next.toInstant().toEpochMilli();
    }
}
