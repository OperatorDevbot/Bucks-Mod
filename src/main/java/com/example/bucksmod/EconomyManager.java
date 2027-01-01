package com.example.bucksmod;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.MinecraftServer;
import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.List;


/**
 * Holds player balances (UUID -> amount), persisted to world/data/bucks.json.
 * Also holds pending payment requests (one incoming per player, 60s expiry).
 */
public final class EconomyManager {
    private int startingBalance() {
        return BucksConfig.get().startingBalance;
    }

    private static final Gson GSON = new Gson();
    private static final Type SAVE_TYPE = new TypeToken<Map<String, Integer>>() {}.getType();

    private final Map<UUID, Integer> balances = new ConcurrentHashMap<>();
    private final Map<UUID, RequestData> pendingRequests = new ConcurrentHashMap<>(); // key = receiver UUID
    private volatile Path saveFile;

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

    private static final int MAX_RECORDS = 20;

    private static final Type RECORDS_TYPE =
            new TypeToken<List<TransactionRecord>>() {}.getType();

    private final List<TransactionRecord> records = new ArrayList<>();
    private volatile Path recordsFile;

    private static final long DAILY_PAYOUT_INTERVAL_MS = 24L * 60 * 60 * 1000;
    private volatile Path payoutFile;
    private long nextDailyPayoutAtMs;

    public static final class TransactionRecord {
        public String player1;
        public String type;
        public String player2;
        public int amount;

        public TransactionRecord(String player1, String type,
                                String player2, int amount) {
            this.player1 = player1;
            this.type = type;
            this.player2 = player2;
            this.amount = amount;
        }
    }

    public void addRecord(String player1, String type,
                        String player2, int amount) {
        synchronized (records) {
            records.add(0, new TransactionRecord(
                    player1, type, player2, amount));

            while (records.size() > BucksConfig.get().maximumRecords) {
                records.remove(records.size() - 1);
            }

            saveRecords();
        }
    }

    public List<TransactionRecord> getRecentRecords() {
        synchronized (records) {
            return new ArrayList<>(records);
        }
    }

    private void saveRecords() {
        if (recordsFile == null) return;

        try {
            Files.createDirectories(recordsFile.getParent());

            synchronized (records) {
                Files.writeString(recordsFile, GSON.toJson(records));
            }
        } catch (IOException e) {
            BucksMod.LOGGER.error("Could not save transaction records", e);
        }
    }

    /** Loads balances from the given world directory (world/data/bucks.json). */
    public void load(Path worldDir) {
        saveFile = worldDir.resolve("data").resolve("bucks.json");
        balances.clear();
        pendingRequests.clear();
        if (Files.exists(saveFile)) {
            try {
                Map<String, Integer> map = GSON.fromJson(Files.readString(saveFile), SAVE_TYPE);
                if (map != null) {
                    map.forEach((k, v) -> {
                        try {
                            balances.put(UUID.fromString(k), v);
                        } catch (IllegalArgumentException ignored) {
                            // skip malformed keys
                        }
                    });
                }
            } catch (IOException | RuntimeException e) {
                BucksMod.LOGGER.error("Could not read bucks.json, starting fresh", e);
            }
        }

        recordsFile = worldDir.resolve("data").resolve("bucks-records.json");
        records.clear();

        if (Files.exists(recordsFile)) {
            try {
                List<TransactionRecord> loaded =
                        GSON.fromJson(Files.readString(recordsFile), RECORDS_TYPE);

                if (loaded != null) {
                    records.addAll(loaded.subList(
                            0, Math.min(MAX_RECORDS, loaded.size())));
                }
            } catch (IOException | RuntimeException e) {
                BucksMod.LOGGER.error("Could not load transaction records", e);
            }
        }

        // Load the daily payout schedule.
        payoutFile = worldDir.resolve("data").resolve("bucks-payout-v2.json");

        if (Files.exists(payoutFile)) {
            try {
                nextDailyPayoutAtMs = Long.parseLong(
                        Files.readString(payoutFile).trim()
                );
            } catch (IOException | NumberFormatException e) {
                BucksMod.LOGGER.error("Could not load daily payout schedule", e);
                nextDailyPayoutAtMs = nextNoonPayoutTime();
                savePayoutSchedule();
            }
        } else {
            // First launch: schedule the next configured payout time.
            nextDailyPayoutAtMs = nextNoonPayoutTime();
            savePayoutSchedule();
        }

    }

