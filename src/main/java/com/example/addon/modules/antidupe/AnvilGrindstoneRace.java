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
 * AUDIT: Anvil / Grindstone Output Race
 *
 * Anvil and grindstone output slots are virtual results computed from the input
 * slots, and taking the output also charges/refunds XP and consumes the inputs.
 * This fires a same-tick burst of QUICK_MOVE clicks on the OUTPUT slot (index 2
 * for both menus), racing several "take result" operations before the inputs and
 * XP are debited.
 *
 * If output extraction isn't atomic with input consumption + XP charge, each
 * click can observe full inputs and hand out a repaired/combined/disenchanted
 * item (and the XP payout) more than once - an item dupe and an XP/economy dupe.
 *
 * Set up inputs in the anvil/grindstone, look away, and fire.
 *
 * Patch signal: take-result validates the recipe, consumes inputs, and applies
 * the XP delta under a single lock before the next click; recompute the output
 * from authoritative input state at commit time.
 */
public class AnvilGrindstoneRace extends Module {
    public enum Trigger { KEYBIND, EACH_TICK }

    private final SettingGroup sgGeneral = this.settings.getDefaultGroup();

    private final Setting<Integer> outputSlot = sgGeneral.add(new IntSetting.Builder()
        .name("output-slot").description("Result slot (anvil & grindstone = 2).")
        .defaultValue(2).range(0, 200).sliderRange(0, 10).build()
    );
    private final Setting<Integer> burst = sgGeneral.add(new IntSetting.Builder()
        .name("burst").description("QUICK_MOVE clicks on the output slot per fire.")
        .defaultValue(8).range(2, 100).sliderRange(2, 30).build()
    );
    private final Setting<Trigger> trigger = sgGeneral.add(new EnumSetting.Builder<Trigger>()
        .name("trigger").defaultValue(Trigger.KEYBIND).build()
    );
    private final Setting<Keybind> key = sgGeneral.add(new KeybindSetting.Builder()
        .name("key").description("Fires one burst (KEYBIND trigger).")
        .defaultValue(Keybind.fromKey(org.lwjgl.glfw.GLFW.GLFW_KEY_K))
        .visible(() -> trigger.get() == Trigger.KEYBIND).build()
    );
    private final Setting<Boolean> staleRevision = sgGeneral.add(new BoolSetting.Builder()
        .name("stale-revision").description("Send revision=0 instead of the current one.")
        .defaultValue(false).build()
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

    public AnvilGrindstoneRace() {
        super(AddonTemplate.DUPE_CATEGORY, "anvil-grindstone-race",
            "Same-tick QUICK_MOVE burst on the anvil/grindstone output slot. Tests output-vs-input+XP atomicity.");
    }

    @Override
    public void onActivate() {
        ticksActive = 0; packetsSent = 0; wasPressed = false;
        obs.onActivate(); preStress.onActivate(this);
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (!GuiState.containerOpen(mc)) return;   // anvil/grindstone GUI only (see GuiState)
        ticksActive++;
        obs.tick();

        boolean fire;
        if (trigger.get() == Trigger.EACH_TICK) fire = true;
        else { boolean p = key.get().isPressed(); fire = p && !wasPressed; wasPressed = p; }
        if (!fire) return;

        var handler = mc.player.containerMenu;
        int syncId = handler.containerId;
        int rev = staleRevision.get() ? 0 : handler.getStateId();
        for (int i = 0; i < burst.get(); i++) {
            mc.player.connection.send(new ServerboundContainerClickPacket(
                syncId, rev, (short) (int) outputSlot.get(), (byte) 0, ContainerInput.QUICK_MOVE,
                new Int2ObjectOpenHashMap<>(), HashedStack.EMPTY));
            packetsSent++;
        }
        obs.markFired();
        info("Fired %d output-slot quick-moves.", burst.get());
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
