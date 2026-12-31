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
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClosePacket;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import java.util.ArrayList;
import java.util.List;

/**
 * AUDIT: GUI Desync (container blink + auto-grab)
 *
 * Blink, but for inventory packets. Holds your outbound ClickSlot/Close packets
 * so the server is behind your client GUI state, then releases them in a burst
 * on demand. With auto-grab, it quick-moves the open container's item slots into
 * your inventory while the packets are held - the "lift the item out of the GUI
 * while the server hasn't caught up" theft pattern.
 *
 * What it tests: does the plugin process GUI clicks against a server-authoritative
 * locked snapshot, or trust receipt order and client state? If holding+releasing
 * lets a take commit without the matching charge/reclaim, the handler is TOCTOU.
 *
 * Patch signal: lock the inventory for the duration of one click's processing;
 * validate the claimed source still holds the item at commit; never charge or
 * reclaim based on close-packet timing - make it atomic with the take.
 */
public class GuiDesync extends Module {
    /** How to order the held packets when they are released — lets you target a specific desync scenario. */
    public enum ReleaseOrder { NATURAL, CLOSE_FIRST, CLICKS_FIRST, REVERSED }

    private final SettingGroup sgGeneral = this.settings.getDefaultGroup();

    private final Setting<ReleaseOrder> releaseOrder = sgGeneral.add(new EnumSetting.Builder<ReleaseOrder>()
        .name("release-order")
        .description("Order to flush held packets. NATURAL = as captured; CLOSE_FIRST = close(s) before clicks (close-before-act race); CLICKS_FIRST = clicks before close; REVERSED = reverse capture order.")
        .defaultValue(ReleaseOrder.NATURAL).build()
    );
    private final Setting<Boolean> holdClicks = sgGeneral.add(new BoolSetting.Builder()
        .name("hold-clicks").description("Hold outbound ClickSlot packets.")
        .defaultValue(true).build()
    );
    private final Setting<Boolean> holdClose = sgGeneral.add(new BoolSetting.Builder()
        .name("hold-close").description("Hold the window-close packet.")
        .defaultValue(true).build()
    );
    private final Setting<Boolean> autoGrab = sgGeneral.add(new BoolSetting.Builder()
        .name("auto-grab").description("Quick-move container item slots into your inventory while held.")
        .defaultValue(true).build()
    );
    private final Setting<Integer> maxHold = sgGeneral.add(new IntSetting.Builder()
        .name("max-hold-ticks").description("Auto-release after this many ticks.")
        .defaultValue(40).range(1, 600).sliderRange(10, 200).build()
    );
    private final Setting<Keybind> releaseKey = sgGeneral.add(new KeybindSetting.Builder()
        .name("release-key").description("Press to flush the held packets immediately.")
        .defaultValue(Keybind.fromKey(org.lwjgl.glfw.GLFW.GLFW_KEY_J)).build()
    );
    private final Setting<Boolean> autoDisable = sgGeneral.add(new BoolSetting.Builder()
        .name("auto-disable").description("Disable when kicked from the server.")
        .defaultValue(true).build()
    );
    private final Setting<Boolean> showStats = sgGeneral.add(new BoolSetting.Builder()
        .name("show-stats").description("Print tick + packet count on deactivate.")
        .defaultValue(true).build()
    );

    private final PreStress preStress = new PreStress(sgGeneral);
    private final DupeObserver obs = new DupeObserver(sgGeneral);

    private int ticksActive = 0, packetsSent = 0;

    private final List<Packet<?>> queue = new ArrayList<>();
    private int held = 0;
    private boolean wasPressed = false;
    private PacketEvent.Send lastEvent;

    public GuiDesync() {
        super(AddonTemplate.DUPE_CATEGORY, "gui-desync",
            "Holds container click/close packets then bursts them (auto-grab optional). Tests GUI TOCTOU / snapshot locking.");
    }

    @Override
    public void onActivate() {
        ticksActive = 0; packetsSent = 0; queue.clear(); held = 0; wasPressed = false;
        obs.onActivate(); preStress.onActivate(this);
        info("Tip: combine with relog-dupe — hold packets and force-disconnect to test save-on-quit race.");
    }

    @Override
    public void onDeactivate() {
        if (showStats.get()) {
            info("Summary: %d ticks active, %d packets sent.", ticksActive, packetsSent);
            obs.report(l -> info("%s", l));
        }
        flush();
        preStress.onDeactivate();
    }

    @EventHandler
    private void onSend(PacketEvent.Send event) {
        boolean hold = (holdClicks.get() && event.packet instanceof ServerboundContainerClickPacket)
            || (holdClose.get() && event.packet instanceof ServerboundContainerClosePacket);
        if (!hold) return;
        lastEvent = event;
        queue.add(event.packet);
        event.cancel();
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (mc.player == null) return;
        ticksActive++;
        obs.tick();

        boolean p = releaseKey.get().isPressed();
        if (p && !wasPressed) { flush(); wasPressed = true; return; }
        wasPressed = p;

        if (autoGrab.get()) grabItemSlots();

        held++;
        if (held >= maxHold.get()) flush();
    }

    private void grabItemSlots() {
        if (!GuiState.containerOpen(mc)) return;   // don't quick-move the player's own inventory when no container is open
        var handler = mc.player.containerMenu;
        if (handler == null) return;
        int containerSlots = handler.slots.size() - 36;
        if (containerSlots <= 0) return;
        int syncId = handler.containerId;
        int rev = handler.getStateId();
        for (int i = 0; i < containerSlots; i++) {
            ItemStack stack = handler.slots.get(i).getItem();
            if (stack.isEmpty()) continue;
            // generates a ClickSlot which onSend() will hold
            mc.player.connection.send(new ServerboundContainerClickPacket(
                syncId, rev, (short) i, (byte) 0, ContainerInput.QUICK_MOVE,
                new Int2ObjectOpenHashMap<>(), HashedStack.EMPTY));
            packetsSent++;
        }
    }

    private void flush() {
        if (queue.isEmpty()) { held = 0; return; }
        List<Packet<?>> ordered = order(queue);
        info("Releasing %d held container packets (%s)", ordered.size(), releaseOrder.get());
        for (Packet<?> pkt : ordered) {
            if (lastEvent != null) lastEvent.sendSilently(pkt);
            else if (mc.player != null) mc.player.connection.getConnection().send(pkt);
        }
        queue.clear();
        held = 0;
        obs.markFired();
    }

    /** Reorder the held queue per the release-order scenario without dropping any packet. */
    private List<Packet<?>> order(List<Packet<?>> q) {
        switch (releaseOrder.get()) {
            case REVERSED -> { List<Packet<?>> r = new ArrayList<>(q); java.util.Collections.reverse(r); return r; }
            case CLOSE_FIRST, CLICKS_FIRST -> {
                List<Packet<?>> closes = new ArrayList<>(), clicks = new ArrayList<>();
                for (Packet<?> p : q) (p instanceof ServerboundContainerClosePacket ? closes : clicks).add(p);
                List<Packet<?>> r = new ArrayList<>(q.size());
                if (releaseOrder.get() == ReleaseOrder.CLOSE_FIRST) { r.addAll(closes); r.addAll(clicks); }
                else { r.addAll(clicks); r.addAll(closes); }
                return r;
            }
            default -> { return q; }
        }
    }

    @EventHandler
    private void onReceivePacket(PacketEvent.Receive event) { obs.survey(event.packet, l -> info("%s", l)); }

    @EventHandler
    private void onGameLeft(GameLeftEvent event) {
        obs.onKick();
        if (autoDisable.get() && isActive()) toggle();
    }
}
