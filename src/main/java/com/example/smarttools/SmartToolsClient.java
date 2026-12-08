package com.example.smarttools;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;

public class SmartToolsClient implements ClientModInitializer {
    private static int previousSlot = -1;
    private static int swappedSlot = -1;
    private static boolean isSwapped = false;
    private static boolean inCombat = false;
    private static int combatCooldownTicks = 0;
    private static int prevHurtTime = 0;

    private static final int DURABILITY_SAFETY_BUFFER = 5;
    private static final int COMBAT_TIMEOUT_TICKS = 50; // 2.5 seconds of combat readiness

    @Override
    public void onInitializeClient() {
        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
    }

    private void onClientTick(Minecraft client) {
        if (client.player == null || client.level == null) {
            reset();
            prevHurtTime = 0;
            return;
        }

        // Creative / Spectator guard
        if (client.gameMode == null || client.gameMode.getPlayerMode() == GameType.CREATIVE || client.gameMode.getPlayerMode() == GameType.SPECTATOR) {
            if (isSwapped) reset();
            prevHurtTime = 0;
            return;
        }

        Inventory inventory = client.player.getInventory();

        // Manual player override: if player scrolled or selected another slot manually, honor it
        if (isSwapped && inventory.getSelectedSlot() != swappedSlot) {
            reset();
        }

        // --- 1. DEFENSIVE TRIGGER: Player hurt by a mob ---
        int currentHurtTime = client.player.hurtTime;
        boolean justHurt = currentHurtTime > 0 && prevHurtTime == 0;
        prevHurtTime = currentHurtTime;

        LivingEntity lastHurtBy = client.player.getLastHurtByMob();
        boolean hurtByMob = justHurt && lastHurtBy != null
                && (client.player.tickCount - client.player.getLastHurtByMobTimestamp() <= 10);

        if (hurtByMob) {
            triggerCombat(client, inventory);
        }

        // --- 2. OFFENSIVE TRIGGER: Player attacks an entity ---
        boolean isAttacking = client.options.keyAttack.isDown();
        if (isAttacking && client.hitResult != null && client.hitResult.getType() == HitResult.Type.ENTITY) {
            EntityHitResult entityHit = (EntityHitResult) client.hitResult;
            if (entityHit.getEntity() instanceof LivingEntity living && !(living instanceof ArmorStand)) {
                triggerCombat(client, inventory);
            }
        }

        // --- 3. COMBAT STATE MANAGEMENT ---
        if (inCombat) {
            if (combatCooldownTicks > 0) {
                combatCooldownTicks--;
            } else {
                // Combat ended: return to previous item
                if (isSwapped && previousSlot != -1) {
                    equipSlot(client, inventory, previousSlot);
                }
                reset();
            }
            return; // Don't run mining checks while actively in combat mode
        }

        // --- 4. MINING TOOL SELECTION (OUT OF COMBAT) ---
        if (!isAttacking) {
            if (isSwapped && previousSlot != -1) {
                equipSlot(client, inventory, previousSlot);
                reset();
            }
            return;
        }

        if (client.hitResult != null && client.hitResult.getType() == HitResult.Type.BLOCK) {
            BlockHitResult hitResult = (BlockHitResult) client.hitResult;
            BlockPos pos = hitResult.getBlockPos();
            BlockState state = client.level.getBlockState(pos);

            if (state.isAir() || state.getDestroySpeed(client.level, pos) < 0) {
                return;
            }

            int bestSlot = findBestHotbarTool(inventory, state);
            if (bestSlot != -1 && bestSlot != inventory.getSelectedSlot()) {
                if (!isSwapped) {
                    previousSlot = inventory.getSelectedSlot();
                    isSwapped = true;
                }
                swappedSlot = bestSlot;
                equipSlot(client, inventory, bestSlot);
            }
        }
    }

    private void triggerCombat(Minecraft client, Inventory inventory) {
        combatCooldownTicks = COMBAT_TIMEOUT_TICKS;
        inCombat = true;

        ItemStack currentStack = inventory.getItem(inventory.getSelectedSlot());
        if (currentStack.is(ItemTags.SWORDS) && isSafeToUse(currentStack)) {
            return; // Already holding a safe sword
        }

        int swordSlot = findBestSword(inventory);
        if (swordSlot != -1 && swordSlot != inventory.getSelectedSlot()) {
            if (!isSwapped) {
                previousSlot = inventory.getSelectedSlot();
                isSwapped = true;
            }
            swappedSlot = swordSlot;
            equipSlot(client, inventory, swordSlot);
        }
    }

    /**
     * Finds the best sword in the hotbar (slots 0-8), prioritizing higher tier materials.
     */
    private int findBestSword(Inventory inventory) {
        int bestSlot = -1;
        int highestMaxDurability = -1;

        for (int i = 0; i < 9; i++) {
            ItemStack stack = inventory.getItem(i);
            if (stack.isEmpty() || !stack.is(ItemTags.SWORDS) || !isSafeToUse(stack)) {
                continue;
            }

            // Max durability accurately sorts tiers: Netherite (2031) > Diamond (1561) > Iron (250) > etc.
            int tierScore = stack.getMaxDamage();
            if (tierScore > highestMaxDurability) {
                highestMaxDurability = tierScore;
                bestSlot = i;
            }
        }
        return bestSlot;
    }

    private int findBestHotbarTool(Inventory inventory, BlockState state) {
        int bestSlot = -1;
        float highestSpeed = 1.0f;
        boolean currentIsEffective = false;

        ItemStack currentStack = inventory.getItem(inventory.getSelectedSlot());
        if (isSafeToUse(currentStack)) {
            highestSpeed = currentStack.getDestroySpeed(state);
            currentIsEffective = currentStack.isCorrectToolForDrops(state);
        }

        for (int i = 0; i < 9; i++) {
            ItemStack stack = inventory.getItem(i);
            if (stack.isEmpty() || !isSafeToUse(stack)) {
                continue;
            }

            float speed = stack.getDestroySpeed(state);
            boolean effective = stack.isCorrectToolForDrops(state);

            if (effective && !currentIsEffective) {
                highestSpeed = speed;
                currentIsEffective = true;
                bestSlot = i;
            } else if (effective == currentIsEffective && speed > highestSpeed) {
                highestSpeed = speed;
                bestSlot = i;
            }
        }

        return bestSlot;
    }

    private void equipSlot(Minecraft client, Inventory inventory, int slot) {
        inventory.setSelectedSlot(slot);
        if (client.getConnection() != null) {
            client.getConnection().send(new ServerboundSetCarriedItemPacket(slot));
        }
    }

    private boolean isSafeToUse(ItemStack stack) {
        if (!stack.isDamageableItem()) {
            return true;
        }
        return (stack.getMaxDamage() - stack.getDamageValue()) > DURABILITY_SAFETY_BUFFER;
    }

    private static void reset() {
        previousSlot = -1;
        swappedSlot = -1;
        isSwapped = false;
        inCombat = false;
        combatCooldownTicks = 0;
    }
}
