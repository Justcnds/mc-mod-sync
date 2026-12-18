package com.modsync;

import com.google.gson.Gson;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Performs PreLaunch HTTP manifest comparison, downloads missing/updated mods & hot.jars,
 * and triggers a safe Windows lock-releasing auto-relaunch only when normal mods/*.jar change.
 * Strictly free of net.minecraft.* classes.
 */
public final class ClientPreLaunchSyncer {
    private static final Gson GSON = new Gson();

    public static final class SyncResult {
        public boolean connected;
        public boolean timeoutOrOffline;
        public String message = "";
        public int hotUpdatedCount;
        public int modsStagedCount;
        public int modsRemovedCount;
        public boolean needsRelaunch;
    }

    private ClientPreLaunchSyncer() {}

    public static boolean consumeSkipOnceMarker(Path gameDir) {
        if ("true".equalsIgnoreCase(System.getProperty("modsync.skipOnce"))) {
            return true;
        }
        Path marker = gameDir.resolve("config").resolve("mc-mod-sync").resolve("tmp").resolve("skip_once.marker");
        if (!Files.isRegularFile(marker)) return false;
        try {
            String content = Files.readString(marker, StandardCharsets.UTF_8).trim();
            Files.deleteIfExists(marker);
            long ts = Long.parseLong(content);
            return Math.abs(System.currentTimeMillis() - ts) < 30_000L;
        } catch (Throwable ignored) {
            try {
                Files.deleteIfExists(marker);
            } catch (IOException ignored2) {
            }
            return false;
        }
    }

    public static void runPreLaunch(Path gameDir, SyncConfig cfg) {
        if (cfg.hostAddress == null || cfg.hostAddress.isBlank()) {
            System.out.println("[ModSync-PreLaunch] 尚未设置房主 IP，跳过启动前同步（进游戏后按 F8 或输入 /modsync 设置）。");
            return;
        }
        if (consumeSkipOnceMarker(gameDir)) {
            System.out.println("[ModSync-PreLaunch] 检测到重启完成标记，本次跳过重复同步。");
            return;
        }

        SyncProgressWindow ui = new SyncProgressWindow();
        try {
            ui.update("正在连接房主检查模组更新...", "目标: " + cfg.resolveClientTargetDisplay(), -1);
            SyncResult res = syncOnce(gameDir, cfg, ui);
            if (res.timeoutOrOffline) {
                ui.update("房主未在线或连接超时，已跳过同步", res.message, 100);
                sleepQuiet(2200);
                return;
            }
            if (!res.connected) {
                ui.update("同步检查未完成，继续进入游戏", res.message, 100);
                sleepQuiet(2200);
                return;
            }
            if (!res.needsRelaunch) {
                String summary = res.hotUpdatedCount > 0
                        ? ("模组已同步（含 " + res.hotUpdatedCount + " 个热更包），无需重启")
                        : "所有模组均已与房主一致";
                ui.update("同步完成，正在进入游戏...", summary, 100);
                sleepQuiet(450);
                return;
            }

            ui.update("模组更新下载完毕，正在自动重启生效...",
                    String.format("新增/更新 %d 个，清理 %d 个", res.modsStagedCount, res.modsRemovedCount), 100);
            boolean spawned = spawnApplyAndRelaunch(gameDir, cfg);
            if (spawned) {
                ui.close();
                Runtime.getRuntime().halt(0);
            } else {
                ui.update("自动重启调起失败，请手动重启一次游戏以生效新模组", "", 100);
                sleepQuiet(1500);
            }
        } finally {
            ui.close();
        }
    }

    public static SyncResult syncOnce(Path gameDir, SyncConfig cfg, SyncProgressWindow ui) {
        SyncResult res = new SyncResult();
        String baseUrl = cfg.resolveClientBaseUrl();
        if (baseUrl.isEmpty()) {
            res.timeoutOrOffline = true;
            res.message = "未配置有效房主地址";
            return res;
        }

        URI targetUri = URI.create(baseUrl);
        String targetHost = targetUri.getHost();
        int targetPort = targetUri.getPort() > 0 ? targetUri.getPort() : cfg.syncPort;

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(cfg.connectTimeoutMs))
                .build();

        boolean useBinary = false;
        ManifestBuilder.SyncManifest remote = null;
        Throwable binaryErr = null;
        if (targetHost != null && !targetHost.isBlank()) {
            try {
                String manifestJson = ModSyncBinaryProtocol.fetchManifestBinary(
                        targetHost, targetPort, cfg.syncToken, Math.max(cfg.connectTimeoutMs, 5000), cfg.readTimeoutMs);
                remote = GSON.fromJson(manifestJson, ManifestBuilder.SyncManifest.class);
                if (remote != null) {
                    useBinary = true;
                }
            } catch (Throwable bt) {
                binaryErr = bt;
            }
        }

