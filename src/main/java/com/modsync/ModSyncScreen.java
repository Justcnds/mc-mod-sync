package com.modsync;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.class_2561;
import net.minecraft.class_332;
import net.minecraft.class_342;
import net.minecraft.class_4185;
import net.minecraft.class_437;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * In-game configuration screen for FriendModSync (/modsync, F8, or ModMenu).
 */
public final class ModSyncScreen extends class_437 {
    private final class_437 parent;
    private final Path gameDir;
    private SyncConfig cfg;

    private class_4185 btnRole;
    private class_4185 btnActionSecondary;
    private class_342 fieldHostIp;
    private class_342 fieldPort;
    private class_342 fieldWhitelistOrIgnore;

    private volatile String statusMsg = "";

    public ModSyncScreen(class_437 parent) {
        super(class_2561.method_43470("好友模组同步中心 (ModSync)"));
        this.parent = parent;
        this.gameDir = FabricLoader.getInstance().getGameDir().toAbsolutePath().normalize();
        this.cfg = SyncConfig.load(gameDir);
    }

    @Override
    protected void method_25426() {
        super.method_25426();
        int cx = this.field_22789 / 2;
        int cy = this.field_22790 / 2;
        int panelW = 360;
        int xLeft = cx - panelW / 2 + 16;
        int fullW = panelW - 32;
        int topY = Math.max(24, cy - 102);

        btnRole = this.method_37063(btn(xLeft, topY + 24, fullW, 20, "", b -> {
            saveFieldsToConfig();
            cfg.role = cfg.isHost() ? "CLIENT" : "HOST";
            cfg.save(gameDir);
            ModSyncMod.applyRoleRuntime(gameDir, cfg);
            updateLabels();
            statusMsg = cfg.isHost()
                    ? "§a已切换为【房主 HOST】，已开启端口 " + cfg.syncPort
                    : "§b已切换为【好友 CLIENT】，请确认房主 IP 后保存";
        }));

        fieldHostIp = new class_342(this.field_22793, xLeft, topY + 62, 224, 18, txt("房主 IP"));
        fieldHostIp.method_1880(128);
        fieldHostIp.method_1852(cfg.hostAddress);
        this.method_37063(fieldHostIp);

        fieldPort = new class_342(this.field_22793, xLeft + 232, topY + 62, fullW - 232, 18, txt("端口"));
        fieldPort.method_1880(6);
        fieldPort.method_1852(Integer.toString(cfg.syncPort));
        this.method_37063(fieldPort);

        fieldWhitelistOrIgnore = new class_342(this.field_22793, xLeft, topY + 102, fullW, 18, txt("忽略/白名单"));
        fieldWhitelistOrIgnore.method_1880(512);
        this.method_37063(fieldWhitelistOrIgnore);

        btnActionSecondary = this.method_37063(btn(xLeft, topY + 132, 160, 20, "", b -> {
            saveFieldsToConfig();
            cfg.save(gameDir);
            ModSyncMod.applyRoleRuntime(gameDir, cfg);
            if (cfg.isHost()) {
                ModSyncClientMod.requestPushAllRemote();
                if (ModSyncMod.getActiveServer() != null) {
                    int n = ModSyncMod.pushAllHotToAllRemote(ModSyncMod.getActiveServer(), gameDir, cfg);
                    statusMsg = "§a已向在线好友推送 " + n + " 个热更新包！";
                } else {
                    statusMsg = "§e已保存房主配置并刷新 HTTP 服务。";
                }
            } else {
                testHostConnectionAsync();
                ModSyncClientMod.requestPullFromServer();
            }
        }));

        this.method_37063(btn(xLeft + 168, topY + 132, fullW - 168, 20,
                "§a保存并关闭", b -> {
                    saveFieldsToConfig();
                    cfg.save(gameDir);
                    ModSyncMod.applyRoleRuntime(gameDir, cfg);
                    method_25419();
                }));

        this.method_37063(btn(xLeft, topY + 160, fullW, 20,
                "恢复默认忽略/白名单并保存", b -> {
                    SyncConfig def = new SyncConfig();
                    if (cfg.isHost()) {
                        cfg.hostIgnorePatterns = def.hostIgnorePatterns;
                    } else {
                        cfg.clientWhitelistPatterns = def.clientWhitelistPatterns;
                    }
                    cfg.save(gameDir);
                    updateLabels();
                    statusMsg = "§a已恢复默认匹配规则。";
                }));

        updateLabels();
    }

    private void updateLabels() {
        if (btnRole != null) {
            btnRole.method_25355(txt(cfg.isHost()
                    ? "当前身份: §a房主端 (HOST) - 点击切换为好友端"
                    : "当前身份: §b好友端 (CLIENT) - 点击切换为房主端"));
        }
        if (fieldHostIp != null) {
            fieldHostIp.method_1888(!cfg.isHost());
        }
        if (fieldWhitelistOrIgnore != null) {
            List<String> list = cfg.isHost() ? cfg.hostIgnorePatterns : cfg.clientWhitelistPatterns;
            fieldWhitelistOrIgnore.method_1852(String.join(", ", list));
        }
        if (btnActionSecondary != null) {
            btnActionSecondary.method_25355(txt(cfg.isHost()
                    ? "立即推送热更新给好友"
                    : "测试连接房主 & 拉取热更"));
        }
    }

