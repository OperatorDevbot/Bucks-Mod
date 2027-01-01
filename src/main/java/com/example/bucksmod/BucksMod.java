
package com.example.bucksmod;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;

public class BucksMod implements ModInitializer {
    public static final String MOD_ID = "bucksmod";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static final EconomyManager ECONOMY = new EconomyManager();

    public static EconomyManager getInstance() {
        return ECONOMY;
    }

    @Override
    public void onInitialize() {
        BucksConfig.load();
        LOGGER.info("Bucks Mod initialized");

        ModItems.initialize();

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            var player = handler.getPlayer();

            ECONOMY.registerPlayer(
                    player.getUUID(),
                    player.getName().getString()
            );
        });

        ServerLifecycleEvents.SERVER_STARTING.register(this::onServerStarting);

        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            ECONOMY.save();
            DatabaseManager.disconnect();
        });

        ServerTickEvents.END_SERVER_TICK.register(
                ECONOMY::processDailyPayouts
        );

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                BucksCommands.register(dispatcher));
    }

    private void onServerStarting(MinecraftServer server) {
        if (BucksConfig.get().databaseEnabled) {
            try {
                DatabaseManager.connect();
            } catch (SQLException e) {
                LOGGER.error("Could not connect to Bucks MariaDB. Server startup cannot continue.", e);
                throw new IllegalStateException("Bucks database connection failed", e);
            }
        }

        ECONOMY.load(
                server.getWorldPath(
                        net.minecraft.world.level.storage.LevelResource.ROOT
                )
        );
    }
}