    public void save() {
        Path file = saveFile;
        if (file == null) return;
        try {
            Files.createDirectories(file.getParent());
            Map<String, Integer> out = balances.entrySet().stream()
                    .collect(Collectors.toMap(e -> e.getKey().toString(), Map.Entry::getValue));
            Files.writeString(file, GSON.toJson(out));
        } catch (IOException e) {
            BucksMod.LOGGER.error("Could not save bucks.json", e);
        }
    }

    public int getBalance(UUID uuid) {
        return balances.getOrDefault(uuid, startingBalance());
    }

    private void setBalance(UUID uuid, int amount) {
        balances.put(uuid, amount);
    }

    /** Transfers amount from sender to receiver. Returns null on success, or an error key. */
    public String transfer(UUID sender, UUID receiver, int amount) {
        if (amount <= 0) return "card_declined";
        if (sender.equals(receiver)) return "card_declined";

        int from = getBalance(sender);

        // Players already below the overdraft limit cannot pay.
        if (from < -100) return "card_declined";

        // Never allow a payment to take the balance below -100.
        long newBalance = (long) from - amount;

        if (newBalance < -100) return "card_declined";

        balances.put(sender, (int) newBalance);
        balances.put(receiver, getBalance(receiver) + amount);

        save();
        return null;
    }

    /**
     * Creates a payment request: receiver is asked to give amount to requester.
     * Returns null on success, or an error key: invalid_amount / self / already_pending.
     */
    public String request(UUID requester, UUID receiver, int amount) {
        if (amount <= 0) return "invalid_amount";
        if (requester.equals(receiver)) return "self";

        RequestData existing = pendingRequests.get(receiver);
        if (existing != null && !existing.expired()) {
            return "already_pending";
        }

        pendingRequests.put(receiver, new RequestData(
                requester,
                amount,
                System.currentTimeMillis()
                        + BucksConfig.get().requestExpirySeconds * 1000L
        ));

        return null;
    }

    /**
     * Accepts receiver's pending request, transferring funds receiver -> requester.
     * Returns null on success, or an error key: none / expired / insufficient.
     */
    public String accept(UUID receiver) {
        RequestData req = pendingRequests.remove(receiver);
        if (req == null) return "none";
        if (req.expired()) return "expired";
        String result = transfer(receiver, req.requester, req.amount);
        if (result != null) {
            // transfer failed (shouldn't happen since we already checked existence/expired,
            // but keep the contract consistent)
            pendingRequests.put(receiver, req); // restore
            return result;
        }
        return null;
    }

    /**
     * Get the pending request data for a receiving player, if any and not expired.
     * Used by commands to notify the requester.
     */
    public RequestData getPendingRequestOf(UUID receiver) {
        return pendingRequests.get(receiver);
    }

    /**
     * Adds the specified amount to the target player's balance.
     * If amount is positive, always succeeds and saves.
     * Returns the new balance after addition.
     */
    public int addBalance(UUID uuid, int amount) {
        if (amount <= 0) return getBalance(uuid);
        int current = getBalance(uuid);
        balances.put(uuid, current + amount);
        save();
        return getBalance(uuid);
    }

    /**
     * Removes the specified amount from the target player's balance.
     * Does not allow balance to go negative. Clamps at zero and returns the new balance.
     * Returns the original balance if the deduction could not be completed.
     */
    public int removeBalance(UUID uuid, int amount) {
        if (amount <= 0) return getBalance(uuid);
        int current = getBalance(uuid);
        if (current < amount) {
            // cannot go negative; clamp at zero, report inability
            return current; // could also return -1 to signal failure, but we clamp at 0
        }
        balances.put(uuid, current - amount);
        save();
        return getBalance(uuid);
    }

