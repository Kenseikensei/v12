package net.glassbot;

import net.minecraft.block.BarrelBlock;
import net.minecraft.block.Blocks;
import net.minecraft.block.BlockState;
import net.minecraft.block.ChestBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.FoodComponent;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.SelectMerchantTradeC2SPacket;
import net.minecraft.registry.Registries;
import net.minecraft.screen.CraftingScreenHandler;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.MerchantScreenHandler;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.village.TradeOffer;
import net.minecraft.village.TradeOfferList;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** One Job = one self-contained task (eat, deposit, restock, craft, travel, visit a villager). Ticked once per client tick. */
final class Jobs {
    private Jobs() {}

    enum R { RUNNING, DONE, FAILED }

    /** If something is stuck on the cursor or in the 2x2 crafting grid, put it back into the inventory. */
    static void tidyInventoryUi(Bot bot) {
        ClientPlayerEntity p = bot.mc.player;
        if (p == null || p.currentScreenHandler != p.playerScreenHandler) return;
        PlayerScreenHandler h = p.playerScreenHandler;
        for (int s = 1; s <= 4; s++) {
            if (!h.getSlot(s).getStack().isEmpty()) bot.mc.interactionManager.clickSlot(h.syncId, s, 0, SlotActionType.QUICK_MOVE, p);
        }
        if (!h.getCursorStack().isEmpty()) {
            for (int s = 9; s <= 44; s++) {
                if (h.getSlot(s).getStack().isEmpty()) { bot.mc.interactionManager.clickSlot(h.syncId, s, 0, SlotActionType.PICKUP, p); break; }
            }
        }
    }

    static abstract class Job {
        final Bot bot;
        final MinecraftClient mc;
        Job(Bot bot) { this.bot = bot; this.mc = bot.mc; }
        abstract R tick();
        void abort() { bot.walker.stop(); }
    }

    // ---------------------------------------------------------------- eating
    static final class EatJob extends Job {
        static final Set<String> NEVER = Set.of("rotten_flesh", "spider_eye", "poisonous_potato", "pufferfish",
                "chicken", "golden_apple", "enchanted_golden_apple", "chorus_fruit", "golden_carrot", "suspicious_stew");
        private int phase, t, startFood;

        EatJob(Bot bot) { super(bot); }

        static int bestFood(ClientPlayerEntity p) {
            int best = -1;
            float bestSat = -1;
            for (int i = 0; i < 36; i++) {
                ItemStack s = p.getInventory().getStack(i);
                FoodComponent f = s.get(DataComponentTypes.FOOD);
                if (f == null || NEVER.contains(Registries.ITEM.getId(s.getItem()).getPath())) continue;
                if (f.saturation() > bestSat) { bestSat = f.saturation(); best = i; }
            }
            return best;
        }

        @Override R tick() {
            ClientPlayerEntity p = mc.player;
            switch (phase) {
                case 0 -> {
                    startFood = p.getHungerManager().getFoodLevel();
                    int best = bestFood(p);
                    if (best < 0) return R.FAILED;
                    int hotbar = best < 9 ? best : 8;
                    if (best >= 9) mc.interactionManager.clickSlot(p.playerScreenHandler.syncId, best, 8, SlotActionType.SWAP, p);
                    p.getInventory().setSelectedSlot(hotbar);
                    p.setPitch(-90f);                      // look at the sky so nothing in front of us gets clicked
                    mc.options.sneakKey.setPressed(false);
                    phase = 1;
                    t = 0;
                }
                case 1 -> {
                    if (++t >= 3) {
                        mc.interactionManager.interactItem(p, Hand.MAIN_HAND);   // start eating explicitly...
                        mc.options.useKey.setPressed(true);                      // ...and keep holding "use" until finished
                        phase = 2;
                        t = 0;
                    }
                }
                case 2 -> {
                    t++;
                    if ((t > 8 && !p.isUsingItem()) || t > 70) { mc.options.useKey.setPressed(false); phase = 3; t = 0; }
                }
                case 3 -> {
                    t++;
                    int now = p.getHungerManager().getFoodLevel();
                    if (now > startFood) { bot.log("ate: food " + startFood + " -> " + now); return R.DONE; }
                    if (t >= 12) { bot.log("eating had no effect (food still " + now + ")"); return R.FAILED; }
                }
                default -> { }
            }
            return R.RUNNING;
        }

        @Override void abort() { mc.options.useKey.setPressed(false); }
    }

    // ---------------------------------------------------------------- walking to far-away villagers
    /** Walks to where a villager was last seen so it loads into view (entities only exist near the player). */
    static final class TravelJob extends Job {
        private final UUID id;
        private final Vec3d target;
        private int total;

        TravelJob(Bot bot, UUID id) {
            super(bot);
            this.id = id;
            Bot.VState s = bot.vs(id);
            this.target = new Vec3d(s.x, s.y + 0.9, s.z);
            bot.walker.reset();
            bot.log("travelling to a far-away villager (" + (int) Math.hypot(s.x - mc.player.getX(), s.z - mc.player.getZ()) + " blocks)");
        }

        private void miss() {
            Bot.VState s = bot.vs(id);
            s.misses++;
            s.next = System.currentTimeMillis() + 300_000L;
            bot.log("villager not found at its last known spot - will look again in 5 minutes");
        }

