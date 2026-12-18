package com.modsync.mixin;

import com.modsync.HostHttpServer;
import com.modsync.NettyHttpDemuxHandler;
import io.netty.channel.Channel;
import net.minecraft.class_3242;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "net.minecraft.class_3242$1", remap = false)
public class ServerNetworkIoChannelMixin {
    @Shadow
    @Final
    class_3242 field_14112;

    @Inject(method = "initChannel(Lio/netty/channel/Channel;)V", at = @At("TAIL"))
    private void modsync$onInitChannel(Channel channel, CallbackInfo ci) {
        if (HostHttpServer.getLoopbackBridgePort() <= 0) return;
        Object mcConn = channel.pipeline().get("packet_handler");
        channel.pipeline().addFirst("modsync_demux",
                new NettyHttpDemuxHandler(this.field_14112.method_37909(), mcConn));
    }
}
