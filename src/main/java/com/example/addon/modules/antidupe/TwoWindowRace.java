package com.example.addon.modules.antidupe;

import com.example.addon.AddonTemplate;
import com.example.addon.modules.crash.PreStress;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.misc.Keybind;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.network.HashedStack;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.world.inventory.ContainerInput;

/**
 * AUDIT: Two-Window Race
 *
 * With a plugin container open, fires a click on a CONTAINER slot and a click on
 * a PLAYER-INVENTORY slot within the same tick. Targets the classic trade/sell
 * dupe where the plugin snapshots one inventory (the GUI) but reads/writes the
 * other (your real inventory) without locking both - so you move an item out of
 * your inventory at the same instant the plugin consumes it from the GUI view.
 *
 * Patch signal: a single lock guarding BOTH the GUI handler and the backing
 * player inventory for the duration of one click's processing; validate the item
 * is still present in its real slot at commit time, not at snapshot time.
 */
public class TwoWindowRace extends Module {
    public enum Action { PICKUP, QUICK_MOVE, THROW }
    public enum Trigger { KEYBIND, EACH_TICK }

    private final SettingGroup sgGeneral = this.settings.getDefaultGroup();

    private final Setting<Integer> containerSlot = sgGeneral.add(new IntSetting.Builder()
        .name("container-slot").description("Slot in the open GUI to act on.")
        .defaultValue(0).range(0, 200).sliderRange(0, 53).build()
    );
    private final Setting<Integer> playerSlot = sgGeneral.add(new IntSetting.Builder()
        .name("player-slot").description("Slot in your inventory to act on the same tick.")
        .defaultValue(44).range(0, 200).sliderRange(0, 53).build()
    );
    private final Setting<Action> action = sgGeneral.add(new EnumSetting.Builder<Action>()
        .name("action").defaultValue(Action.QUICK_MOVE).build()
    );
    private final Setting<Trigger> trigger = sgGeneral.add(new EnumSetting.Builder<Trigger>()
        .name("trigger").defaultValue(Trigger.KEYBIND).build()
    );
    private final Setting<Keybind> key = sgGeneral.add(new KeybindSetting.Builder()
        .name("key").description("Fires one same-tick pair (KEYBIND trigger).")
        .defaultValue(Keybind.fromKey(org.lwjgl.glfw.GLFW.GLFW_KEY_N))
        .visible(() -> trigger.get() == Trigger.KEYBIND).build()
    );
    private final Setting<Integer> attempts = sgGeneral.add(new IntSetting.Builder()
        .name("attempts").description("Pairs per fire.")
        .defaultValue(1).range(1, 50).sliderRange(1, 10).build()
    );

    private final PreStress preStress = new PreStress(sgGeneral);
    private final DupeObserver obs = new DupeObserver(sgGeneral);

    private final Setting<Boolean> autoDisable = sgGeneral.add(new BoolSetting.Builder()
        .name("auto-disable").description("Disable when kicked from the server.")
        .defaultValue(true).build()
    );
    private final Setting<Boolean> showStats = sgGeneral.add(new BoolSetting.Builder()
        .name("show-stats").description("Print tick + packet count on deactivate.")
        .defaultValue(true).build()
    );

    private int ticksActive = 0, packetsSent = 0;

    private boolean wasPressed = false;

    public TwoWindowRace() {
        super(AddonTemplate.DUPE_CATEGORY, "two-window-race",
            "Clicks a container slot and a player-inventory slot in the same tick. Tests cross-inventory locking in trade/sell GUIs.");
    }

    @Override
    public void onActivate() {
        ticksActive = 0; packetsSent = 0; wasPressed = false;
        obs.onActivate(); preStress.onActivate(this);
    }

    private ContainerInput act() {
        return switch (action.get()) {
            case PICKUP -> ContainerInput.PICKUP;
            case QUICK_MOVE -> ContainerInput.QUICK_MOVE;
            case THROW -> ContainerInput.THROW;
        };
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (!GuiState.containerOpen(mc)) return;   // real container GUI only (see GuiState)
        ticksActive++;
        obs.tick();

        boolean fire;
        if (trigger.get() == Trigger.EACH_TICK) fire = true;
        else { boolean p = key.get().isPressed(); fire = p && !wasPressed; wasPressed = p; }
        if (!fire) return;

        int syncId = mc.player.containerMenu.containerId;
        int rev = mc.player.containerMenu.getStateId();

        int playerSyncId = mc.player.inventoryMenu.containerId;
        for (int i = 0; i < attempts.get(); i++) {
            mc.player.connection.send(new ServerboundContainerClickPacket(
                syncId, rev, (short) (int) containerSlot.get(), (byte) 0, act(),
                new Int2ObjectOpenHashMap<>(), HashedStack.EMPTY));
            packetsSent++;
            mc.player.connection.send(new ServerboundContainerClickPacket(
                playerSyncId, rev, (short) (int) playerSlot.get(), (byte) 0, act(),
                new Int2ObjectOpenHashMap<>(), HashedStack.EMPTY));
            packetsSent++;
        }
        obs.markFired();
    }

    @Override
    public void onDeactivate() {
        if (showStats.get()) {
            info("Summary: %d ticks active, %d packets sent.", ticksActive, packetsSent);
            obs.report(l -> info("%s", l));
        }
        preStress.onDeactivate();
    }

    @EventHandler
    private void onReceivePacket(PacketEvent.Receive event) {
        obs.onReceive(event.packet);
        if (event.packet instanceof ClientboundContainerSetSlotPacket p)
            info("Server updated slot %d → %s (syncId %d)", p.getSlot(), p.getItem().getHoverName().getString(), p.getContainerId());
        else if (event.packet instanceof ClientboundContainerSetContentPacket p)
            info("Server resynced inventory (syncId %d, %d slots)", p.containerId(), p.items().size());
    }

    @EventHandler
    private void onGameLeft(GameLeftEvent event) {
        obs.onKick();
        if (autoDisable.get() && isActive()) toggle();
    }
}
