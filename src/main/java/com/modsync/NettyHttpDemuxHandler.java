package com.modsync;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.util.ReferenceCountUtil;

import java.util.ArrayList;
import java.util.List;

/**
 * Inspects the first bytes on Minecraft's Netty server channel:
 * HTTP ("GET " / "HEAD") requests are transparently bridged to HostHttpServer's loopback socket;
 * all other bytes immediately pass unmodified to Minecraft's native pipeline.
 */
public final class NettyHttpDemuxHandler extends ChannelInboundHandlerAdapter {
    private final List<?> serverConnections;
    private final Object mcConnection;
    private ByteBuf peekBuf;
    private boolean decided = false;
    private boolean httpMode = false;
    private Channel outboundChannel;
    private final List<ByteBuf> pendingWrites = new ArrayList<>();

    public NettyHttpDemuxHandler(List<?> serverConnections, Object mcConnection) {
        this.serverConnections = serverConnections;
        this.mcConnection = mcConnection;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (httpMode) {
            if (msg instanceof ByteBuf buf) {
                forwardToLoopback(buf);
            } else {
                ReferenceCountUtil.release(msg);
            }
            return;
        }
        if (decided || !(msg instanceof ByteBuf in)) {
            ctx.fireChannelRead(msg);
            return;
        }

        int bridgePort = HostHttpServer.getLoopbackBridgePort();
        if (bridgePort <= 0) {
            decided = true;
            ctx.pipeline().remove(this);
            ctx.fireChannelRead(msg);
            return;
        }

        if (peekBuf == null) {
            peekBuf = ctx.alloc().buffer(16);
        }
        peekBuf.writeBytes(in, in.readerIndex(), in.readableBytes());
        in.release();

        int n = peekBuf.readableBytes();
        if (n >= 1) {
            short b0 = peekBuf.getUnsignedByte(0);
            if (b0 != 'M' && b0 != 'G' && b0 != 'H' && b0 != 'P' && b0 != 'O') {
                passThroughToMc(ctx);
                return;
            }
        }
        if (n >= 2) {
            short b0 = peekBuf.getUnsignedByte(0);
            short b1 = peekBuf.getUnsignedByte(1);
            boolean pairOk = (b0 == 'M' && b1 == 'D')
                    || (b0 == 'G' && b1 == 'E')
                    || (b0 == 'H' && b1 == 'E')
                    || (b0 == 'P' && (b1 == 'O' || b1 == 'U'))
                    || (b0 == 'O' && b1 == 'P');
            if (!pairOk) {
                passThroughToMc(ctx);
                return;
            }
        }
        int needed = (n >= 1 && peekBuf.getUnsignedByte(0) == 'O') ? 8
                : ((n >= 1 && (peekBuf.getUnsignedByte(0) == 'H' || (n >= 2 && peekBuf.getUnsignedByte(0) == 'P' && peekBuf.getUnsignedByte(1) == 'O'))) ? 5 : 4);
        if (n < needed) {
            return;
        }

        boolean isSyncTraffic = matchesAscii(peekBuf, "MDFS")
                || matchesAscii(peekBuf, "GET ")
                || matchesAscii(peekBuf, "PUT ")
                || matchesAscii(peekBuf, "HEAD ")
                || matchesAscii(peekBuf, "POST ")
                || matchesAscii(peekBuf, "OPTIONS ");
        if (!isSyncTraffic) {
            passThroughToMc(ctx);
            return;
        }

        // Switch this TCP connection cleanly from Minecraft pipeline to loopback HTTP bridge
        decided = true;
        httpMode = true;
        stripMinecraftPipeline(ctx.pipeline());

        ByteBuf initialData = peekBuf;
        peekBuf = null;
        pendingWrites.add(initialData);
        connectLoopback(ctx, bridgePort);
    }

    private void passThroughToMc(ChannelHandlerContext ctx) {
        decided = true;
        ByteBuf buf = peekBuf;
        peekBuf = null;
        ctx.pipeline().remove(this);
        if (buf != null && buf.isReadable()) {
            ctx.fireChannelRead(buf);
        } else if (buf != null) {
            buf.release();
        }
    }

    private void stripMinecraftPipeline(ChannelPipeline pipeline) {
        if (serverConnections != null && mcConnection != null) {
            try {
                serverConnections.remove(mcConnection);
            } catch (Throwable ignored) {
            }
        }
        List<String> names = new ArrayList<>(pipeline.names());
        for (String name : names) {
            ChannelHandler h = pipeline.get(name);
            if (h != null && h != this) {
                try {
                    pipeline.remove(h);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void connectLoopback(ChannelHandlerContext inboundCtx, int bridgePort) {
        Channel inbound = inboundCtx.channel();
        inbound.config().setAutoRead(false);

        Bootstrap b = new Bootstrap();
        b.group(inbound.eventLoop())
                .channel((Class<? extends Channel>) inbound.getClass())
                .option(ChannelOption.TCP_NODELAY, true)
                .handler(new ChannelInitializer<>() {
                    @Override
                    protected void initChannel(Channel outCh) {
                        outCh.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                inbound.writeAndFlush(msg).addListener(future -> {
                                    if (!future.isSuccess()) {
                                        closeOnFlush(ctx.channel());
                                    }
                                });
                            }

                            @Override
                            public void channelInactive(ChannelHandlerContext ctx) {
                                closeOnFlush(inbound);
                            }

                            @Override
                            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                                closeOnFlush(ctx.channel());
                            }
                        });
                    }
                });

        ChannelFuture f = b.connect("127.0.0.1", bridgePort);
        this.outboundChannel = f.channel();
        f.addListener((ChannelFutureListener) future -> {
            if (future.isSuccess()) {
                for (ByteBuf buf : pendingWrites) {
                    outboundChannel.write(buf);
                }
                pendingWrites.clear();
                outboundChannel.flush();
                inbound.config().setAutoRead(true);
            } else {
                releasePending();
                closeOnFlush(inbound);
            }
        });
    }

    private void forwardToLoopback(ByteBuf buf) {
        if (outboundChannel != null && outboundChannel.isActive()) {
            outboundChannel.writeAndFlush(buf);
        } else if (outboundChannel != null && outboundChannel.isOpen()) {
            pendingWrites.add(buf);
        } else {
            buf.release();
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        if (peekBuf != null) {
            peekBuf.release();
            peekBuf = null;
        }
        releasePending();
        if (outboundChannel != null) {
            closeOnFlush(outboundChannel);
        }
        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        closeOnFlush(ctx.channel());
    }

    private void releasePending() {
        for (ByteBuf b : pendingWrites) {
            ReferenceCountUtil.release(b);
        }
        pendingWrites.clear();
    }

    private static boolean matchesAscii(ByteBuf b, String prefix) {
        if (b.readableBytes() < prefix.length()) return false;
        for (int i = 0; i < prefix.length(); i++) {
            if (b.getUnsignedByte(i) != prefix.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static void closeOnFlush(Channel ch) {
        if (ch != null && ch.isActive()) {
            ch.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
        }
    }
}
