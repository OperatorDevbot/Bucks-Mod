package com.example.bucksmod;

import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.network.chat.Component;

public final class ModItems {

    private static final String CASH_MARKER = "bucksmod_cash";

    private ModItems() {}

    // Creates physical Cash using vanilla Paper.
    public static ItemStack createCash(int amount) {
        ItemStack cash = new ItemStack(Items.PAPER, amount);

        CompoundTag tag = new CompoundTag();
        tag.putBoolean(CASH_MARKER, true);

        cash.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        cash.set(DataComponents.CUSTOM_NAME, Component.literal("Cash"));

        return cash;
    }

    // Checks whether an item is genuine Bucks-Mod Cash.
    public static boolean isCash(ItemStack stack) {
        if (!stack.is(Items.PAPER)) {
            return false;
        }

        CustomData data = stack.get(DataComponents.CUSTOM_DATA);

        return data != null
                && data.copyTag().getBooleanOr(CASH_MARKER, false);
    }

    public static void initialize() {
    }
}