        @Override R tick() {
            if (++total > 3000) { bot.walker.stop(); miss(); return R.FAILED; }
            if (total % 10 == 0 && bot.isLoaded(id)) { bot.walker.stop(); return R.DONE; }
            if (bot.walker.step(target, 5.0)) { miss(); return R.DONE; }
            if (bot.walker.hopeless()) { bot.walker.stop(); miss(); return R.FAILED; }
            return R.RUNNING;
        }
    }

    // ---------------------------------------------------------------- shared walk / open / work / close logic
    static abstract class ScreenJob extends Job {
        private int phase, wait, tries, cooldown, total, settle;
        int nextDelay = -1;       // a job can set this to choose the wait before its next work() step
        boolean failed;
        String failReason = "";
        String abortReason;      // set by open() to stop the job immediately

        ScreenJob(Bot bot) { super(bot); bot.walker.reset(); }

        abstract Vec3d target();
        abstract double reach();
        abstract void open();
        abstract boolean screenOpen();
        /** @return 0 = keep going, 1 = finished, -1 = failed (set failReason) */
        abstract int work();
        abstract void onFinish(boolean ok);
        void face() { }
        boolean relax() { return false; }
        boolean gone() { return false; }
        boolean loud() { return false; }           // report failures in chat (not just the GUI log)
        String label() { return "job"; }
        boolean needLos() { return false; }                 // require a clear line of sight from where we stand
        Set<Long> losIgnore() { return null; }              // cells that don't block that line (the target itself)
        String hint() { return ""; }                        // extra advice appended to "window did not open"

        private R fail(String why) {
            failed = true;
            failReason = why;
            String msg = label() + ": " + why + (why.startsWith("window did not open") ? hint() : "");
            bot.lastFailure = msg;
            if (loud()) bot.say(msg); else bot.log(msg);
            if (mc.player != null && mc.player.currentScreenHandler != mc.player.playerScreenHandler) mc.player.closeHandledScreen();
            finish(false);
            return R.FAILED;
        }

        @Override R tick() {
            if (++total > 1500) return fail("timed out");   // ~75 s safety net
            if (gone()) return fail("target went out of range");
            switch (phase) {
                case 0 -> {
                    if (bot.walker.step(target(), reach(), needLos(), losIgnore())) phase = 1;
                    else if (bot.walker.hopeless()) {
                        if (relax()) bot.walker.reset();
                        else return fail("no walkable route to it (blocked?)");
                    }
                }
                case 1 -> {
                    if (cooldown > 0) cooldown--;
                    else if (tries >= 4) return fail("window did not open (4 attempts)");
                    else {
                        tries++;
                        mc.options.sneakKey.setPressed(false);
                        face();            // the new rotation is only sent to the server next tick, so wait before clicking
                        phase = 6;
                        wait = 3;
                        settle = 0;
                    }
                }
                case 6 -> {
                    Vec3d vel = mc.player.getVelocity();            // don't click while still sliding to a stop
                    if (--wait <= 0 && (vel.x * vel.x + vel.z * vel.z < 0.002 || ++settle > 15)) {
                        bot.log("opening (attempt " + tries + ")");
                        open();
                        if (abortReason != null) return fail(abortReason);
                        phase = 2;
                        wait = 0;
                    }
                }
                case 2 -> {
                    if (screenOpen()) { phase = 3; cooldown = 3; bot.log("window opened"); }
                    else if (++wait > 40) { phase = 1; cooldown = 4; }
                }
                case 3 -> {
                    if (cooldown > 0) cooldown--;
                    else {
                        int r = work();
                        cooldown = nextDelay >= 0 ? nextDelay : bot.clickDelay();
                        nextDelay = -1;
                        if (r != 0) { failed = r < 0; phase = 4; }
                    }
                }
                case 4 -> { mc.player.closeHandledScreen(); phase = 5; wait = 4; }
                case 5 -> {
                    if (--wait <= 0) {
                        if (failed) { String msg = label() + ": " + failReason; bot.lastFailure = msg; if (loud()) bot.say(msg); else bot.log(msg); }
                        finish(!failed);
                        return failed ? R.FAILED : R.DONE;
                    }
                }
                default -> { }
            }
            return R.RUNNING;
        }

        private void finish(boolean ok) { bot.walker.stop(); mc.options.useKey.setPressed(false); onFinish(ok); }

        @Override void abort() {
            super.abort();
            if (mc.player != null && mc.player.currentScreenHandler != mc.player.playerScreenHandler) mc.player.closeHandledScreen();
        }
    }

    // ---------------------------------------------------------------- chest jobs
    static abstract class ChestJob extends ScreenJob {
        final BlockPos pos;
        private int attempts, lastSlot = -1, lastCount, stagnant, usePress, stage;

        ChestJob(Bot bot, BlockPos pos) { super(bot); this.pos = pos; }

