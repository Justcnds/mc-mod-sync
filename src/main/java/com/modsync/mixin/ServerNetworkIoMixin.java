package com.modsync.mixin;

import com.modsync.HostHttpServer;
import net.minecraft.class_3242;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.net.InetAddress;

@Mixin(value = class_3242.class, remap = false)
public class ServerNetworkIoMixin {
    @Inject(method = "method_14354(Ljava/net/InetAddress;I)V", at = @At("HEAD"))
    private void modsync$onBeforeBind(InetAddress address, int port, CallbackInfo ci) {
        HostHttpServer.yieldPublicPortIfNeeded(port);
    }

    @Inject(method = "method_14356()V", at = @At("TAIL"))
    private void modsync$onAfterStop(CallbackInfo ci) {
        HostHttpServer.restorePublicPortIfYielded();
    }
}
