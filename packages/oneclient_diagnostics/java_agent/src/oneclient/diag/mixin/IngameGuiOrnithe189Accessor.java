package oneclient.diag.mixin;

import net.minecraft.unmapped.C_53551716;
import net.minecraft.unmapped.C_97866173;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Ornithe Calamus (MC 1.8.9) accessor for {@code IngameGui.debugOverlay}. */
@Mixin(value = C_97866173.class, remap = false)
public interface IngameGuiOrnithe189Accessor {
    @Accessor(value = "f_26183868", remap = false)
    C_53551716 oneclient$getDebugOverlay();
}
