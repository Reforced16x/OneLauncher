package oneclient.diag.mixin;

import java.util.List;
import net.minecraft.unmapped.C_53551716;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Ornithe Calamus (MC 1.8.9) invoker for {@code DebugOverlay} left/right line getters. */
@Mixin(value = C_53551716.class, remap = false)
public interface DebugOverlayOrnithe189Invoker {
    @Invoker(value = "m_05947706", remap = false)
    List<String> oneclient$callGetGameInformation();

    @Invoker(value = "m_06346766", remap = false)
    List<String> oneclient$callGetSystemInformation();
}