        // stage 0: within 4.2 blocks AND a clear view of the chest; 1: within 5.0 with a clear view; 2: within 5.0, any view
        @Override Vec3d target() { return Vec3d.ofCenter(pos); }
        @Override double reach() { return stage == 0 ? 4.2 : 5.0; }
        @Override boolean needLos() { return stage < 2; }
        @Override Set<Long> losIgnore() {
            Set<Long> s = new HashSet<>();
            s.add(pos.asLong());
            BlockPos o = otherHalf(mc.world.getBlockState(pos));
            if (o != null) s.add(o.asLong());
            return s;
        }
        @Override boolean relax() {
            if (stage >= 2) return false;
            stage++;
            bot.log(stage == 1 ? "no clear view from 4 blocks - trying from up to 5 blocks" : "no spot with a clear view - trying anyway");
            return true;
        }
        @Override void face() { Util.lookAt(mc.player, Vec3d.ofCenter(pos)); }
        @Override boolean loud() { return true; }
        @Override String hint() {
            return " | Check: is a solid block directly above the chest? Can you open it by hand from where the bot stands? "
                    + "Is it inside a protected claim? Then send me /glassbot log";
        }
        @Override boolean screenOpen() {
            if (usePress > 0 && --usePress == 0) mc.options.useKey.setPressed(false);
            return mc.player.currentScreenHandler instanceof GenericContainerScreenHandler;
        }
        @Override void abort() { mc.options.useKey.setPressed(false); super.abort(); }

        private static boolean isContainer(BlockState st) {
            return st.getBlock() instanceof ChestBlock || st.getBlock() instanceof BarrelBlock;
        }

        /** The other half of a double chest (or null). */
        private BlockPos otherHalf(BlockState st) {
            if (!(st.getBlock() instanceof ChestBlock)) return null;
            if (st.get(ChestBlock.CHEST_TYPE).name().equals("SINGLE")) return null;
            for (Direction d : Direction.values()) {
                if (d.getAxis().isVertical()) continue;
                BlockPos np = pos.offset(d);
                BlockState ns = mc.world.getBlockState(np);
                if (ns.getBlock() instanceof ChestBlock && !ns.get(ChestBlock.CHEST_TYPE).name().equals("SINGLE")
                        && ns.get(ChestBlock.FACING) == st.get(ChestBlock.FACING)) return np;
            }
            return null;
        }

        /**
         * Each attempt tries something different: 1) click the face the crosshair is on, 2) the other half of the
         * double chest, 3) the nearest face again, 4) a real right-click via the use key (exactly what a player does).
         */
        @Override void open() {
            attempts++;
            ClientPlayerEntity p = mc.player;
            BlockState st = mc.world.getBlockState(pos);
            if (!isContainer(st)) {
                abortReason = "no chest at " + pos.toShortString() + " (found " + st.getBlock().getName().getString()
                        + ") - set it again with /glassbot emeraldchest or /glassbot glasschest";
                return;
            }
            BlockPos other = otherHalf(st);
            BlockPos tgt = (attempts % 2 == 0 && other != null) ? other : pos;
            Vec3d eye = new Vec3d(p.getX(), p.getEyeY(), p.getZ());
            Vec3d c = Vec3d.ofCenter(tgt);
            BlockPos above = tgt.up();
            BlockState aboveState = mc.world.getBlockState(above);
            boolean solidAbove = !aboveState.getCollisionShape(mc.world, above).isEmpty();
            bot.log(String.format("chest %s: eye distance %.1f, block above: %s%s", tgt.toShortString(), eye.distanceTo(c),
                    aboveState.getBlock().getName().getString(), solidAbove ? " (SOLID)" : ""));

            if (attempts == 4) {
                Util.lookAt(p, c);
                mc.options.useKey.setPressed(true);
                usePress = 3;
                bot.log("trying a real right-click on the chest");
                return;
            }
            BlockHitResult hit = null;
            if (mc.crosshairTarget instanceof BlockHitResult bh && bh.getType() == HitResult.Type.BLOCK) {
                if (bh.getBlockPos().equals(tgt)) hit = bh;
                else bot.log("something is in the way: the crosshair is on "
                        + mc.world.getBlockState(bh.getBlockPos()).getBlock().getName().getString() + ", not the chest");
            }
            if (hit == null) {
                Direction side = Util.nearestFace(eye, c);
                hit = new BlockHitResult(Util.facePoint(c, side), side, tgt, false);
            }
            var r = mc.interactionManager.interactBlock(p, Hand.MAIN_HAND, hit);
            bot.log("interact result: " + r + ", face " + hit.getSide());
        }

        /** Free room for `item` inside the container part of the open window. */
        static int space(ScreenHandler h, int containerSize, Item item) {
            int s = 0;
            for (int i = 0; i < containerSize; i++) {
                ItemStack st = h.getSlot(i).getStack();
                if (st.isEmpty()) s += item.getMaxCount();
                else if (st.isOf(item)) s += st.getMaxCount() - st.getCount();
            }
            return s;
        }

        /** Shift-click a slot. Returns true if the same slot keeps showing the same count `limit` times (nothing is moving). */
        boolean clickSlot(ScreenHandler h, int i, int limit) {
            int count = h.getSlot(i).getStack().getCount();
            stagnant = (i == lastSlot && count == lastCount) ? stagnant + 1 : 0;
            if (stagnant >= limit) return true;
            lastSlot = i;
            lastCount = count;
            mc.interactionManager.clickSlot(h.syncId, i, 0, SlotActionType.QUICK_MOVE, mc.player);
            return false;
        }
    }

