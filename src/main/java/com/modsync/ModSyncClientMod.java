package com.modsync;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.class_2540;
import net.minecraft.class_2561;
import net.minecraft.class_304;
import net.minecraft.class_310;
import net.minecraft.class_3675;
import org.lwjgl.glfw.GLFW;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Client entrypoint for receiving live S2C hot.jar pushes, invoking target agent reloads,
 * and exposing /modsync + F8 keybind configuration screen.
 */
public final class ModSyncClientMod implements ClientModInitializer {
    public static class_304 KEY_MENU;

    private static final class PendingHotTransfer {
        String id;
        String relativePath;
        String reloadClass;
        String reloadMethod;
        String reloadArgType;
        String expectedSha;
        int expectedSize;
        final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    }

    private static final Map<String, PendingHotTransfer> INCOMING = new ConcurrentHashMap<>();

    @Override
    public void onInitializeClient() {
        Path gameDir = FabricLoader.getInstance().getGameDir().toAbsolutePath().normalize();

        KEY_MENU = KeyBindingHelper.registerKeyBinding(new class_304(
                "key.mc_mod_sync.menu",
                class_3675.class_307.field_1668,
                GLFW.GLFW_KEY_F8,
                "key.categories.mc_mod_sync"
        ));

        CnHubIntegrationHook.registerClient();

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (!CnHubIntegrationHook.isEnabled()) return;
            while (KEY_MENU.method_1436()) {
                if (client.field_1755 instanceof ModSyncScreen) {
                    client.method_1507(null);
                } else {
                    client.method_1507(new ModSyncScreen(client.field_1755));
                }
            }
        });

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommandManager.literal("modsync")
                    .executes(ctx -> {
                        class_310 client = ctx.getSource().getClient();
                        client.execute(() -> client.method_1507(new ModSyncScreen(null)));
                        return 1;
                    })
                    .then(ClientCommandManager.literal("pull").executes(ctx -> {
                        requestPullFromServer();
                        ctx.getSource().sendFeedback(class_2561.method_43470("§e[ModSync] 已向房主请求检查最新热更新包..."));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("push").executes(ctx -> {
                        requestPushAllRemote();
                        return 1;
                    }))
            );
        });

        ClientPlayNetworking.registerGlobalReceiver(ModSyncMod.HOT_SYNC_S2C, (client, handler, buf, responseSender) -> {
            byte op = buf.readByte();
            if (op == ModSyncMod.OP_HOT_START) {
                PendingHotTransfer tr = new PendingHotTransfer();
                tr.id = buf.method_19772();
                tr.relativePath = buf.method_19772();
                tr.reloadClass = buf.method_19772();
                tr.reloadMethod = buf.method_19772();
                tr.reloadArgType = buf.method_19772();
                tr.expectedSha = buf.method_19772();
                tr.expectedSize = buf.readInt();
                if (tr.expectedSize > 0 && tr.expectedSize <= 32 * 1024 * 1024) {
                    INCOMING.put(tr.id, tr);
                }
            } else if (op == ModSyncMod.OP_HOT_CHUNK) {
                String id = buf.method_19772();
                int len = buf.readInt();
                if (len <= 0 || len > 512 * 1024) return;
                byte[] chunk = new byte[len];
                buf.readBytes(chunk);
                PendingHotTransfer tr = INCOMING.get(id);
                if (tr != null && tr.buffer.size() + len <= tr.expectedSize + 1024) {
                    tr.buffer.write(chunk, 0, len);
                }
            } else if (op == ModSyncMod.OP_HOT_END) {
                String id = buf.method_19772();
                PendingHotTransfer tr = INCOMING.remove(id);
                if (tr == null) return;
                byte[] data = tr.buffer.toByteArray();
                client.execute(() -> applyReceivedHotModule(client, gameDir, tr, data));
            }
        });
    }

    public static void requestPullFromServer() {
        if (!ClientPlayNetworking.canSend(ModSyncMod.HOT_SYNC_C2S)) return;
        class_2540 buf = PacketByteBufs.create();
        buf.writeByte(ModSyncMod.C2S_PULL_HOT);
        ClientPlayNetworking.send(ModSyncMod.HOT_SYNC_C2S, buf);
    }

    public static void requestPushAllRemote() {
        if (!ClientPlayNetworking.canSend(ModSyncMod.HOT_SYNC_C2S)) return;
        class_2540 buf = PacketByteBufs.create();
        buf.writeByte(ModSyncMod.C2S_PUSH_ALL);
        ClientPlayNetworking.send(ModSyncMod.HOT_SYNC_C2S, buf);
    }

    private static void applyReceivedHotModule(class_310 client, Path gameDir, PendingHotTransfer tr, byte[] data) {
        if (data.length != tr.expectedSize) {
            notifyPlayer(client, "§c[ModSync] 热更包 " + tr.id + " 长度校验不一致，已忽略。");
            return;
        }
        String actualSha = HashUtil.sha256(data);
        if (!actualSha.equalsIgnoreCase(tr.expectedSha)) {
            notifyPlayer(client, "§c[ModSync] 热更包 " + tr.id + " SHA-256 校验失败，已忽略。");
            return;
        }

        Path dest = ManifestBuilder.resolveSafeRelative(gameDir, tr.relativePath);
        if (dest == null) return;

        try {
            if (Files.isRegularFile(dest)) {
                String existingSha = HashUtil.sha256Cached(dest);
                if (existingSha.equalsIgnoreCase(actualSha)) {
                    return; // Already up to date on disk; avoid redundant hot-reload
                }
            }
            Files.createDirectories(dest.getParent());
            Path part = dest.resolveSibling(dest.getFileName() + ".part");
            Files.write(part, data);
            Files.move(part, dest, StandardCopyOption.REPLACE_EXISTING);

            boolean reloaded = invokeHotReloadHook(tr, dest);
            if (reloaded) {
                notifyPlayer(client, "§a[ModSync] 已实时同步并热更新 §f" + tr.id + "§a（无需重启）！");
            } else {
                notifyPlayer(client, "§e[ModSync] 已同步写入 §f" + tr.relativePath + "§e。");
            }
        } catch (Throwable t) {
            t.printStackTrace();
            notifyPlayer(client, "§c[ModSync] 应用热更新 " + tr.id + " 失败: " + t.getMessage());
        }
    }

    private static boolean invokeHotReloadHook(PendingHotTransfer tr, Path destJar) {
        if (tr.reloadClass == null || tr.reloadClass.isBlank()
                || tr.reloadMethod == null || tr.reloadMethod.isBlank()) {
            return false;
        }
        try {
            ClassLoader cl = ModSyncClientMod.class.getClassLoader();
            Class<?> cls = Class.forName(tr.reloadClass.trim(), true, cl);
            String abs = destJar.toAbsolutePath().normalize().toString();
            String argType = tr.reloadArgType == null ? "SINGLE_NULL_STRING" : tr.reloadArgType.trim();

            switch (argType) {
                case "NO_ARG" -> {
                    Method m = cls.getMethod(tr.reloadMethod.trim());
                    m.invoke(null);
                    return true;
                }
                case "PATH_AND_REASON" -> {
                    Method m = cls.getMethod(tr.reloadMethod.trim(), String.class, String.class);
                    Object r = m.invoke(null, abs, "modsync-live-push");
                    return !(r instanceof Boolean b) || b;
                }
                case "SINGLE_PATH" -> {
                    Method m = cls.getMethod(tr.reloadMethod.trim(), String.class);
                    Object r = m.invoke(null, abs);
                    return !(r instanceof Boolean b) || b;
                }
                default -> {
                    Method m = cls.getMethod(tr.reloadMethod.trim(), String.class);
                    Object r = m.invoke(null, (Object) null);
                    return !(r instanceof Boolean b) || b;
                }
            }
        } catch (ClassNotFoundException e) {
            // Target mod is not installed locally; skip cleanly
            return false;
        } catch (Throwable t) {
            t.printStackTrace();
            return false;
        }
    }

    private static void notifyPlayer(class_310 client, String msg) {
        if (client != null && client.field_1724 != null) {
            client.field_1724.method_7353(class_2561.method_43470(msg), false);
        }
        System.out.println(msg.replaceAll("§.", ""));
    }
}
