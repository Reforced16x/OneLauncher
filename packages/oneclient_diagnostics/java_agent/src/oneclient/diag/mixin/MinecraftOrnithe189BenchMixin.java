package oneclient.diag.mixin;

import net.minecraft.client.Minecraft;
import oneclient.diag.BenchRuntime;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Ornithe Calamus (MC 1.8.9) client tick &amp; render-frame hooks on {@code Minecraft}.
 * Enabled automatically by {@link BenchMixinPlugin} only when running in the Ornithe Calamus
 * runtime namespace ({@code net.minecraft.unmapped.C_76792751} present).
 */
@Mixin(value = Minecraft.class, remap = false)
public abstract class MinecraftOrnithe189BenchMixin {
    @Inject(method = "m_97212553()V", at = @At("TAIL"), remap = false, require = 0)
    private void oneclient$onOrnithe189RenderFrame(CallbackInfo ci) {
        BenchRuntime.onRenderFrame(0L);
    }

    @Inject(method = "m_67975642()V", at = @At("TAIL"), remap = false, require = 0)
    private void oneclient$onOrnithe189ClientTick(CallbackInfo ci) {
        BenchRuntime.onClientTick(this);
    }
}
