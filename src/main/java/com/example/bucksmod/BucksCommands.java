package com.example.bucksmod;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.world.level.storage.LevelResource;
import net.fabricmc.fabric.api.permission.v1.PermissionPredicates;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.world.item.ItemStack;


import static com.mojang.brigadier.Command.SINGLE_SUCCESS;

import java.util.Collection;
import java.util.UUID;

public final class BucksCommands {

    private BucksCommands() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        Identifier bucksId = Identifier.fromNamespaceAndPath("bucksmod", "bucks");
        Identifier bucksAdminId = Identifier.fromNamespaceAndPath("bucksmod", "admin");

        dispatcher.register(Commands.literal("bucks")
            .requires(PermissionPredicates.require(bucksId, true))
            .executes(ctx -> balance(ctx.getSource()))

            .then(Commands.literal("pay")
                    .then(Commands.argument("amount", IntegerArgumentType.integer(1))
                            .then(Commands.argument("target", EntityArgument.player())
                                    .executes(ctx -> pay(ctx.getSource(),
                                            IntegerArgumentType.getInteger(ctx, "amount"),
                                            EntityArgument.getPlayer(ctx, "target"))))))

            .then(Commands.literal("request")
                    .then(Commands.argument("amount", IntegerArgumentType.integer(1))
                            .then(Commands.argument("target", EntityArgument.player())
                                    .executes(ctx -> request(ctx.getSource(),
                                            IntegerArgumentType.getInteger(ctx, "amount"),
                                            EntityArgument.getPlayer(ctx, "target"))))))

            .then(Commands.literal("accept")
                    .executes(ctx -> accept(ctx.getSource())))

            .then(Commands.literal("add")
                    .requires(PermissionPredicates.require(bucksAdminId, PermissionLevel.GAMEMASTERS))
                    .then(Commands.argument("amount", IntegerArgumentType.integer(1))
                            .then(Commands.argument("target", EntityArgument.player())
                                    .executes(ctx -> add(ctx.getSource(),
                                            IntegerArgumentType.getInteger(ctx, "amount"),
                                            EntityArgument.getPlayer(ctx, "target"))))))

            .then(Commands.literal("minus")
                    .requires(PermissionPredicates.require(bucksAdminId, PermissionLevel.GAMEMASTERS))
                    .then(Commands.argument("amount", IntegerArgumentType.integer(1))
                            .then(Commands.argument("target", EntityArgument.player())
                                    .executes(ctx -> remove(ctx.getSource(),
                                            IntegerArgumentType.getInteger(ctx, "amount"),
                                            EntityArgument.getPlayer(ctx, "target"))))))

            .then(Commands.literal("reset")
                    .requires(PermissionPredicates.require(bucksAdminId, PermissionLevel.GAMEMASTERS))
                    .then(Commands.argument("target", EntityArgument.player())
                            .executes(ctx -> reset(ctx.getSource(),
                                    EntityArgument.getPlayer(ctx, "target")))))

            .then(Commands.literal("withdraw")
                    .then(Commands.argument("amount", IntegerArgumentType.integer(1))
                            .executes(ctx -> withdraw(
                                    ctx.getSource(),
                                    IntegerArgumentType.getInteger(ctx, "amount")
                            ))))

            .then(Commands.literal("deposit")
                    .executes(ctx -> deposit(ctx.getSource(), 0))
                    .then(Commands.argument("amount", IntegerArgumentType.integer(1))
                            .executes(ctx -> deposit(
                                    ctx.getSource(),
                                    IntegerArgumentType.getInteger(ctx, "amount")
                            ))))

            .then(Commands.literal("leaderboard")
                    .executes(ctx -> leaderboard(ctx.getSource())))

            .then(Commands.literal("records")
                    .executes(ctx -> records(ctx.getSource()))));
    }

    // --- handlers -----------------------------------------------------------

    private static int balance(CommandSourceStack src) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        ServerPlayer player = src.getPlayerOrException();
        int amount = BucksMod.getInstance().getBalance(player.getUUID());

        MutableComponent message = Component.literal("Your balance: ")
                .append(Component.literal(String.valueOf(amount)).withStyle(ChatFormatting.YELLOW))
                .append(Component.literal(" Bucks"));

        src.sendSuccess(() -> message, false);
        return SINGLE_SUCCESS;
    }

    private static int pay(CommandSourceStack src, int amount, ServerPlayer target) {
        ServerPlayer sender = src.getPlayer();
        if (sender == null) {
            src.sendFailure(Component.literal("Card Declined"));
            return 0;
        }
        if (sender.getUUID().equals(target.getUUID())) {
            src.sendFailure(Component.literal("Card Declined"));
            return 0;
        }

        String error = BucksMod.getInstance().transfer(sender.getUUID(), target.getUUID(), amount);
        if (error != null) {
            src.sendFailure(switch (error) {
                case "self" -> Component.literal("You cannot pay yourself.");
                case "card_declined" -> Component.literal("Card Declined");
                default -> Component.literal("Error transferring Bucks.");
            });
            return 0;
        }

        BucksMod.getInstance().addRecord(
                sender.getName().getString(),
                "Pay",
                target.getName().getString(),
                amount
        );

        src.sendSuccess(() -> Component.literal("Paid " + amount + " Bucks to "
                + target.getName().getString() + ". New balance: "
                + BucksMod.getInstance().getBalance(sender.getUUID())), false);

        target.sendSystemMessage(Component.literal("You received " + amount
                + " Bucks from " + sender.getName().getString() + ". New balance: "
                + BucksMod.getInstance().getBalance(target.getUUID())));
        return SINGLE_SUCCESS;
    }

    private static int request(CommandSourceStack src, int amount, ServerPlayer target) {
        ServerPlayer requester = src.getPlayer();
        if (requester == null) {
            src.sendFailure(Component.literal("Only players can request Bucks."));
            return 0;
        }
        if (requester.getUUID().equals(target.getUUID())) {
            src.sendFailure(Component.literal("You cannot request Bucks from yourself."));
            return 0;
        }

        String error = BucksMod.getInstance().request(requester.getUUID(), target.getUUID(), amount);
        if (error != null) {
            src.sendFailure(switch (error) {
                case "already_pending" -> Component.literal(target.getName().getString()
                        + " already has a pending request.");
                case "invalid_amount" -> Component.literal("Invalid amount.");
                case "self" -> Component.literal("You cannot request Bucks from yourself.");
                default -> Component.literal("Error requesting Bucks.");
            });
            return 0;
        }

        src.sendSuccess(() -> Component.literal("Requested " + amount + " Bucks from "
                + target.getName().getString() + " (expires in 60 seconds)."), false);

        target.sendSystemMessage(Component.literal(requester.getName().getString()
                + " requests " + amount + " Bucks from you. Type /bucks accept to pay."));
        return SINGLE_SUCCESS;
    }

    private static int accept(CommandSourceStack src) {
        ServerPlayer receiver = src.getPlayer();
        if (receiver == null) {
            src.sendFailure(Component.literal("Only players can accept requests."));
            return 0;
        }
        EconomyManager eco = BucksMod.getInstance();

        // Capture the requester's UUID BEFORE accepting, because accepting clears the pending request
        EconomyManager.RequestData pending = eco.getPendingRequestOf(receiver.getUUID());
        UUID requesterUuid = pending != null ? pending.requester : null;

        String error = eco.accept(receiver.getUUID());
        if (error != null) {
            src.sendFailure(switch (error) {
                case "none" -> Component.literal("You have no pending request.");
                case "expired" -> Component.literal("That request expired.");
                case "card_declined" -> Component.literal("Card Declined");
                default -> Component.literal("Error accepting request.");
            });
            return 0;
        }

        if (pending != null && requesterUuid != null) {
            ServerPlayer requesterPlayer = getServerPlayer(src, requesterUuid);

            if (requesterPlayer != null) {
                eco.addRecord(
                        requesterPlayer.getName().getString(),
                        "Requested",
                        receiver.getName().getString(),
                        pending.amount
                );
            }
        }

        // success: notify both players
        int newBal = eco.getBalance(receiver.getUUID());
        src.sendSuccess(() -> Component.literal("Paid the requested amount. New balance: " + newBal + " Bucks"), false);

        // notify the requester: "Your request was accepted, your new balance is <amount> Bucks."
        if (requesterUuid != null) {
            ServerPlayer requesterPlayer = getServerPlayer(src, requesterUuid);
            if (requesterPlayer != null) {
                int requesterNewBal = eco.getBalance(requesterPlayer.getUUID());
                requesterPlayer.sendSystemMessage(Component.literal(
                        "Your request was accepted, your new balance is " + requesterNewBal + " Bucks."));
            }
        }
        return SINGLE_SUCCESS;
    }


    private static final int[] WITHDRAW_AMOUNTS = {
            50, 100, 200, 500, 1000, 5000
    };

    private static int withdraw(CommandSourceStack src, int amount) {
        ServerPlayer player = src.getPlayer();

        if (player == null) {
            src.sendFailure(Component.literal("Card Declined"));
            return 0;
        }

        boolean allowed = false;

        for (int denomination : WITHDRAW_AMOUNTS) {
            if (amount == denomination) {
                allowed = true;
                break;
            }
        }

        if (!allowed) {
            src.sendFailure(Component.literal("Card Declined"));
            return 0;
        }

        EconomyManager eco = BucksMod.getInstance();

        // Players in debt cannot withdraw.
        if (eco.getBalance(player.getUUID()) <= 0
                || eco.getBalance(player.getUUID()) < amount) {
            src.sendFailure(Component.literal("Card Declined"));
            return 0;
        }

        if (!hasCashInventorySpace(player, amount)) {
            src.sendFailure(Component.literal("Card Declined"));
            return 0;
        }

        eco.removeBalance(player.getUUID(), amount);
        insertCash(player, amount);

        eco.addRecord(
                player.getName().getString(),
                "Withdrawn",
                "",
                amount
        );

        src.sendSuccess(() -> Component.literal(
                "Withdrawal approved. New balance: "
                        + eco.getBalance(player.getUUID()) + " Bucks."
        ), false);

        return SINGLE_SUCCESS;
    }

    private static int deposit(CommandSourceStack src, int requestedAmount) {
        ServerPlayer player = src.getPlayer();

        if (player == null) {
            src.sendFailure(Component.literal("Only players can deposit Cash."));
            return 0;
        }

        int available = countCash(player);

        if (available == 0) {
            src.sendFailure(Component.literal(
                    "You do not have any Cash in your inventory."
            ));
            return 0;
        }

        int amount = requestedAmount == 0 ? available : requestedAmount;

        if (amount > available) {
            src.sendFailure(Component.literal(
                    "You only have " + available + " Cash in your inventory."
            ));
            return 0;
        }

        removeCash(player, amount);

        EconomyManager eco = BucksMod.getInstance();
        int newBalance = eco.addBalance(player.getUUID(), amount);

        eco.addRecord(
                player.getName().getString(),
                "Deposited",
                "",
                amount
        );

        src.sendSuccess(() -> Component.literal(
                "Deposited " + amount + " Cash. New balance: "
                        + newBalance + " Bucks."
        ), false);

        return SINGLE_SUCCESS;
    }

    private static int countCash(ServerPlayer player) {
        var inventory = player.getInventory();
        int total = 0;

        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);

            if (ModItems.isCash(stack)) {
                total += stack.getCount();
            }
        }

        return total;
    }

    private static void removeCash(ServerPlayer player, int amount) {
        var inventory = player.getInventory();
        int remaining = amount;

        for (int i = 0; i < inventory.getContainerSize() && remaining > 0; i++) {
            ItemStack stack = inventory.getItem(i);

            if (!ModItems.isCash(stack)) {
                continue;
            }

            int take = Math.min(stack.getCount(), remaining);

            stack.shrink(take);
            remaining -= take;

            if (stack.isEmpty()) {
                inventory.setItem(i, ItemStack.EMPTY);
            }
        }

        inventory.setChanged();
    }

    private static boolean hasCashInventorySpace(
            ServerPlayer player, int amount) {

        var inventory = player.getInventory();
        int capacity = 0;
        int maxStackSize = ModItems.createCash(1).getMaxStackSize();

        // Main inventory and hotbar: 36 slots.
        for (int i = 0; i < Math.min(36, inventory.getContainerSize()); i++) {
            ItemStack stack = inventory.getItem(i);

            if (stack.isEmpty()) {
                capacity += maxStackSize;
            } else if (ModItems.isCash(stack)) {
                capacity += maxStackSize - stack.getCount();
            }
        }

        return capacity >= amount;
    }

    private static void insertCash(ServerPlayer player, int amount) {
        var inventory = player.getInventory();
        int remaining = amount;
        int maxStackSize = ModItems.createCash(1).getMaxStackSize();

        // Fill existing Cash stacks first.
        for (int i = 0; i < Math.min(36, inventory.getContainerSize())
                && remaining > 0; i++) {

            ItemStack stack = inventory.getItem(i);

            if (ModItems.isCash(stack)
                    && stack.getCount() < maxStackSize) {

                int space = maxStackSize - stack.getCount();
                int insert = Math.min(space, remaining);

                stack.grow(insert);
                remaining -= insert;
            }
        }

        // Then use empty slots.
        for (int i = 0; i < Math.min(36, inventory.getContainerSize())
                && remaining > 0; i++) {

            if (inventory.getItem(i).isEmpty()) {
                int insert = Math.min(maxStackSize, remaining);

                inventory.setItem(
                        i,
                        ModItems.createCash(insert)
                );

                remaining -= insert;
            }
        }

        inventory.setChanged();
    }


    private static ServerPlayer getServerPlayer(CommandSourceStack src, UUID uuid) {
        if (src.getServer() == null) return null;
        return src.getServer().getPlayerList().getPlayer(uuid);
    }

    /** OP-only: /bucks add <amount> [player] */
    private static int add(CommandSourceStack src, int amount, ServerPlayer target) {
        EconomyManager eco = BucksMod.getInstance();
        if (target == null) {
            // add to every registered player, including offline
            for (UUID uuid : eco.getAllPlayerUUIDs()) {
                eco.addBalance(uuid, amount);
            }
            src.sendSuccess(() -> Component.literal("Added " + amount + " Bucks to all registered players."), false);
        } else {
            int newBal = eco.addBalance(target.getUUID(), amount);
            src.sendSuccess(() -> Component.literal("Added " + amount + " Bucks to " + target.getName().getString()
                    + ". New balance: " + newBal), false);
        }
        return SINGLE_SUCCESS;
    }

    /** OP-only: /bucks minus <amount> [player] */
    private static int remove(CommandSourceStack src, int amount, ServerPlayer target) {
        EconomyManager eco = BucksMod.getInstance();
        if (target == null) {
            // remove from every registered player, clamp at 0
            for (UUID uuid : eco.getAllPlayerUUIDs()) {
                eco.removeBalance(uuid, amount);
            }
            src.sendSuccess(() -> Component.literal("Removed " + amount + " Bucks from all registered players (clamped at 0 if needed)."), false);
        } else {
            int newBal = eco.removeBalance(target.getUUID(), amount);
            src.sendSuccess(() -> Component.literal("Removed " + amount + " Bucks from " + target.getName().getString()
                    + ". New balance: " + newBal), false);
        }
        return SINGLE_SUCCESS;
    }

    /** OP-only: /bucks reset [player] */
    private static int reset(CommandSourceStack src, ServerPlayer target) {
        EconomyManager eco = BucksMod.getInstance();
        if (target == null) {
            // reset every registered player to 1000
            for (UUID uuid : eco.getAllPlayerUUIDs()) {
                eco.resetBalance(uuid);
            }
            src.sendSuccess(() -> Component.literal("Reset all registered players to 1,000 Bucks."), false);
        } else {
            eco.resetBalance(target.getUUID());
            src.sendSuccess(() -> Component.literal("Reset " + target.getName().getString() + " to 1,000 Bucks."), false);
        }
        return SINGLE_SUCCESS;
    }

    private static String getPlayerName(CommandSourceStack src, UUID uuid) {
        if (src.getServer() == null) {
            return "Unknown";
        }

        // Check online players first.
        ServerPlayer online = src.getServer().getPlayerList().getPlayer(uuid);
        if (online != null) {
            return online.getName().getString();
        }

        // Check the server's usercache.json.
        try {
            Path userCache = Path.of("usercache.json");

            if (Files.exists(userCache)) {
                JsonArray players = JsonParser
                        .parseString(Files.readString(userCache))
                        .getAsJsonArray();

                for (JsonElement element : players) {
                    JsonObject profile = element.getAsJsonObject();

                    if (profile.get("uuid").getAsString()
                            .equalsIgnoreCase(uuid.toString())) {
                        return profile.get("name").getAsString();
                    }
                }
            }
        } catch (Exception e) {
            BucksMod.LOGGER.error("Could not read Minecraft user cache", e);
        }

        return "Unknown";
    }

    private static int leaderboard(CommandSourceStack src) {
        EconomyManager eco = BucksMod.getInstance();
        Collection<UUID> all = eco.getAllPlayerUUIDs();

        java.util.List<java.util.Map.Entry<String, Integer>> entries =
                new java.util.ArrayList<>();

        for (UUID uuid : all) {
            entries.add(java.util.Map.entry(
                    getPlayerName(src, uuid),
                    eco.getBalance(uuid)
            ));
        }

        entries.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));

        MutableComponent message = Component.empty();
        int limit = Math.min(5, entries.size());

        for (int i = 0; i < limit; i++) {
            var entry = entries.get(i);

            message.append(Component.literal(
                    (i + 1) + ". " + entry.getKey() + " - "
            ));

            message.append(Component.literal(String.valueOf(entry.getValue()))
                    .withStyle(ChatFormatting.YELLOW));

            message.append(Component.literal(" Bucks\n"));
        }

        src.sendSuccess(() -> message, false);
        return SINGLE_SUCCESS;
    }

    private static int records(CommandSourceStack src) {
        EconomyManager eco = BucksMod.getInstance();
        var records = eco.getRecentRecords();

        if (records.isEmpty()) {
            src.sendSuccess(
                    () -> Component.literal("No public transactions recorded yet."),
                    false
            );
            return SINGLE_SUCCESS;
        }

        MutableComponent message = Component.empty();

        // Oldest first, newest last.
        for (int i = records.size() - 1; i >= 0; i--) {
            EconomyManager.TransactionRecord record = records.get(i);

            message.append(Component.literal(record.player1 + " "));

            message.append(Component.literal(record.type)
                    .withStyle(ChatFormatting.GREEN));

            if (record.player2 != null && !record.player2.isBlank()) {
                message.append(Component.literal(" " + record.player2 + " "));
            } else {
                message.append(Component.literal(" "));
            }

            message.append(Component.literal(String.valueOf(record.amount))
                    .withStyle(ChatFormatting.YELLOW));

            message.append(Component.literal(" Bucks\n"));
        }

        src.sendSuccess(() -> message, false);
        return SINGLE_SUCCESS;
    }
}