    private void saveFieldsToConfig() {
        if (fieldHostIp != null) {
            cfg.hostAddress = fieldHostIp.method_1882().trim();
        }
        if (fieldPort != null) {
            try {
                int p = Integer.parseInt(fieldPort.method_1882().trim());
                if (p >= 1024 && p <= 65535) cfg.syncPort = p;
            } catch (NumberFormatException ignored) {
            }
        }
        if (fieldWhitelistOrIgnore != null) {
            String raw = fieldWhitelistOrIgnore.method_1882();
            List<String> parsed = new ArrayList<>();
            for (String s : raw.split(",")) {
                String t = s.trim();
                if (!t.isEmpty()) parsed.add(t);
            }
            if (cfg.isHost()) {
                cfg.hostIgnorePatterns = parsed;
            } else {
                cfg.clientWhitelistPatterns = parsed;
            }
        }
    }

    private void testHostConnectionAsync() {
        String baseUrl = cfg.resolveClientBaseUrl();
        String displayTarget = cfg.resolveClientTargetDisplay();
        String token = cfg.syncToken;
        if (baseUrl.isEmpty()) {
            statusMsg = "§c请先填写房主 IP 地址！";
            return;
        }
        statusMsg = "§e正在测试连接 " + displayTarget + "...";
        Thread t = new Thread(() -> {
            try {
                HttpClient client = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofMillis(cfg.connectTimeoutMs))
                        .build();
                HttpRequest.Builder req = HttpRequest.newBuilder()
                        .uri(URI.create(baseUrl + "/api/health"))
                        .timeout(Duration.ofMillis(4000))
                        .GET();
                if (token != null && !token.isBlank()) {
                    req.header("X-Sync-Token", token);
                }
                HttpResponse<String> resp = client.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() == 200) {
                    statusMsg = "§a连接房主成功！重启游戏时将自动同步差异模组。";
                } else {
                    statusMsg = "§c房主返回 HTTP " + resp.statusCode();
                }
            } catch (Throwable ex) {
                statusMsg = "§c连接失败: " + ex.getClass().getSimpleName();
            }
        }, "ModSync-TestConn");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void method_25394(class_332 ctx, int mouseX, int mouseY, float delta) {
        this.method_25420(ctx, mouseX, mouseY, delta);
        int cx = this.field_22789 / 2;
        int cy = this.field_22790 / 2;
        int panelW = 360;
        int panelH = 216;
        int x1 = cx - panelW / 2;
        int y1 = Math.max(16, cy - 110);
        int xLeft = x1 + 16;

        ctx.method_25294(x1, y1, x1 + panelW, y1 + panelH, 0xCC121620);
        ctx.method_49601(x1, y1, panelW, panelH, 0xFF448AFF);

        ctx.method_25300(this.field_22793, "§l好友模组自动同步中心 (ModSync)", cx, y1 + 10, 0xFFFFFF);

        String hostStatus;
        HostHttpServer srv = HostHttpServer.current();
        if (cfg.isHost()) {
            hostStatus = (srv != null && srv.isRunning())
                    ? String.format("§a同步服务运行中 :%d%s (托管 %d 个模组 / %d 个热更包)",
                            srv.getBoundPort(),
                            srv.isSharedWithMc() ? " [与MC共用]" : "",
                            srv.getLastModCount(),
                            srv.getLastHotCount())
                    : "§cHTTP 服务未启动: " + (srv != null ? srv.getLastError() : "");
        } else {
            hostStatus = cfg.hostAddress.isBlank()
                    ? "§e请填写房主的虚拟局域网/穿透 IP（支持直接填 IP:穿透端口）"
                    : "§7已配置同步目标: " + cfg.resolveClientTargetDisplay();
        }
        ctx.method_25300(this.field_22793, hostStatus, cx, y1 + 22, 0xB8C7E0);

        int topY = Math.max(24, cy - 102);
        ctx.method_25303(this.field_22793, cfg.isHost() ? "§7好友端连接地址示例 (房主本机无需填写):" : "§f房主 IP (穿透可直接填 IP:端口):", xLeft, topY + 50, 0xDCE6F5);
        ctx.method_25303(this.field_22793, "§f同步端口:", xLeft + 232, topY + 50, 0xDCE6F5);
        ctx.method_25303(this.field_22793,
                cfg.isHost() ? "§f房主排除列表 (不同步给好友，逗号分隔):" : "§f好友自留白名单 (防被删的本地Mod，逗号分隔):",
                xLeft, topY + 90, 0xDCE6F5);

        super.method_25394(ctx, mouseX, mouseY, delta);

        if (!statusMsg.isEmpty()) {
            ctx.method_25300(this.field_22793, statusMsg, cx, y1 + panelH - 16, 0x7DF9FF);
        } else {
            ctx.method_25300(this.field_22793, "提示: 快捷键 F8 或命令 /modsync 可随时打开本界面", cx, y1 + panelH - 16, 0x8F9BB3);
        }
    }

    @Override
    public void method_25419() {
        if (this.field_22787 != null) {
            this.field_22787.method_1507(parent);
        }
    }

    private static class_2561 txt(String s) {
        return class_2561.method_43470(s);
    }

    private static class_4185 btn(int x, int y, int w, int h, String label, class_4185.class_4241 onPress) {
        return class_4185.method_46430(txt(label), onPress)
                .method_46434(x, y, w, h)
                .method_46431();
    }
}
