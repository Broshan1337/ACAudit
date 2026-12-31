package com.example.addon.modules.crash;

import com.example.addon.audit.KickClassifier;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Shared graceful-degradation observer (review criterion 4).
 *
 * A crash/stress vector "passing" should mean the server handled it GRACEFULLY,
 * not merely that it happened not to crash. This composition helper grades the
 * server's reaction into one of:
 *
 *   REJECTED  — the server disconnected us; the kick reason text is captured
 *               verbatim (clean, intentional rejection is the ideal outcome).
 *   SILENT DROP — we fired but observed no resync/setback/slot-update at all:
 *               the server either ignored the packet or processed it without
 *               correcting state (the latter is the dangerous case).
 *   CORRECTED — the server sent slot resyncs / position setbacks: it noticed
 *               the bad input and reacted.
 *
 * It also samples ServerHealthMonitor (if active) for the min TPS seen during
 * the run, so the owner can see whether a vector degraded the tick loop and
 * whether it recovered. This is the measurement that turns "didn't crash" into
 * a meaningful, graded result.
 *
 * Composition, not inheritance: the owning module forwards lifecycle and packet
 * events (onActivate / tick / onReceive / onKick) and prints report() lines.
 * No @EventHandler here — helper objects are not on Meteor's event bus.
 */
public final class GracefulResponse {
    private final Setting<Boolean> observe;
    private final Setting<Integer> silenceWindow;
    private final CrashSafety safety;   // mid-run abort net + PROBE/STRESS + intensity cap (settings added to the same group)

    private Module owner;
    private CrashProfile profile;

    private boolean kicked;
    private String kickReason;
    private int firedCount;
    private int responseCount;          // resync/setback packets seen since first fire
    private int ticksSinceFire = -1;

    private ServerHealthMonitor health; // lazily resolved
    private double minTps = 20.0;
    private boolean sawTps;

    public GracefulResponse(SettingGroup g) {
        observe = g.add(new BoolSetting.Builder()
            .name("observe-response")
            .description("Grade the server's reaction (kick reason, silent drop vs. resync, min TPS) on deactivate.")
            .defaultValue(true).build()
        );
        silenceWindow = g.add(new IntSetting.Builder()
            .name("silence-window-ticks")
            .description("Ticks to wait after a fire before a no-response counts as a silent drop.")
            .defaultValue(20).range(2, 200).sliderRange(2, 100)
            .visible(observe::get).build()
        );
        safety = new CrashSafety(g);   // adds safety-mode / abort-below-tps / intensity-cap settings to every crash module
    }

    public boolean enabled() { return observe.get(); }
    public boolean kicked()  { return kicked; }

    /** Legacy no-owner init (no mid-run abort / profile). Prefer {@link #onActivate(Module)}. */
    public void onActivate() { onActivate(null); }

    /**
     * Init with the owning module so the safety net can auto-disable it on degradation and
     * its {@link CrashProfile} (realism tag / severity / safe intensity / what to watch) is
     * printed up front. Looks the profile up in {@link CrashProfiles} by module name.
     */
    public void onActivate(Module self) {
        kicked = false; kickReason = null;
        firedCount = 0; responseCount = 0; ticksSinceFire = -1;
        health = null; minTps = 20.0; sawTps = false;
        owner = self;
        // Auto-enable the health monitor so EVERY crash module grades tick-loop impact by
        // default (previously only ~5 modules did, so TPS usually read "not sampled").
        ServerHealthMonitor shm = Modules.get().get(ServerHealthMonitor.class);
        if (shm != null && !shm.isActive()) shm.toggle();
        safety.onActivate(self);
        if (self != null) {
            profile = CrashProfiles.get(self.name);
            for (String l : profile.lines()) self.info("%s", l);
        }
    }

    /** Clamp a per-tick count by the PROBE ramp + intensity cap. Modules wrap their loop counts with this. */
    public int scale(int requested) { return safety.scale(requested); }

    /** False once the safety net has aborted (or is holding). Modules may gate firing on this. */
    public boolean firingAllowed() { return !safety.aborted(); }

    /** Record that the vector fired this tick. */
    public void markFired() {
        firedCount++;
        if (ticksSinceFire < 0) ticksSinceFire = 0;
    }

    /** Call once per module tick; samples TPS and advances the silence window. */
    public void tick() {
        // Drive the safety net every tick (advances PROBE ramp, aborts the module if TPS floors).
        if (owner != null) safety.keepFiring();
        if (!observe.get()) return;
        if (ticksSinceFire >= 0) ticksSinceFire++;
        if (health == null) health = Modules.get().get(ServerHealthMonitor.class);
        if (health != null && health.isActive() && health.isWarm()) {
            minTps = Math.min(minTps, health.getTps());
            sawTps = true;
        }
    }

    /** Forward every received packet here. */
    public void onReceive(Object packet) {
        if (!observe.get()) return;
        if (packet instanceof ClientboundDisconnectPacket d) {
            kicked = true;
            kickReason = d.reason().getString();
        } else if (packet instanceof ClientboundContainerSetSlotPacket
                || packet instanceof ClientboundContainerSetContentPacket
                || packet instanceof ClientboundPlayerPositionPacket) {
            responseCount++;
        }
    }

    /** Forward GameLeftEvent here (kick without a captured reason packet). */
    public void onKick() { kicked = true; }

    /** Emit grading lines. Caller should print each as a literal (e.g. info("%s", l)). */
    public void report(Consumer<String> printer) {
        if (!observe.get()) return;
        for (String l : reportLines()) printer.accept(l);
    }

    public List<String> reportLines() {
        List<String> out = new ArrayList<>();
        if (!observe.get()) return out;
        if (kicked) {
            out.add("  Response: REJECTED via disconnect");
            // Classify the kind: a Paper limiter kick is the server defending correctly (PASS),
            // an internal-exception/timeout kick is a fault. Don't conflate them.
            out.add("    " + KickClassifier.describe(kickReason));
        } else if (firedCount > 0 && responseCount == 0) {
            out.add("  Response: SILENT DROP after " + ticksSinceFire + " ticks — no resync/setback seen"
                + " (server ignored it, or processed it without correcting — investigate the latter)");
        } else if (responseCount > 0) {
            out.add("  Response: server sent " + responseCount + " correction/resync packet(s) — it noticed and reacted");
        } else {
            out.add("  Response: nothing fired");
        }
        if (sawTps) {
            out.add(String.format("  TPS: min %.1f during run%s", minTps,
                minTps >= 19.0 ? " (held)" : " — degraded; check recovery with server-probe"));
        } else {
            out.add("  TPS: not sampled (server-health-monitor unavailable)");
        }
        if (owner != null) out.add(safety.reportLine());
        return out;
    }

    public int silenceWindow() { return silenceWindow.get(); }
}
