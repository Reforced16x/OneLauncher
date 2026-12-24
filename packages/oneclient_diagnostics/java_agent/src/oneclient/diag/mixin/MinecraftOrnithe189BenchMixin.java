package oneclient.diag.mixin;

import java.io.File;
import net.minecraft.client.Minecraft;
import net.minecraft.unmapped.C_06007608;
import net.minecraft.unmapped.C_29144146;
import net.minecraft.unmapped.C_34399650;
import net.minecraft.unmapped.C_57778754;
import net.minecraft.unmapped.C_85740840;
import oneclient.diag.BenchRuntime;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Ornithe Calamus (MC 1.8.9) client tick &amp; render-frame hooks on {@code Minecraft}.
 * Enabled automatically by {@link BenchMixinPlugin} only when running in the Ornithe Calamus
 * runtime namespace ({@code net.minecraft.unmapped.C_76792751} present).
 *
 * <p>Uses direct {@code @Shadow} bytecode access so {@code BenchRuntime} avoids {@code
 * java.lang.reflect.Field} lookups on {@code Minecraft} (which can fail when unrelated mixins
 * add private fields referencing optional mod classes).
 */
@Mixin(value = Minecraft.class, remap = false)
public abstract class MinecraftOrnithe189BenchMixin {
    @Shadow(remap = false)
    public C_34399650 f_26407825;

    @Shadow(remap = false)
    public C_57778754 f_28396371;

    @Shadow(remap = false)
    public C_85740840 f_70816363;

    @Shadow(remap = false)
    @Final
    public File f_25803373;

    @Shadow(remap = false)
    public abstract C_29144146 m_37046522();

    @Shadow(remap = false)
    public abstract boolean m_10057689();

    @Shadow(remap = false)
    public abstract void m_16362034(String folderName, String worldName, C_06007608 settings);

    @Shadow(remap = false)
    public abstract void m_52715402(C_85740840 screen);

    @Shadow(remap = false)
    public abstract void m_12353564();

    @Unique
    private long oneclient$lastTickHookNs;

    @Unique
    private long oneclient$lastFallbackTickNs;

    @Unique
    private boolean oneclient$renderFrameSeen;

    @Unique
    private void oneclient$publishAndTick() {
        try {
            BenchRuntime.updateDirectClientSnapshot(
                    this,
                    this.f_26407825,
                    this.f_28396371,
                    this.f_70816363,
                    this.f_25803373,
                    this.m_10057689() ? this.m_37046522() : null);
            BenchRuntime.onClientTick(this);
        } catch (Throwable err) {
            BenchRuntime.reportMixinError("Ornithe189.tick", err);
        }
    }

    @Unique
    private void oneclient$drainDirectActions() {
        try {
            String joinFolder = BenchRuntime.pollPendingDirectAutoJoinWorld();
            if (joinFolder != null) {
                BenchRuntime.stopPolyPlusLobbyIfPresent(this);
                try {
                    this.m_16362034(joinFolder, joinFolder, null);
                } catch (Throwable err) {
                    BenchRuntime.reportMixinError("Ornithe189.autoJoin", err);
                }
            }
            if (BenchRuntime.pollPendingDirectDismissScreen()) {
                this.m_52715402(null);
            }
            if (BenchRuntime.pollPendingDirectStop()) {
                this.m_12353564();
            }
        } catch (Throwable err) {
            BenchRuntime.reportMixinError("Ornithe189.action", err);
        }
    }

    @Inject(method = "m_97212553()V", at = @At("TAIL"), remap = false, require = 0)
    private void oneclient$onOrnithe189RenderFrame(CallbackInfo ci) {
        this.oneclient$renderFrameSeen = true;
        BenchRuntime.onRenderFrame(0L);
        long now = System.nanoTime();
        if (this.oneclient$lastTickHookNs == 0L
                || (now - this.oneclient$lastTickHookNs >= 100_000_000L
                        && now - this.oneclient$lastFallbackTickNs >= 50_000_000L)) {
            this.oneclient$lastFallbackTickNs = now;
            this.oneclient$publishAndTick();
        }
        this.oneclient$drainDirectActions();
    }

    @Inject(method = "m_67975642()V", at = @At("HEAD"), remap = false, require = 0)
    private void oneclient$onOrnithe189ClientTick(CallbackInfo ci) {
        this.oneclient$lastTickHookNs = System.nanoTime();
        this.oneclient$publishAndTick();
        if (!this.oneclient$renderFrameSeen) {
            this.oneclient$drainDirectActions();
        }
    }
}
