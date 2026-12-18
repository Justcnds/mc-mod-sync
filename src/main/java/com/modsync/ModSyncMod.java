package com.modsync;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.class_2170;
import net.minecraft.class_2540;
import net.minecraft.class_2561;
import net.minecraft.class_2960;
import net.minecraft.class_3222;
import net.minecraft.server.MinecraftServer;
import net.fabricmc.loader.api.FabricLoader;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Common / Server entrypoint for live hot.jar broadcasting over Minecraft networking
 * and synchronizing runtime configuration changes.
 */
public final class ModSyncMod implements ModInitializer {
    public static final String MOD_ID = "mc_mod_sync";
    public static final class_2960 HOT_SYNC_S2C = new class_2960(MOD_ID, "hot_sync");
    public static final class_2960 HOT_SYNC_C2S = new class_2960(MOD_ID, "c2s");

    public static final byte OP_HOT_START = 1;
    public static final byte OP_HOT_CHUNK = 2;
    public static final byte OP_HOT_END = 3;

    public static final byte C2S_PULL_HOT = 10;
    public static final byte C2S_PUSH_ALL = 11;

    private static final int CHUNK_SIZE = 24 * 1024;
    private static volatile MinecraftServer ACTIVE_SERVER;
    private static long serverTicks = 0L;
    private static final Map<String, String> lastWatchedSha = new HashMap<>();