    static final class DepositJob extends ChestJob {
        private final int startGlass;
        private boolean full;
        DepositJob(Bot bot, BlockPos pos) { super(bot, pos); startGlass = Util.count(mc.player, Items.GLASS); }
        @Override String label() { return "glass chest"; }

        @Override int work() {
            ScreenHandler h = mc.player.currentScreenHandler;
            int containerSize = h.slots.size() - 36;
            if (space(h, containerSize, Items.GLASS) <= 0) { full = true; return 1; }   // nothing more fits
            for (int i = containerSize; i < h.slots.size(); i++) {
                if (!h.getSlot(i).getStack().isOf(Items.GLASS)) continue;               // ONLY glass is ever deposited
                if (clickSlot(h, i, 12)) { failReason = "the chest is not accepting items (server lag?)"; return -1; }
                return 0;
            }
            return 1;
        }

        @Override void onFinish(boolean ok) {
            int moved = startGlass - Util.count(mc.player, Items.GLASS);
            if (moved > 0) bot.progress();
            bot.say("deposited " + moved + " glass" + (full ? " - the chest is now full" : ""));
            if (full && Util.count(mc.player, Items.GLASS) > 0) bot.finishDeposit = true;   // go to the next chest right away
            if (full) {
                bot.backoffChest(pos, moved == 0 ? 60_000 : 45_000);          // hoppers drain it slowly - use the next chest meanwhile
                if (moved == 0) bot.say("this glass chest is full - trying the next one, or waiting for the hoppers");
            } else if (!ok) {
                bot.backoffChest(pos, 60_000);
            }
        }
    }

    static final class RestockJob extends ChestJob {
        private final int startEquiv;
        private int phase, srcSlot, dstSlot, wantN, placed;
        RestockJob(Bot bot, BlockPos pos) { super(bot, pos); startEquiv = equiv(); }
        @Override String label() { return "emerald chest"; }

        private int equiv() { return Util.count(mc.player, Items.EMERALD) + 9 * Util.count(mc.player, Items.EMERALD_BLOCK); }

        @Override int work() {
            ClientPlayerEntity p = mc.player;
            ScreenHandler h = p.currentScreenHandler;
            int containerSize = h.slots.size() - 36;

            if (phase == 1) {                              // in the middle of taking only PART of a stack of blocks
                int burst = Math.min(8, wantN - placed);
                for (int k = 0; k < burst; k++) mc.interactionManager.clickSlot(h.syncId, dstSlot, 1, SlotActionType.PICKUP, p);   // right-click = place one
                placed += burst;
                if (placed >= wantN) {
                    mc.interactionManager.clickSlot(h.syncId, srcSlot, 0, SlotActionType.PICKUP, p);   // return the rest to the chest
                    phase = 0;
                }
                return 0;
            }
            if (equiv() >= bot.cfg.withdrawAmount) return 1;

            if (bot.cfg.useEmeraldBlocks) {                // blocks first (compact) - but only as many as we need AND have room for
                int need = (int) Math.ceil((bot.cfg.withdrawAmount - equiv()) / 9.0);
                int fit = (Util.freeSlots(p) * 64) / 9;    // blocks whose emeralds will fit once crafted
                for (int i = 0; i < containerSize; i++) {
                    ItemStack st = h.getSlot(i).getStack();
                    if (!st.isOf(Items.EMERALD_BLOCK)) continue;
                    int n = Math.min(Math.min(st.getCount(), need), fit);
                    if (n < 1) continue;
                    if (n >= st.getCount()) return clickSlot(h, i, 12) ? 1 : 0;     // the whole stack
                    int dst = -1;
                    for (int j = containerSize; j < h.slots.size(); j++) {
                        if (h.getSlot(j).getStack().isEmpty()) { dst = j; break; }
                    }
                    if (dst < 0) continue;
                    srcSlot = i;
                    dstSlot = dst;
                    wantN = n;
                    placed = 0;
                    mc.interactionManager.clickSlot(h.syncId, i, 0, SlotActionType.PICKUP, p);   // pick the stack up...
                    phase = 1;                                                                      // ...and place n of them
                    return 0;
                }
            }
            if (Util.roomFor(p, Items.EMERALD) <= 0) return 1;
            for (int i = 0; i < containerSize; i++) {
                if (!h.getSlot(i).getStack().isOf(Items.EMERALD)) continue;
                return clickSlot(h, i, 12) ? 1 : 0;
            }
            return 1;
        }

        @Override void onFinish(boolean ok) {
            int got = equiv() - startEquiv;
            bot.lastRestock = System.currentTimeMillis();
            if (got > 0) bot.progress();
            bot.say("took emeralds worth " + got + " from the chest (blocks count as 9)");
            if (got <= 0 || !ok) {
                bot.emeraldBackoff = System.currentTimeMillis() + 60_000;
                if (got <= 0) bot.say("the emerald chest has nothing usable right now - will retry in a minute");
            }
        }
    }

