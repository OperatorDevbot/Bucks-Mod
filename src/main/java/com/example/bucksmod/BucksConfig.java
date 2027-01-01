
package com.example.bucksmod;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import java.time.ZoneId;

public final class BucksConfig {

    private static final Gson GSON = new GsonBuilder()
            .setPrettyPrinting()
            .create();

    private static final Path FILE = FabricLoader.getInstance()
            .getConfigDir()
            .resolve("bucksmod.json");

    // Economy settings
    public int startingBalance = 1000;

    // Storage settings
    public boolean databaseEnabled = false;
    public String databaseHost = "10.0.0.23";
    public int databasePort = 3306;
    public String databaseName = "bucks";
    public String databaseUsername = "bucks_app";
    public String databasePassword = "";

    // Daily payouts
    public boolean payoutEnabled = true;
    public String payoutTime = "12:00";
    public String timezone = "America/Edmonton";
    public double payoutPercentage = 5.0;
    public boolean onlineOnly = false;
    public int minimumBalance = 1;

    // Economy limits
    public int maximumBalance = Integer.MAX_VALUE;
    public int[] withdrawAmounts = {50, 100, 200, 500, 1000, 5000};

    // Payment requests and transaction history
    public int requestExpirySeconds = 60;
    public int maximumRecords = 20;

    private static BucksConfig instance = new BucksConfig();

    public static BucksConfig get() {
        return instance;
    }

    public static void load() {
        BucksConfig config = new BucksConfig();

        try {
            Files.createDirectories(FILE.getParent());

            if (Files.exists(FILE)) {
                JsonObject json = JsonParser.parseString(
                        Files.readString(FILE)
                ).getAsJsonObject();

                config.startingBalance =
                        getInt(json, "startingBalance", 1000);

                config.databaseEnabled =
                        getBoolean(json, "databaseEnabled", false);

                config.databaseHost =
                        getString(json, "databaseHost", "10.0.0.23");

                config.databasePort =
                        getInt(json, "databasePort", 3306);

                config.databaseName =
                        getString(json, "databaseName", "bucks");

                config.databaseUsername =
                        getString(json, "databaseUsername", "bucks_app");

                config.databasePassword =
                        getString(json, "databasePassword", "");

                config.payoutEnabled =
                        getBoolean(json, "payoutEnabled", true);

                config.payoutTime =
                        getString(json, "payoutTime", "12:00");

                config.timezone =
                        getString(json, "timezone", "America/Edmonton");

                config.payoutPercentage =
                        getDouble(json, "payoutPercentage", 5.0);

                config.onlineOnly =
                        getBoolean(json, "onlineOnly", false);

                config.minimumBalance =
                        getInt(json, "minimumBalance", 1);

                config.maximumBalance =
                        getInt(json, "maximumBalance", Integer.MAX_VALUE);

                config.withdrawAmounts =
                        getIntArray(json, "withdrawAmounts",
                                new int[]{50, 100, 200, 500, 1000, 5000});

                config.requestExpirySeconds =
                        getInt(json, "requestExpirySeconds", 60);

                config.maximumRecords =
                        getInt(json, "maximumRecords", 20);
            }

            LocalTime.parse(config.payoutTime);
            ZoneId.of(config.timezone);

            if (config.startingBalance < 0
                    || config.maximumBalance < 1
                    || config.payoutPercentage < 0
                    || config.payoutPercentage > 100
                    || config.minimumBalance < 0
                    || config.requestExpirySeconds < 1
                    || config.maximumRecords < 1
                    || config.withdrawAmounts.length == 0
                    || config.databasePort < 1
                    || config.databasePort > 65535
                    || config.databaseHost.isBlank()
                    || config.databaseName.isBlank()
                    || config.databaseUsername.isBlank()) {
                throw new IllegalArgumentException("Invalid config values");
            }

            if (config.databaseEnabled
                    && config.databasePassword.isBlank()) {
                throw new IllegalArgumentException(
                        "Database password cannot be empty when database is enabled"
                );
            }

            for (int amount : config.withdrawAmounts) {
                if (amount < 1) {
                    throw new IllegalArgumentException(
                            "Withdrawal amounts must be positive"
                    );
                }
            }

            instance = config;
            save();

            BucksMod.LOGGER.info("Bucks configuration loaded.");

        } catch (Exception e) {
            BucksMod.LOGGER.error(
                    "Could not load Bucks config. Using defaults.", e
            );

            instance = new BucksConfig();
            save();
        }
    }

    public static void save() {
        try {
            Files.createDirectories(FILE.getParent());
            Files.writeString(FILE, GSON.toJson(instance));
        } catch (IOException e) {
            BucksMod.LOGGER.error("Could not save Bucks config.", e);
        }
    }

    private static int getInt(JsonObject json, String key, int fallback) {
        return json.has(key) ? json.get(key).getAsInt() : fallback;
    }

    private static boolean getBoolean(
            JsonObject json, String key, boolean fallback) {
        return json.has(key) ? json.get(key).getAsBoolean() : fallback;
    }

    private static String getString(
            JsonObject json, String key, String fallback) {
        return json.has(key) ? json.get(key).getAsString() : fallback;
    }

    private static double getDouble(
            JsonObject json, String key, double fallback) {
        return json.has(key) ? json.get(key).getAsDouble() : fallback;
    }

    private static int[] getIntArray(
            JsonObject json, String key, int[] fallback) {

        if (!json.has(key) || !json.get(key).isJsonArray()) {
            return fallback;
        }

        JsonArray array = json.getAsJsonArray(key);
        int[] result = new int[array.size()];

        for (int i = 0; i < array.size(); i++) {
            result[i] = array.get(i).getAsInt();
        }

        return result;
    }
}
