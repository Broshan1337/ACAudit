package com.example.addon.modules.antidupe;

import com.example.addon.AddonTemplate;
import com.example.addon.modules.crash.PreStress;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.EnumSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.settings.StringSetting;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;

/**
 * AUDIT: Economy Value Fuzzer
 *
 * PLATFORM: Paper-specific (Vault / economy plugins; vanilla has no economy).
 *
 * Cycles a configurable command template through edge-case numeric strings, one
 * per send, via a Bukkit command. The point of attack is that almost every
 * economy command (EssentialsX /eco, CMI, shop plugins) is a Bukkit command that
 * receives RAW String[] args -- it bypasses Brigadier's number validation and runs
 * the PLUGIN's own Double.parseDouble / NumberFormat / BigDecimal, and Vault's
 * balance type is a primitive double. So the surface is the plugin's parser, not
 * the server's.
 *
 * IMPORTANT -- values are constrained to ones that actually REACH the plugin.
 * Minecraft's chat/command character filter (SharedConstants.isValidChar) rejects
 * any char below 0x20, 0x7F, or the section sign and KICKS before the plugin ever
 * parses, so control chars / NUL / CR / LF / tab are deliberately EXCLUDED --
 * sending them tests the server's string filter, not the economy plugin.
 * Everything below is char-filter-safe (non-ASCII is written as \\u escapes so this
 * file is plain ASCII and not treated as binary). Each value parses in SOME path
 * but is semantically dangerous in an economy calculation.
 *
 * Patch signal: parse inside try/catch, reject non-finite (NaN/Infinity) /
 * negative / out-of-range values BEFORE touching balances, use a fixed-precision
 * money type (BigDecimal / long cents) not double, and parse with a FIXED locale
 * (Locale.ROOT) so a comma-decimal server does not silently reinterpret amounts.
 */
public class EconFuzz extends Module {
    private final SettingGroup sgGeneral = this.settings.getDefaultGroup();

    private final Setting<EconValues.Category> valueSet = sgGeneral.add(new EnumSetting.Builder<EconValues.Category>()
        .name("value-set")
        .description("Which class of dangerous values to cycle (ALL = every class). Pick one (e.g. BIG_SCIENTIFIC, INTEGER_LONG, SPECIAL_FLOATS, UNICODE_DIGITS) to audit a specific surface without waiting through everything.")
        .defaultValue(EconValues.Category.ALL).build()
    );
    private final Setting<String> command = sgGeneral.add(new StringSetting.Builder()
        .name("command")
        .description("Command template. {n} is replaced with each fuzz value. No leading slash.")
        .defaultValue("sell {n}")
        .build()
    );
    private final Setting<Integer> delayTicks = sgGeneral.add(new IntSetting.Builder()
        .name("delay-ticks")
        .description("Ticks between sends (20 = 1s). Keep this high to avoid the chat-spam kick.")
        .defaultValue(20).range(1, 200).sliderRange(5, 100).build()
    );
    private final Setting<Boolean> loop = sgGeneral.add(new BoolSetting.Builder()
        .name("loop")
        .description("Restart the list after the last value instead of disabling.")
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

    private String[] values = EconValues.FULL;
    private int index = 0;
    private int timer = 0;
    private String lastValue = null;

    public EconFuzz() {
        super(AddonTemplate.DUPE_CATEGORY, "econ-fuzz",
            "Fuzzes an economy command with edge-case numbers that reach the plugin's parser (sci-notation, locale-comma, Unicode digits, double precision-loss). Tests value parsing, not the server char filter. COMBINE WITH interaction-flood to test parsing under event-queue pressure.");
    }

    @Override
    public void onActivate() {
        ticksActive = 0; packetsSent = 0; index = 0; timer = 0;
        values = EconValues.forCategory(valueSet.get());
        info("Value-set: %s (%d values).", valueSet.get(), values.length);
        obs.onActivate(); preStress.onActivate(this);
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (mc.player == null) return;
        ticksActive++;
        obs.tick();
        if (timer > 0) { timer--; return; }

        lastValue = values[index % values.length];
        info("[%d/%d] %s", (index % values.length) + 1, values.length, command.get().replace("{n}", "\"" + lastValue + "\""));
        mc.player.connection.sendCommand(command.get().replace("{n}", lastValue));
        packetsSent++;
        obs.markFired();

        index++;
        timer = delayTicks.get();
        if (index >= values.length) {
            if (loop.get()) index = 0;
            else toggle();
        }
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
        if (!text.isBlank()) info("[Response to '%s'] %s", lastValue, text);
    }

    @EventHandler
    private void onGameLeft(GameLeftEvent event) {
        obs.onKick();
        if (autoDisable.get() && isActive()) toggle();
    }
}