        if (!useBinary) {
            try {
                HttpRequest.Builder req = HttpRequest.newBuilder()
                        .uri(URI.create(baseUrl + "/api/manifest"))
                        .timeout(Duration.ofMillis(Math.max(cfg.connectTimeoutMs, 5000)))
                        .GET();
                if (cfg.syncToken != null && !cfg.syncToken.isBlank()) {
                    req.header("X-Sync-Token", cfg.syncToken.trim());
                }
                HttpResponse<String> resp = client.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() != 200) {
                    res.timeoutOrOffline = true;
                    if (resp.statusCode() == 501) {
                        res.message = "SakuraFRP 拦截了明文 HTTP(501)，请让房主也更新至最新版同步器！";
                    } else {
                        res.message = "房主返回状态码 HTTP " + resp.statusCode();
                    }
                    return res;
                }
                remote = GSON.fromJson(resp.body(), ManifestBuilder.SyncManifest.class);
                if (remote == null) {
                    res.message = "清单解析为空";
                    return res;
                }
            } catch (Throwable t) {
                Throwable err = binaryErr != null ? binaryErr : t;
                res.timeoutOrOffline = true;
                res.message = err.getClass().getSimpleName() + (err.getMessage() != null ? ": " + err.getMessage() : "");
                return res;
            }
        }

        res.connected = true;

        try {
            // 1. Direct hot.jar updates (not locked by Fabric in mods/, zero restart!)
            if (remote.hotModules != null) {
                for (ManifestBuilder.FileEntry hot : remote.hotModules) {
                    if (hot == null || hot.relativePath == null || hot.hotModuleId == null) continue;
                    Path localHot = ManifestBuilder.resolveSafeRelative(gameDir, hot.relativePath);
                    if (localHot == null) continue;
                    boolean upToDate = Files.isRegularFile(localHot)
                            && hot.sha256.equalsIgnoreCase(HashUtil.sha256Cached(localHot));
                    if (upToDate) continue;

                    if (ui != null) ui.update("正在同步热更新包...", hot.relativePath, 15);
                    Files.createDirectories(localHot.getParent());
                    Path part = localHot.resolveSibling(localHot.getFileName() + ".part");
                    downloadAndVerify(useBinary, targetHost, targetPort, client, baseUrl, cfg.syncToken,
                            cfg.connectTimeoutMs, cfg.readTimeoutMs, "hot", hot.hotModuleId, part, hot.sha256);
                    Files.move(part, localHot, StandardCopyOption.REPLACE_EXISTING);
                    res.hotUpdatedCount++;
                }
            }

            // 2. Diff mods/*.jar
            Path modsDir = gameDir.resolve("mods");
            Files.createDirectories(modsDir);
            Map<String, Path> localMods = new LinkedHashMap<>();
            try (Stream<Path> s = Files.list(modsDir)) {
                for (Path p : s.filter(Files::isRegularFile).toList()) {
                    String fn = p.getFileName().toString();
                    if (fn.toLowerCase(Locale.ROOT).endsWith(".jar")) {
                        localMods.put(fn, p);
                    }
                }
            }

            Map<String, ManifestBuilder.FileEntry> remoteModsByName = new LinkedHashMap<>();
            List<ManifestBuilder.FileEntry> toDownload = new ArrayList<>();
            if (remote.mods != null) {
                for (ManifestBuilder.FileEntry me : remote.mods) {
                    if (me == null || me.name == null || me.name.isBlank()) continue;
                    if (SyncConfig.isSelfJar(me.name)) continue;
                    remoteModsByName.put(me.name, me);
                    Path existing = localMods.get(me.name);
                    if (existing == null || !me.sha256.equalsIgnoreCase(HashUtil.sha256Cached(existing))) {
                        toDownload.add(me);
                    }
                }
            }

            List<String> toRemove = new ArrayList<>();
            for (String localName : localMods.keySet()) {
                if (SyncConfig.isSelfJar(localName)) continue;
                if (remoteModsByName.containsKey(localName)) continue;
                if (SyncConfig.matchesAny(localName, cfg.clientWhitelistPatterns)) continue;
                // Protect client's own tools if the host explicitly excluded them from sync (e.g. *bbs*, *replaymod*, *Axiom*)
                if (SyncConfig.matchesAny(localName, remote.hostIgnorePatterns)) continue;
                if (SyncConfig.matchesAny(localName, SyncConfig.BUILTIN_CLIENT_PROTECTED)) continue;
                toRemove.add(localName);
            }

            Path tmpDir = gameDir.resolve("config").resolve("mc-mod-sync").resolve("tmp");
            Path stagingDir = gameDir.resolve("config").resolve("mc-mod-sync").resolve("staging");
            clearDirectory(stagingDir);
            Files.createDirectories(tmpDir);
            Files.createDirectories(stagingDir);

            int totalOps = toDownload.size() + (toRemove.isEmpty() ? 0 : 1);
            int done = 0;
            for (ManifestBuilder.FileEntry me : toDownload) {
                int pct = totalOps > 0 ? Math.min(95, 20 + (done * 75) / Math.max(1, totalOps)) : 80;
                if (ui != null) ui.update("正在下载模组 (" + (done + 1) + "/" + toDownload.size() + ")...", me.name, pct);
                Path targetStage = stagingDir.resolve(me.name);
                downloadAndVerify(useBinary, targetHost, targetPort, client, baseUrl, cfg.syncToken,
                        cfg.connectTimeoutMs, cfg.readTimeoutMs, "mod", me.name, targetStage, me.sha256);
                res.modsStagedCount++;
                done++;
            }

            Path removeListFile = tmpDir.resolve("remove_list.txt");
            if (!toRemove.isEmpty()) {
                Files.write(removeListFile, toRemove, StandardCharsets.UTF_8);
                res.modsRemovedCount = toRemove.size();
            } else {
                Files.deleteIfExists(removeListFile);
            }

            res.needsRelaunch = res.modsStagedCount > 0 || res.modsRemovedCount > 0;
            res.message = "OK";
            return res;
        } catch (Throwable t) {
            res.message = "同步过程出错: " + t.getMessage();
            t.printStackTrace();
            return res;
        }
    }

    private static void downloadAndVerify(boolean useBinary, String host, int port,
                                          HttpClient client, String baseUrl, String token,
                                          int connectTimeoutMs, int readTimeoutMs,
                                          String kind, String name, Path destFile, String expectedSha) throws Exception {
        if (useBinary) {
            ModSyncBinaryProtocol.downloadFileBinary(host, port, token, connectTimeoutMs, readTimeoutMs, kind, name, destFile);
        } else {
            String encoded = URLEncoder.encode(name, StandardCharsets.UTF_8);
            HttpRequest.Builder req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/file?kind=" + kind + "&name=" + encoded))
                    .timeout(Duration.ofMillis(readTimeoutMs))
                    .GET();
            if (token != null && !token.isBlank()) {
                req.header("X-Sync-Token", token.trim());
            }
            HttpResponse<InputStream> resp = client.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
            if (resp.statusCode() != 200) {
                throw new IOException("下载 " + name + " 失败，HTTP " + resp.statusCode());
            }
            try (InputStream in = resp.body()) {
                Files.copy(in, destFile, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        String actualSha = HashUtil.sha256(destFile);
        if (expectedSha != null && !expectedSha.isBlank() && !expectedSha.equalsIgnoreCase(actualSha)) {
            Files.deleteIfExists(destFile);
            throw new IOException(name + " SHA-256 校验失败！");
        }
    }

    private static boolean spawnApplyAndRelaunch(Path gameDir, SyncConfig cfg) {
        try {
            long pid = ProcessHandle.current().pid();
            String relaunchLog = System.getProperty("modsync.relaunchLog", "");
            Path tmpDir = gameDir.resolve("config").resolve("mc-mod-sync").resolve("tmp");
            Path capturedFlag = tmpDir.resolve("captured.flag");
            Files.deleteIfExists(capturedFlag);

            Path psScript = tmpDir.resolve("apply_sync.ps1");
            String script = """
param(
    [int]$WaitPid,
    [string]$GameDir,
    [int]$BackupRemoved,
    [string]$RelaunchLog
)
$ErrorActionPreference = 'Stop'
$TmpDir = Join-Path $GameDir 'config\\mc-mod-sync\\tmp'
$CapturedFlag = Join-Path $TmpDir 'captured.flag'
$StagingDir = Join-Path $GameDir 'config\\mc-mod-sync\\staging'
$ModsDir = Join-Path $GameDir 'mods'
$RemoveList = Join-Path $TmpDir 'remove_list.txt'
$SkipMarker = Join-Path $TmpDir 'skip_once.marker'

$procInfo = Get-CimInstance Win32_Process -Filter "ProcessId=$WaitPid"
if (-not $procInfo -or -not $procInfo.CommandLine) {
    exit 1
}
$rawCmd = $procInfo.CommandLine
$workDir = (Get-Location).Path
Set-Content -Path $CapturedFlag -Value 'ok' -Encoding UTF8

try {
    Wait-Process -Id $WaitPid -Timeout 15 -ErrorAction SilentlyContinue
} catch {}
Start-Sleep -Milliseconds 350

if (Test-Path $RemoveList) {
    $lines = Get-Content -Path $RemoveList -Encoding UTF8 | Where-Object { $_ -and $_.Trim() -ne '' }
    if ($lines) {
        $backupDir = Join-Path $ModsDir ('_sync_backup\\' + (Get-Date -Format 'yyyyMMdd_HHmmss'))
        if ($BackupRemoved -eq 1) {
            New-Item -ItemType Directory -Force -Path $backupDir | Out-Null
        }
        foreach ($name in $lines) {
            $src = Join-Path $ModsDir $name.Trim()
            if (Test-Path $src) {
                if ($BackupRemoved -eq 1) {
                    Move-Item -Force -Path $src -Destination (Join-Path $backupDir $name.Trim())
                } else {
                    Remove-Item -Force -Path $src
                }
            }
        }
    }
    Remove-Item -Force -Path $RemoveList -ErrorAction SilentlyContinue
}

if (Test-Path $StagingDir) {
    Get-ChildItem -Path $StagingDir -Filter '*.jar' -File | ForEach-Object {
        Move-Item -Force -Path $_.FullName -Destination (Join-Path $ModsDir $_.Name)
    }
}

$nowMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
Set-Content -Path $SkipMarker -Value $nowMs -Encoding UTF8

Add-Type -TypeDefinition @"
using System;
using System.ComponentModel;
using System.Runtime.InteropServices;
public static class WinCmdSplit {
    [DllImport("shell32.dll", SetLastError = true)]
    private static extern IntPtr CommandLineToArgvW([MarshalAs(UnmanagedType.LPWStr)] string lpCmdLine, out int pNumArgs);
    [DllImport("kernel32.dll")]
    private static extern IntPtr LocalFree(IntPtr hMem);
    public static string[] Split(string cmdLine) {
        int argc;
        IntPtr argv = CommandLineToArgvW(cmdLine, out argc);
        if (argv == IntPtr.Zero) throw new Win32Exception(Marshal.GetLastWin32Error());
        try {
            string[] res = new string[argc];
            for (int i = 0; i < argc; i++) {
                IntPtr ptr = Marshal.ReadIntPtr(argv, i * IntPtr.Size);
                res[i] = Marshal.PtrToStringUni(ptr);
            }
            return res;
        } finally {
            LocalFree(argv);
        }
    }
}
"@

$parts = [WinCmdSplit]::Split($rawCmd)
$exe = $parts[0]
$argList = @()
if ($parts.Length -gt 1) {
    $argList = $parts[1..($parts.Length - 1)]
}
$escapedArgs = ($argList | ForEach-Object {
    '"' + ($_ -replace '(\\\\*)"', '$1$1\\"' -replace '(\\\\+)$', '$1$1') + '"'
}) -join ' '

if ($RelaunchLog -and $RelaunchLog.Trim() -ne '') {
    Start-Process -FilePath $exe -ArgumentList $escapedArgs -WorkingDirectory $GameDir -RedirectStandardOutput $RelaunchLog -RedirectStandardError ($RelaunchLog + '.err') -WindowStyle Hidden | Out-Null
} else {
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $exe
    $psi.Arguments = $escapedArgs
    $psi.WorkingDirectory = $GameDir
    $psi.UseShellExecute = $false
    [System.Diagnostics.Process]::Start($psi) | Out-Null
}
""";
            Files.writeString(psScript, script, StandardCharsets.UTF_8);

            new ProcessBuilder(
                    "powershell.exe",
                    "-NoProfile",
                    "-ExecutionPolicy", "Bypass",
                    "-WindowStyle", "Hidden",
                    "-File", psScript.toAbsolutePath().toString(),
                    "-WaitPid", Long.toString(pid),
                    "-GameDir", gameDir.toAbsolutePath().normalize().toString(),
                    "-BackupRemoved", cfg.backupRemovedMods ? "1" : "0",
                    "-RelaunchLog", relaunchLog
            ).start();

            long deadline = System.currentTimeMillis() + 5000L;
            while (System.currentTimeMillis() < deadline) {
                if (Files.isRegularFile(capturedFlag)) {
                    return true;
                }
                Thread.sleep(50);
            }
            return false;
        } catch (Throwable t) {
            t.printStackTrace();
            return false;
        }
    }

    private static void clearDirectory(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : s.toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
