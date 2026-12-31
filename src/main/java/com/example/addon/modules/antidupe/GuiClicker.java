package com.example.addon.modules.antidupe;

import com.example.addon.AddonTemplate;
import com.example.addon.modules.crash.PreStress;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.mixin.AbstractContainerScreenAccessor;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.misc.Keybind;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.HashedStack;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;

/**
 * AUDIT: GUI Clicker
 *
 * While ANY container GUI is open (echest, trade menu, sell menu, custom plugin
 * inventory), hold the keybind to spam clicks on the slot your cursor is over.
 * Targets the hovered slot, so you don't need to know the plugin's slot layout -
 * just point at the real button/item and hammer it.
 *
 * Use case: drive race conditions in plugin GUIs (double-buy, double-claim,
 * double-sell, trade dupes) by issuing many valid clicks on one button within a
 * tick, faster than the plugin can mark the action consumed.
 *
 * Sends with the CURRENT revision so each click is individually well-formed -
 * any dupe that results is a concurrency flaw, not a malformed-packet flaw.
 *
 * Patch signal: per-inventory lock around the GUI click handler; mark the
 * listing/trade/sale consumed via compare-and-set; reject clicks whose revision
 * is older than the last processed one.
 */
public class GuiClicker extends Module {
    public enum Click {
        LEFT(ContainerInput.PICKUP, 0),
        RIGHT(ContainerInput.PICKUP, 1),
        SHIFT_LEFT(ContainerInput.QUICK_MOVE, 0),
        SHIFT_RIGHT(ContainerInput.QUICK_MOVE, 1),
        DROP(ContainerInput.THROW, 0);

        final ContainerInput action;
        final int button;
        Click(ContainerInput action, int button) { this.action = action; this.button = button; }
    }

    private final SettingGroup sgGeneral = this.settings.getDefaultGroup();

    private final Setting<Keybind> key = sgGeneral.add(new KeybindSetting.Builder()
        .name("key")
        .description("Hold this to spam-click the hovered slot. Bind it in the GUI.")
        .defaultValue(Keybind.fromKey(org.lwjgl.glfw.GLFW.GLFW_KEY_V))
        .build()
    );
    private final Setting<Click> click = sgGeneral.add(new EnumSetting.Builder<Click>()
        .name("click-type").description("Which click to send.")
        .defaultValue(Click.LEFT).build()
    );
    private final Setting<Integer> clicksPerTick = sgGeneral.add(new IntSetting.Builder()
        .name("clicks-per-tick").description("Clicks sent per tick while the key is held.")
        .defaultValue(10).range(1, 200).sliderRange(1, 50).build()
    );
    private final Setting<Boolean> logHovered = sgGeneral.add(new BoolSetting.Builder()
        .name("log-hovered-slot")
        .description("Print the hovered slot id when you start clicking (helps map the GUI).")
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

    private int lastLoggedSlot = -999;

    public GuiClicker() {
        super(AddonTemplate.DUPE_CATEGORY, "gui-clicker",
            "Hold a key to spam-click the slot under your cursor in any open GUI. Tests plugin-GUI click concurrency.");
    }

    @Override
    public void onActivate() {
        ticksActive = 0; packetsSent = 0; lastLoggedSlot = -999;
        obs.onActivate(); preStress.onActivate(this);
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (mc.player == null || mc.player.containerMenu == null) return;
        ticksActive++;
        obs.tick();
        if (!(mc.gui.screen() instanceof AbstractContainerScreen<?> screen)) return;
        if (!key.get().isPressed()) { lastLoggedSlot = -999; return; }

        Slot focused = ((AbstractContainerScreenAccessor) screen).meteor$getHoveredSlot();
        if (focused == null) return;

        int slotId = focused.index;
        if (logHovered.get() && slotId != lastLoggedSlot) {
            info("Spamming slot %d (%s x%d/tick)", slotId, click.get(), clicksPerTick.get());
            lastLoggedSlot = slotId;
        }

        int syncId = mc.player.containerMenu.containerId;
        int revision = mc.player.containerMenu.getStateId();

        for (int i = 0; i < clicksPerTick.get(); i++) {
            mc.player.connection.send(new ServerboundContainerClickPacket(
                syncId, revision,
                (short) slotId, (byte) click.get().button,
                click.get().action,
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
    private void onReceivePacket(PacketEvent.Receive event) { obs.survey(event.packet, l -> info("%s", l)); }

    @EventHandler
    private void onGameLeft(GameLeftEvent event) {
        obs.onKick();
        if (autoDisable.get() && isActive()) toggle();
    }
}
