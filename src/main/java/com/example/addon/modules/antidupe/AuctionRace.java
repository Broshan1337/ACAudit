package com.example.addon.modules.antidupe;

import com.example.addon.AddonTemplate;
import com.example.addon.modules.crash.PreStress;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.network.HashedStack;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;

/**
 * AUDIT: Auction House Click Race
 *
 * With an /ah (or any plugin) GUI open, spams clicks on a single slot within
 * one tick using the CURRENT, VALID revision number. Each click is individually
 * well-formed, so this isn't a malformed-packet test - it's a pure concurrency
 * test: does the plugin process two clicks on the same button (buy / claim /
 * list-confirm) before the first one finishes and the listing/state updates?
 *
 * Typical results to look for:
 *   - buy button   -> two items received, charged once, or item delivered twice
 *   - claim button -> returns/coins collected twice
 *   - list button  -> item listed but also kept in inventory
 *
 * Patch signal: handle GUI clicks on a per-inventory lock, mark the listing
 * consumed atomically (compare-and-set), and ignore clicks whose revision is
 * older than the last processed one.
 */
public class AuctionRace extends Module {
    public enum Click {
        LEFT(ContainerInput.PICKUP, (byte) 0),
        RIGHT(ContainerInput.PICKUP, (byte) 1),
        SHIFT_LEFT(ContainerInput.QUICK_MOVE, (byte) 0),
        SHIFT_RIGHT(ContainerInput.QUICK_MOVE, (byte) 1);

        final ContainerInput action;
        final byte button;
        Click(ContainerInput action, byte button) { this.action = action; this.button = button; }
    }

    private final SettingGroup sgGeneral = this.settings.getDefaultGroup();

    private final Setting<Integer> slot = sgGeneral.add(new IntSetting.Builder()
        .name("slot")
        .description("GUI slot of the button to spam (buy / claim / list-confirm).")
        .defaultValue(0).range(0, 200).sliderRange(0, 53).build()
    );
    private final Setting<Click> click = sgGeneral.add(new EnumSetting.Builder<Click>()
        .name("click-type")
        .description("Which click the target button expects.")
        .defaultValue(Click.LEFT).build()
    );
    private final Setting<Integer> clicksPerTick = sgGeneral.add(new IntSetting.Builder()
        .name("clicks-per-tick")
        .description("Clicks fired in the same tick (race window width).")
        .defaultValue(5).range(2, 100).sliderRange(2, 30).build()
    );
    private final Setting<Integer> attempts = sgGeneral.add(new IntSetting.Builder()
        .name("attempts")
        .description("Bursts to fire before disabling.")
        .defaultValue(1).range(1, 100).sliderRange(1, 20).build()
    );
    private final Setting<Integer> delayTicks = sgGeneral.add(new IntSetting.Builder()
        .name("delay-ticks")
        .description("Ticks between bursts so state can settle.")
        .defaultValue(40).range(1, 200).sliderRange(5, 100).build()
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

    private int fired = 0;
    private int timer = 0;

    public AuctionRace() {
        super(AddonTemplate.DUPE_CATEGORY, "auction-race",
            "Spams valid clicks on one GUI slot in a single tick. Tests concurrency handling of buy/claim/list buttons.");
    }

    @Override
    public void onActivate() {
        ticksActive = 0; packetsSent = 0; fired = 0; timer = 0;
        obs.onActivate(); preStress.onActivate(this);
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (mc.player == null) return;
        ticksActive++;
        obs.tick();
        AbstractContainerMenu handler = mc.player.containerMenu;
        if (handler == null || handler == mc.player.inventoryMenu) {
            warning("No plugin GUI open - open the /ah menu first.");
            return;
        }
        if (timer > 0) { timer--; return; }

        int rev = staleRevision.get() ? 0 : handler.getStateId();
        for (int i = 0; i < clicksPerTick.get(); i++) {
            mc.player.connection.send(new ServerboundContainerClickPacket(
                handler.containerId,
                rev,
                (short) (int) slot.get(),
                click.get().button,
                click.get().action,
                new Int2ObjectOpenHashMap<>(),
                HashedStack.EMPTY
            ));
            packetsSent++;
        }
        obs.markFired();
        fired++;
        info("Burst %d/%d sent (%dx %s on slot %d)", fired, attempts.get(), clicksPerTick.get(), click.get(), slot.get());
        timer = delayTicks.get();

        if (fired >= attempts.get()) toggle();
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
        if (!(event.packet instanceof ClientboundSystemChatPacket msg)) return;
        String text = msg.content().getString();
        if (!text.isBlank()) info("[Response] %s", text);
    }

    @EventHandler
    private void onGameLeft(GameLeftEvent event) {
        obs.onKick();
        if (autoDisable.get() && isActive()) toggle();
    }
}