    // ---------------------------------------------------------------- crafting blocks -> emeralds
    /**
     * The crafting steps, shared by the inventory crafter and the crafting-table crafter. Works on whatever window is
     * open (slot 0 = result, slot 1.. = grid). Crafts as many blocks as there is room for, verifies every step, and
     * describes exactly what it saw if something goes wrong.
     */
    static final class Crafter {
        private final Bot bot;
        private final MinecraftClient mc;
        private int phase, tries, placed, want, srcSlot = -1;
        int wait;                     // ticks the caller should wait before calling step() again
        String fail = "";
        final int startEm;

        Crafter(Bot bot) {
            this.bot = bot;
            this.mc = bot.mc;
            this.startEm = Util.count(mc.player, Items.EMERALD);
        }

        private int delay() { return bot.clickDelay() + bot.craftSlow; }

        private void click(ScreenHandler h, int slot, int button, SlotActionType type) {
            mc.interactionManager.clickSlot(h.syncId, slot, button, type, mc.player);
        }

        private String describe(ScreenHandler h) {
            ItemStack r = h.getSlot(0).getStack(), g = h.getSlot(1).getStack(), c = h.getCursorStack();
            return "result " + r.getCount() + "x " + r.getName().getString() + ", grid " + g.getCount() + "x " + g.getName().getString()
                    + ", cursor " + c.getCount() + "x " + c.getName().getString() + ", free slots " + Util.freeSlots(mc.player)
                    + ", ping " + bot.pingTicks() * 50 + "ms";
        }

        private int failWith(String why, ScreenHandler h) {
            fail = why + " [step " + phase + ": " + describe(h) + "]";
            return -1;
        }

        /** @return 0 = running, 1 = done, -1 = failed (see `fail`) */
        int step(ScreenHandler h, int invStart, int invEnd, int gridEnd) {
            int d = delay();
            wait = d;
            ClientPlayerEntity p = mc.player;
            int end = Math.min(invEnd, h.slots.size());
            switch (phase) {
                case 0: {                                   // empty the cursor and the grid first
                    if (!h.getCursorStack().isEmpty()) {
                        for (int s = invStart; s < end; s++) {
                            if (h.getSlot(s).getStack().isEmpty()) { click(h, s, 0, SlotActionType.PICKUP); return 0; }
                        }
                        return failWith("something is on the cursor and there is no free slot to put it in", h);
                    }
                    for (int s = 1; s <= gridEnd; s++) {
                        if (!h.getSlot(s).getStack().isEmpty()) { click(h, s, 0, SlotActionType.QUICK_MOVE); return 0; }
                    }
                    phase = 1;
                    wait = 0;
                    return 0;
                }
                case 1: {                                   // pick up a stack of emerald blocks
                    srcSlot = -1;
                    for (int s = invStart; s < end; s++) {
                        if (h.getSlot(s).getStack().isOf(Items.EMERALD_BLOCK)) { srcSlot = s; break; }
                    }
                    if (srcSlot < 0) return failWith("no emerald blocks in the inventory", h);
                    int stack = h.getSlot(srcSlot).getStack().getCount();
                    int room = Util.roomFor(p, Items.EMERALD);
                    want = room + 64 >= 9 * stack ? stack : Math.min(stack, room / 9);   // whole stack frees its own slot
                    if (want < 1) return failWith("no room for the crafted emeralds", h);
                    click(h, srcSlot, 0, SlotActionType.PICKUP);
                    placed = 0;
                    phase = 2;
                    return 0;
                }
                case 2: {                                   // put them into the grid
                    int stack = h.getCursorStack().getCount();
                    if (want >= stack) {                    // the whole stack
                        click(h, 1, 0, SlotActionType.PICKUP);
                        phase = 3;
                        tries = 0;
                        return 0;
                    }
                    int burst = Math.min(8, want - placed); // only part of it: one block per right-click
                    for (int k = 0; k < burst; k++) click(h, 1, 1, SlotActionType.PICKUP);
                    placed += burst;
                    if (placed >= want) {
                        click(h, srcSlot, 0, SlotActionType.PICKUP);   // return the rest
                        phase = 3;
                        tries = 0;
                    }
                    return 0;
                }
                case 3: {                                   // wait for the server to show the result
                    if (h.getSlot(0).getStack().isOf(Items.EMERALD)) { phase = 4; wait = 0; return 0; }
                    wait = 1;
                    if (++tries > 60) return failWith("the server never showed a crafting result", h);
                    return 0;
                }
                case 4: {                                   // shift-click the result = craft everything
                    click(h, 0, 0, SlotActionType.QUICK_MOVE);
                    phase = 5;
                    wait = d + 4;
                    return 0;
                }
                case 5: {                                   // return whatever wasn't crafted
                    for (int s = 1; s <= gridEnd; s++) {
                        if (!h.getSlot(s).getStack().isEmpty()) { click(h, s, 0, SlotActionType.QUICK_MOVE); wait = d + 2; }
                    }
                    phase = 6;
                    tries = 0;
                    return 0;
                }
                default: {                                  // verify: emeralds must have arrived
                    if (Util.count(p, Items.EMERALD) - startEm > 0) return 1;
                    wait = 3;
                    if (++tries > 10) return failWith("no emeralds arrived in the inventory", h);
                    return 0;
                }
            }
        }
    }