    /** Resets the target player's balance to the starting balance (1000). */
    public void resetBalance(UUID uuid) {
        setBalance(uuid, startingBalance());
        save();
    }

    /**
     * Get all registered player UUIDs that have balances (including those at default).
     * Returns a new list to avoid concurrent modification.
     */
    public Collection<UUID> getAllPlayerUUIDs() {
        return Collections.unmodifiableCollection(balances.keySet());
    }

    /** Drops an expired request for this receiver, if any. Returns true if one was just expired. */
    public boolean expireIfDue(UUID receiver) {
        RequestData req = pendingRequests.get(receiver);
        if (req != null && req.expired() && pendingRequests.remove(receiver, req)) {
            return true;
        }
        return false;
    }

    public void registerPlayer(UUID uuid) {
        if (balances.putIfAbsent(uuid, startingBalance()) == null) {
            BucksMod.LOGGER.info("Registered new Bucks account: {}", uuid);
            save();
        }
    }

    private void savePayoutSchedule() {
        if (payoutFile == null) return;

        try {
            Files.createDirectories(payoutFile.getParent());
            Files.writeString(
                    payoutFile,
                    String.valueOf(nextDailyPayoutAtMs)
            );
        } catch (IOException e) {
            BucksMod.LOGGER.error("Could not save daily payout schedule", e);
        }
    }

    public void processDailyPayouts(MinecraftServer server) {
        if (payoutFile == null || nextDailyPayoutAtMs <= 0) {
            return;
        }

        var config = BucksConfig.get();

        if (!config.payoutEnabled) return;  

        long now = System.currentTimeMillis();

        // Process missed payouts too, if the server was offline.
        while (now >= nextDailyPayoutAtMs) {

            for (Map.Entry<UUID, Integer> entry :
                    new ArrayList<>(balances.entrySet())) {

                UUID uuid = entry.getKey();
                int balance = entry.getValue();

                // Skip players below the minimum eligible balance.
                if (balance < config.minimumBalance || balance <= 0) continue;

                // Skip offline players when onlineOnly is enabled.
                if (config.onlineOnly && server.getPlayerList().getPlayer(uuid) == null) {
                    continue;
                }

                // Calculate 5%, rounding down to whole Bucks.
                int payout = (int) ((long) balance * config.payoutPercentage / 100.0);

                if (payout <= 0) continue;

                long updatedBalance = (long) balance + payout;

                int cappedBalance = (int) Math.min(
                        updatedBalance,
                        config.maximumBalance
                );

                int actualPayout = cappedBalance - balance;

                if (actualPayout <= 0) continue;

                balances.put(uuid, cappedBalance);


                // Use the player's name if online; otherwise use their UUID.
                ServerPlayer player = server.getPlayerList().getPlayer(uuid);
                String playerName = player != null
                        ? player.getName().getString()
                        : uuid.toString();

                addRecord(
                        playerName,
                        "Daily payout",
                        "",
                        actualPayout
                );

                BucksMod.LOGGER.info(
                        "Daily payout: {} received {} Bucks",
                        playerName,
                        payout
                );
            }

            save();

            // Schedule the next 24-hour payout.
            nextDailyPayoutAtMs = java.time.Instant
                    .ofEpochMilli(nextDailyPayoutAtMs)
                    .atZone(java.time.ZoneId.of(BucksConfig.get().timezone))
                    .plusDays(1)
                    .toInstant()
                    .toEpochMilli();
            savePayoutSchedule();
        }
    }

    private long nextNoonPayoutTime() {
        var config = BucksConfig.get();

        var zone = java.time.ZoneId.of(config.timezone);
        var time = java.time.LocalTime.parse(config.payoutTime);
        var now = java.time.ZonedDateTime.now(zone);

        var next = now.toLocalDate().atTime(time).atZone(zone);

        if (!next.isAfter(now)) {
            next = next.plusDays(1);
        }

        return next.toInstant().toEpochMilli();
    }

}
