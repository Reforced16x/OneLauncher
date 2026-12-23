package oneclient.diag.mixin;

import net.minecraft.class_634;
import oneclient.diag.BenchRuntime;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(class_634.class)
public abstract class ClientCommandIntermediaryMixin {
    @Inject(method = "method_45730", at = @At("HEAD"), cancellable = true)
    private void oneclient$onSendCommand(String command, CallbackInfo ci) {
        if (BenchRuntime.handleClientCommand(this, command)) {
            ci.cancel();
        }
    }
}