    /**
     * Crafts with the 2x2 grid in your inventory. After a failure the next attempt opens the real inventory screen
     * first (and clicks slower), in case the server only accepts crafting clicks from an open inventory.
     */
    static final class CraftJob extends Job {
        private final boolean openScreen;
        private final Crafter crafter;
        private int total, wait;
        private boolean screenOpened;

        CraftJob(Bot bot, boolean openScreen) {
            super(bot);
            this.openScreen = openScreen;
            this.crafter = new Crafter(bot);
        }

        static int blockSlot(ClientPlayerEntity p) {
            for (int i = 0; i < 36; i++) if (p.getInventory().getStack(i).isOf(Items.EMERALD_BLOCK)) return i;
            return -1;
        }

        /** How many blocks from the first stack can be crafted right now (0 = no room at all). */
        static int craftCount(ClientPlayerEntity p) {
            int i = blockSlot(p);
            if (i < 0) return 0;
            int stack = p.getInventory().getStack(i).getCount();
            int room = Util.roomFor(p, Items.EMERALD);
            if (room + 64 >= 9 * stack) return stack;          // whole stack: its own slot is freed once it's in the grid
            return Math.min(stack, room / 9);
        }

        static boolean canCraft(ClientPlayerEntity p) { return craftCount(p) >= 1; }

        private void tidyAndClose() {
            ClientPlayerEntity p = mc.player;
            if (p == null) return;
            Jobs.tidyInventoryUi(bot);
            if (screenOpened && mc.currentScreen != null) p.closeHandledScreen();
            screenOpened = false;
        }

        private R finish(boolean ok, String why) {
            tidyAndClose();
            if (ok) {
                bot.craftFails = 0;
                bot.craftSlow = Math.max(0, bot.craftSlow - 1);
                bot.progress();
                bot.log("crafted " + (Util.count(mc.player, Items.EMERALD) - crafter.startEm) + " emeralds from blocks");
                return R.DONE;
            }
            bot.craftFails++;
            bot.craftSlow = Math.min(8, bot.craftSlow + 2);
            bot.craftBackoff = System.currentTimeMillis() + 8_000;
            bot.say("crafting emeralds failed (" + why + ") - trying another way in a few seconds");
            return R.FAILED;
        }

        @Override void abort() { tidyAndClose(); }

        @Override R tick() {
            if (++total > 700) return finish(false, "timed out");
            if (wait > 0) { wait--; return R.RUNNING; }
            ClientPlayerEntity p = mc.player;
            if (openScreen && !screenOpened) {
                if (mc.currentScreen != null) return finish(false, "a menu is open");
                mc.setScreen(new InventoryScreen(p));
                screenOpened = true;
                wait = 3;
                return R.RUNNING;
            }
            if (!openScreen && mc.currentScreen != null) return finish(false, "a menu is open");
            if (p.currentScreenHandler != p.playerScreenHandler) return finish(false, "a container is open");
            int r = crafter.step(p.playerScreenHandler, 9, 45, 4);
            wait = Math.max(0, crafter.wait - 1);
            if (r > 0) return finish(true, "");
            if (r < 0) return finish(false, crafter.fail);
            return R.RUNNING;
        }
    }

    /** Crafts at a real crafting table (used as the second attempt when one is nearby). */
    static final class TableCraftJob extends ScreenJob {
        private final BlockPos pos;
        private final Crafter crafter;
        private int stage;

        TableCraftJob(Bot bot, BlockPos pos) {
            super(bot);
            this.pos = pos;
            this.crafter = new Crafter(bot);
        }

        @Override String label() { return "crafting table"; }
        @Override boolean loud() { return true; }
        @Override Vec3d target() { return Vec3d.ofCenter(pos); }
        @Override double reach() { return stage == 0 ? 4.0 : 4.8; }
        @Override boolean needLos() { return stage == 0; }
        @Override Set<Long> losIgnore() { Set<Long> s = new HashSet<>(); s.add(pos.asLong()); return s; }
        @Override boolean relax() { if (stage >= 1) return false; stage++; return true; }
        @Override void face() { Util.lookAt(mc.player, Vec3d.ofCenter(pos)); }
        @Override boolean screenOpen() { return mc.player.currentScreenHandler instanceof CraftingScreenHandler; }

        @Override void open() {
            if (!mc.world.getBlockState(pos).isOf(Blocks.CRAFTING_TABLE)) {
                abortReason = "no crafting table at " + pos.toShortString();
                return;
            }
            ClientPlayerEntity p = mc.player;
            Vec3d eye = new Vec3d(p.getX(), p.getEyeY(), p.getZ());
            Vec3d c = Vec3d.ofCenter(pos);
            Direction side = Util.nearestFace(eye, c);
            var r = mc.interactionManager.interactBlock(p, Hand.MAIN_HAND, new BlockHitResult(Util.facePoint(c, side), side, pos, false));
            bot.log("crafting table interact result: " + r);
        }

        @Override int work() {
            ScreenHandler h = mc.player.currentScreenHandler;
            int r = crafter.step(h, 10, 46, 9);
            nextDelay = Math.max(1, crafter.wait);
            if (r < 0) failReason = crafter.fail;
            return r;
        }

