package oneclient.diag.mixin;

import net.minecraft.client.multiplayer.ClientPacketListener;
import oneclient.diag.BenchRuntime;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ClientPacketListener.class)
public abstract class ClientCommandMixin {
    @Inject(method = "sendCommand", at = @At("HEAD"), cancellable = true)
    private void oneclient$onSendCommand(String command, CallbackInfo ci) {
        if (BenchRuntime.handleClientCommand(this, command)) {
            ci.cancel();
        }
    }

    @Inject(method = "sendUnsignedCommand", at = @At("HEAD"), cancellable = true)
    private void oneclient$onSendUnsignedCommand(
            String command, CallbackInfoReturnable<Boolean> cir) {
        if (BenchRuntime.handleClientCommand(this, command)) {
            cir.setReturnValue(Boolean.TRUE);
        }
    }
}