    @Override
    public void onInitialize() {
        CnHubIntegrationHook.registerMain();
        Path gameDir = FabricLoader.getInstance().getGameDir().toAbsolutePath().normalize();
        SyncConfig cfg = SyncConfig.load(gameDir);
        applyRoleRuntime(gameDir, cfg);

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            ACTIVE_SERVER = server;
            serverTicks = 0L;
            refreshSnapshotMap(gameDir, SyncConfig.load(gameDir));
        });

        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            ACTIVE_SERVER = null;
            lastWatchedSha.clear();
        });

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            SyncConfig current = SyncConfig.load(gameDir);
            if (current.isHost() && current.enableInGameHotPush) {
                class_3222 joined = handler.field_14140;
                if (!isLocalHostPlayer(server, joined)) {
                    pushAllHotToPlayer(server, gameDir, current, joined);
                }
            }
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (!CnHubIntegrationHook.isEnabled()) return;
            serverTicks++;
            if (serverTicks % 30 != 0) return;
            SyncConfig current = SyncConfig.load(gameDir);
            if (!current.isHost() || !current.enableInGameHotPush) return;
            pollAndBroadcastHotUpdates(server, gameDir, current);
        });

        ServerPlayNetworking.registerGlobalReceiver(HOT_SYNC_C2S, (server, player, handler, buf, responseSender) -> {
            byte op = buf.readByte();
            server.execute(() -> {
                SyncConfig current = SyncConfig.load(gameDir);
                if (!current.isHost()) return;
                if (op == C2S_PULL_HOT) {
                    pushAllHotToPlayer(server, gameDir, current, player);
                } else if (op == C2S_PUSH_ALL) {
                    if (isLocalHostPlayer(server, player) || player.method_5687(2)) {
                        int count = pushAllHotToAllRemote(server, gameDir, current);
                        player.method_7353(class_2561.method_43470(
                                "§a[ModSync] 已向在线好友推送 " + count + " 个热更新包。"), false);
                    }
                }
            });
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            dispatcher.register(class_2170.method_9247("modsyncserver")
                    .then(class_2170.method_9247("push").executes(ctx -> {
                        SyncConfig current = SyncConfig.load(gameDir);
                        if (!current.isHost()) {
                            ctx.getSource().method_9213(class_2561.method_43470("§c当前本机角色为好友端(CLIENT)，仅房主(HOST)可执行推送。"));
                            return 0;
                        }
                        int n = pushAllHotToAllRemote(ctx.getSource().method_9211(), gameDir, current);
                        ctx.getSource().method_9213(class_2561.method_43470("§a[ModSync] 已向所有在线好友推送 " + n + " 个热更包。"));
                        return 1;
                    }))
                    .then(class_2170.method_9247("reload").executes(ctx -> {
                        SyncConfig current = SyncConfig.load(gameDir);
                        applyRoleRuntime(gameDir, current);
                        ctx.getSource().method_9213(class_2561.method_43470("§a[ModSync] 已重载配置，当前模式: " + current.role));
                        return 1;
                    }))
            );
        });
    }

    public static void applyRoleRuntime(Path gameDir, SyncConfig cfg) {
        if (cfg.isHost()) {
            HostHttpServer.ensureRunning(gameDir, cfg);
        } else {
            HostHttpServer.stopGlobal();
        }
    }

    public static MinecraftServer getActiveServer() {
        return ACTIVE_SERVER;
    }

    private static boolean isLocalHostPlayer(MinecraftServer server, class_3222 player) {
        if (server == null || player == null) return false;
        try {
            return server.method_19466(player.method_7334());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void refreshSnapshotMap(Path gameDir, SyncConfig cfg) {
        lastWatchedSha.clear();
        if (cfg.syncHotModules == null) return;
        for (SyncConfig.HotModuleSpec spec : cfg.syncHotModules) {
            if (spec == null || spec.id == null || spec.relativePath == null) continue;
            Path p = ManifestBuilder.resolveSafeRelative(gameDir, spec.relativePath);
            if (p != null && Files.isRegularFile(p)) {
                try {
                    lastWatchedSha.put(spec.id, HashUtil.sha256Cached(p));
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void pollAndBroadcastHotUpdates(MinecraftServer server, Path gameDir, SyncConfig cfg) {
        if (cfg.syncHotModules == null) return;
        for (SyncConfig.HotModuleSpec spec : cfg.syncHotModules) {
            if (spec == null || spec.id == null || spec.relativePath == null) continue;
            Path p = ManifestBuilder.resolveSafeRelative(gameDir, spec.relativePath);
            if (p == null || !Files.isRegularFile(p)) continue;
            try {
                String sha = HashUtil.sha256Cached(p);
                String prev = lastWatchedSha.get(spec.id);
                if (!sha.equals(prev)) {
                    lastWatchedSha.put(spec.id, sha);
                    HostHttpServer http = HostHttpServer.current();
                    if (http != null) http.refreshCountsQuietly();
                    byte[] bytes = Files.readAllBytes(p);
                    int pushedPlayers = 0;
                    for (class_3222 player : server.method_3760().method_14571()) {
                        if (isLocalHostPlayer(server, player)) continue;
                        sendHotModuleToPlayer(player, spec, sha, bytes);
                        pushedPlayers++;
                    }
                    if (pushedPlayers > 0) {
                        System.out.println("[ModSync-Server] 检测到 " + spec.id + " 热更新，已向 " + pushedPlayers + " 位好友实时推送 (" + bytes.length + " bytes)");
                    }
                }
            } catch (Throwable t) {
                System.err.println("[ModSync-Server] 读取热更包 " + spec.id + " 失败: " + t.getMessage());
            }
        }
    }

    public static int pushAllHotToAllRemote(MinecraftServer server, Path gameDir, SyncConfig cfg) {
        if (server == null || cfg.syncHotModules == null) return 0;
        List<class_3222> players = server.method_3760().method_14571();
        int moduleCount = 0;
        for (SyncConfig.HotModuleSpec spec : cfg.syncHotModules) {
            if (spec == null || spec.id == null || spec.relativePath == null) continue;
            Path p = ManifestBuilder.resolveSafeRelative(gameDir, spec.relativePath);
            if (p == null || !Files.isRegularFile(p)) continue;
            try {
                String sha = HashUtil.sha256Cached(p);
                lastWatchedSha.put(spec.id, sha);
                byte[] bytes = Files.readAllBytes(p);
                for (class_3222 player : players) {
                    if (isLocalHostPlayer(server, player)) continue;
                    sendHotModuleToPlayer(player, spec, sha, bytes);
                }
                moduleCount++;
            } catch (Throwable ignored) {
            }
        }
        return moduleCount;
    }

    private static void pushAllHotToPlayer(MinecraftServer server, Path gameDir, SyncConfig cfg, class_3222 player) {
        if (player == null || cfg.syncHotModules == null) return;
        for (SyncConfig.HotModuleSpec spec : cfg.syncHotModules) {
            if (spec == null || spec.id == null || spec.relativePath == null) continue;
            Path p = ManifestBuilder.resolveSafeRelative(gameDir, spec.relativePath);
            if (p == null || !Files.isRegularFile(p)) continue;
            try {
                String sha = HashUtil.sha256Cached(p);
                byte[] bytes = Files.readAllBytes(p);
                sendHotModuleToPlayer(player, spec, sha, bytes);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void sendHotModuleToPlayer(class_3222 player, SyncConfig.HotModuleSpec spec, String sha256, byte[] bytes) {
        if (bytes == null || bytes.length == 0) return;

        class_2540 start = PacketByteBufs.create();
        start.writeByte(OP_HOT_START);
        start.method_10814(spec.id);
        start.method_10814(spec.relativePath.replace('\\', '/'));
        start.method_10814(spec.reloadClass != null ? spec.reloadClass : "");
        start.method_10814(spec.reloadMethod != null ? spec.reloadMethod : "");
        start.method_10814(spec.reloadArgType != null ? spec.reloadArgType : "SINGLE_NULL_STRING");
        start.method_10814(sha256);
        start.writeInt(bytes.length);
        ServerPlayNetworking.send(player, HOT_SYNC_S2C, start);

        for (int off = 0; off < bytes.length; off += CHUNK_SIZE) {
            int len = Math.min(CHUNK_SIZE, bytes.length - off);
            class_2540 chunk = PacketByteBufs.create();
            chunk.writeByte(OP_HOT_CHUNK);
            chunk.method_10814(spec.id);
            chunk.writeInt(len);
            chunk.writeBytes(bytes, off, len);
            ServerPlayNetworking.send(player, HOT_SYNC_S2C, chunk);
        }

        class_2540 end = PacketByteBufs.create();
        end.writeByte(OP_HOT_END);
        end.method_10814(spec.id);
        ServerPlayNetworking.send(player, HOT_SYNC_S2C, end);
    }
}