        @Override void onFinish(boolean ok) {
            if (ok) {
                bot.craftFails = 0;
                bot.craftSlow = Math.max(0, bot.craftSlow - 1);
                bot.progress();
                bot.log("crafted " + (Util.count(mc.player, Items.EMERALD) - crafter.startEm) + " emeralds at the crafting table");
            } else {
                bot.craftFails++;
                bot.craftSlow = Math.min(8, bot.craftSlow + 2);
                bot.craftBackoff = System.currentTimeMillis() + 8_000;
            }
        }
    }

    // ---------------------------------------------------------------- villager trading
    /**
     * Buys glass from one villager. Every step is verified against what the server actually did:
     * the trade is selected, the emerald input and the result are checked, the click is made, and after the
     * server has had time to answer the glass count must have gone up - otherwise it retries a different way.
     */
    static final class TradeJob extends ScreenJob {
        private final VillagerEntity villager;
        private final Bot.VState state;
        private final int startGlass;
        private int idx = -1, emptyWaits, prepTries, noGain, glassAtClick;
        private boolean traded, listed, awaiting, reselectedForGain, manualForGain;
        private String outcome = "";
        private double reachDist = 2.6;   // start close like a real player; fall back to 3.8 if blocked

        TradeJob(Bot bot, VillagerEntity v) {
            super(bot);
            this.villager = v;
            this.state = bot.state(v);
            this.startGlass = Util.count(mc.player, Items.GLASS);
            bot.trackPos(v);
        }

        @Override String label() { return "villager"; }
        @Override boolean gone() { return villager.isRemoved(); }
        @Override Vec3d target() { return new Vec3d(villager.getX(), villager.getY() + villager.getHeight() * 0.5, villager.getZ()); }
        @Override double reach() { return reachDist; }
        @Override boolean relax() {
            if (reachDist >= 3.8) return false;
            reachDist = 3.8;
            bot.log("can't get closer - trying from here");
            return true;
        }
        @Override void face() { Util.lookAt(mc.player, target()); }
        @Override boolean screenOpen() { return mc.player.currentScreenHandler instanceof MerchantScreenHandler; }

        /** Same two-step interaction the vanilla client does on right-click (interact-at, then interact). */
        @Override void open() {
            ClientPlayerEntity p = mc.player;
            Vec3d hit = new Vec3d(villager.getX(), villager.getY() + villager.getHeight() * 0.6, villager.getZ());
            double dist = new Vec3d(p.getX(), p.getEyeY(), p.getZ()).distanceTo(hit);
            bot.log(String.format("distance %.1f, sneaking %b, asleep %b, holding %s", dist,
                    p.isSneaking(), villager.isSleeping(), p.getMainHandStack().getName().getString()));
            var r1 = mc.interactionManager.interactEntityAtLocation(p, villager, new EntityHitResult(villager, hit), Hand.MAIN_HAND);
            var r2 = r1.isAccepted() ? r1 : mc.interactionManager.interactEntity(p, villager, Hand.MAIN_HAND);
            bot.log("interact results: " + r1 + " / " + r2);
        }

        private void listOffers(TradeOfferList offers) {
            StringBuilder sb = new StringBuilder("offers: ");
            for (int i = 0; i < Math.min(offers.size(), 8); i++) {
                TradeOffer t = offers.get(i);
                ItemStack in = t.getDisplayedFirstBuyItem(), out = t.getSellItem();
                sb.append(in.getCount()).append("x ").append(in.getName().getString())
                  .append(" -> ").append(out.getCount()).append("x ").append(out.getName().getString())
                  .append(t.isDisabled() ? " (sold out)" : "").append("; ");
            }
            bot.log(sb.toString());
        }

        private void selectTrade(MerchantScreenHandler h) {
            h.setRecipeIndex(idx);
            h.switchTo(idx);
            mc.getNetworkHandler().sendPacket(new SelectMerchantTradeC2SPacket(idx));
        }

        /** Fallback: move emeralds into the first input slot by hand (when the automatic fill didn't happen). */
        private void manualFill(MerchantScreenHandler h) {
            if (!h.getCursorStack().isEmpty()) return;
            int src = -1;
            for (int i = 3; i < h.slots.size(); i++) {
                if (h.getSlot(i).getStack().isOf(Items.EMERALD)) { src = i; break; }
            }
            if (src < 0) return;
            mc.interactionManager.clickSlot(h.syncId, src, 0, SlotActionType.PICKUP, mc.player);
            mc.interactionManager.clickSlot(h.syncId, 0, 0, SlotActionType.PICKUP, mc.player);
            if (!h.getCursorStack().isEmpty()) mc.interactionManager.clickSlot(h.syncId, src, 0, SlotActionType.PICKUP, mc.player);
            bot.log("filled the trade input by hand");
        }

