package com.modsync;

import java.nio.file.Path;
import java.util.List;

/**
 * Standalone headless HTTP server launcher so the host can serve mod updates
 * to friends even without launching Minecraft.
 */
public final class StandaloneHostMain {
    public static void main(String[] args) throws Exception {
        Path gameDir = Path.of(".").toAbsolutePath().normalize();
        for (int i = 0; i < args.length - 1; i++) {
            if ("--gameDir".equalsIgnoreCase(args[i])) {
                gameDir = Path.of(args[i + 1]).toAbsolutePath().normalize();
            }
        }

        SyncConfig cfg = SyncConfig.load(gameDir);
        System.out.println("====================================================");
        System.out.println("  FriendModSync 独立同步服务端");
        System.out.println("  游戏目录: " + gameDir);
        System.out.println("  同步端口: " + cfg.syncPort);
        System.out.println("====================================================");

        HostHttpServer server = HostHttpServer.ensureRunning(gameDir, cfg);
        if (!server.isRunning()) {
            System.err.println("启动失败: " + server.getLastError());
            System.exit(1);
        }

        List<String> ips = HostHttpServer.listLocalIpv4s();
        if (!ips.isEmpty()) {
            System.out.println("本机可用网卡 IP（将其中虚拟局域网/内网穿透 IP 发给朋友）：");
            for (String ip : ips) {
                System.out.println("  -> " + ip + ":" + server.getBoundPort());
            }
        }
        System.out.println("正在持续监听 mods/ 与热更包变化，按 Ctrl+C 或关闭窗口停止...");

        int prevMods = server.getLastModCount();
        int prevHot = server.getLastHotCount();
        while (true) {
            Thread.sleep(2000);
            SyncConfig reloaded = SyncConfig.load(gameDir);
            if (reloaded.syncPort != server.getBoundPort()) {
                server = HostHttpServer.ensureRunning(gameDir, reloaded);
            } else {
                server.refreshCountsQuietly();
            }
            int cm = server.getLastModCount();
            int ch = server.getLastHotCount();
            if (cm != prevMods || ch != prevHot) {
                prevMods = cm;
                prevHot = ch;
                System.out.println("[ModSync-Host] 检测到文件变更 -> 当前托管模组: " + cm + " 个, 热更包: " + ch + " 个");
            }
        }
    }
}
