package com.modsync.mixin;

import com.modsync.HostHttpServer;
import net.minecraft.class_3521;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Allows Minecraft's "Open to LAN" port input box (NetworkUtils.isPortAvailable)
 * to treat the host's sync port (e.g. 25565) as available, because HostHttpServer
 * yields that port to ServerNetworkIo immediately upon opening LAN.
 */
@Mixin(value = class_3521.class, remap = false)
public class NetworkUtilsMixin {
    @Inject(method = "method_46872(I)Z", at = @At("HEAD"), cancellable = true)
    private static void modsync$allowSharedSyncPort(int port, CallbackInfoReturnable<Boolean> cir) {
        if (HostHttpServer.isHostingPublicPort(port)) {
            cir.setReturnValue(true);
        }
    }
}