        @Override int work() {
            ClientPlayerEntity p = mc.player;
            MerchantScreenHandler h = (MerchantScreenHandler) p.currentScreenHandler;
            TradeOfferList offers = h.getRecipes();
            int delay = bot.clickDelay();

            if (offers.isEmpty()) {                      // offers arrive a moment after the window opens
                if (++emptyWaits > 40) { outcome = "EMPTY"; bot.log("the villager's trade list never arrived"); return 1; }
                return 0;
            }
            if (!listed) { listed = true; listOffers(offers); }
            if (idx < 0) {
                for (int i = 0; i < offers.size(); i++) {
                    TradeOffer o = offers.get(i);
                    if (o.getSellItem().isOf(Items.GLASS) && o.getDisplayedFirstBuyItem().isOf(Items.EMERALD)
                            && o.getDisplayedSecondBuyItem().isEmpty()) { idx = i; break; }
                }
                if (idx < 0) { outcome = "NO_TRADE"; bot.log("no emerald -> glass trade here"); return 1; }
            }
            TradeOffer o = offers.get(idx);
            int cost = o.getDisplayedFirstBuyItem().getCount();

            // The game moves emeralds from the inventory INTO the trade's input slot, so count those too.
            ItemStack in0 = h.getSlot(0).getStack(), in1 = h.getSlot(1).getStack();
            int emeraldsAll = Util.count(p, Items.EMERALD)
                    + (in0.isOf(Items.EMERALD) ? in0.getCount() : 0) + (in1.isOf(Items.EMERALD) ? in1.getCount() : 0);
            int glassNow = Util.count(p, Items.GLASS);

            if (awaiting) {                              // judge the last click now that the server has had time to answer
                awaiting = false;
                if (glassNow > glassAtClick) { traded = true; noGain = 0; bot.tradeOk(); } else noGain++;
            }

            if (o.isDisabled()) { outcome = "SOLD_OUT"; return 1; }
            if (emeraldsAll < cost) { outcome = "NEED_EMERALDS"; return 1; }
            if (Util.glassRoom(p, Items.GLASS, bot.reserveSlots()) < o.getSellItem().getCount()) { outcome = "FULL"; return 1; }

            if (noGain >= 5) {
                failReason = "purchases are not going through (the server keeps rejecting the clicks)";
                bot.slower();
                return -1;
            }
            if (noGain == 2 && !reselectedForGain) {
                reselectedForGain = true;
                bot.log("no glass received - selecting the trade again");
                selectTrade(h);
                nextDelay = delay + 2;
                return 0;
            }
            if (noGain == 3 && !manualForGain) {
                manualForGain = true;
                bot.log("no glass received - filling the trade by hand");
                manualFill(h);
                nextDelay = delay + 2;
                return 0;
            }

            boolean ready = in0.isOf(Items.EMERALD) && in0.getCount() >= cost && !h.getSlot(2).getStack().isEmpty();
            if (!ready) {                                // trade not selected / inputs not filled / no result yet
                if (++prepTries > 4) {
                    if (traded) { outcome = "SOLD_OUT"; return 1; }   // we bought, and now nothing is left to buy
                    failReason = "the trade never became ready (no result in the output slot)";
                    bot.slower();
                    return -1;
                }
                if (prepTries == 3) manualFill(h); else selectTrade(h);
                nextDelay = delay + 1;
                return 0;
            }
            prepTries = 0;
            glassAtClick = glassNow;
            // Shift-click on the result buys repeatedly until stock, emeralds or space run out.
            mc.interactionManager.clickSlot(h.syncId, 2, 0, SlotActionType.QUICK_MOVE, p);
            awaiting = true;
            nextDelay = delay;
            return 0;
        }

        @Override void onFinish(boolean ok) {
            long now = System.currentTimeMillis();
            int gained = Math.max(0, Util.count(mc.player, Items.GLASS) - startGlass);
            bot.addGlass(gained);
            bot.visits++;
            if (ok || gained > 0) bot.lastVisitId = villager.getUuid();   // remember where we are in the line
            if (gained > 0) { bot.progress(); bot.log("bought " + gained + " glass (total " + bot.totalGlass + ")"); }
            if (!ok) {
                state.fails++;
                boolean unreachable = failReason.contains("route");
                state.next = now + (unreachable ? 120_000L : Math.min(5 * 60_000L, 20_000L << Math.min(state.fails, 4)));
                state.interrupted = gained > 0;   // bought some then got stuck: finish this one first next time
                return;
            }
            state.fails = 0;
            switch (outcome) {
                case "SOLD_OUT" -> {
                    if (traded) { state.soldOutStreak = 0; state.next = now + bot.cfg.restockMinutes * 60_000L; }
                    else {   // still sold out when we came back: check again later, backing off gradually
                        state.soldOutStreak++;
                        state.next = now + Math.min(bot.cfg.restockMinutes * 60_000L, 60_000L << Math.min(state.soldOutStreak - 1, 4));
                    }
                    state.interrupted = false;
                }
                case "NO_TRADE" -> {
                    state.next = now + 30 * 60_000L;
                    state.interrupted = false;
                    if (bot.selected.contains(villager.getUuid())) bot.say("a selected villager has no emerald -> glass trade (offers are in /glassbot gui log)");
                }
                case "EMPTY" -> { state.next = now + 120_000L; state.interrupted = false; }
                default -> { state.next = now; state.interrupted = true; }   // NEED_EMERALDS / FULL: come back first
            }
            bot.log("villager done: " + outcome + ", bought " + gained);
        }
    }
}
