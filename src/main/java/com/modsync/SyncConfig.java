package com.modsync;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Persistent configuration stored at <gameDir>/config/mc-mod-sync/config.json.
 * Strictly free of net.minecraft.* classes so it is safe during Fabric PreLaunch.
 */
public final class SyncConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public String role = "CLIENT"; // "HOST" or "CLIENT"
    public String hostAddress = "";
    public int syncPort = 25565;
    public String syncToken = "";
    public int connectTimeoutMs = 5000;
    public int readTimeoutMs = 20000;
    public boolean enableInGameHotPush = true;
    public boolean backupRemovedMods = true;

    public List<String> hostIgnorePatterns = new ArrayList<>(List.of(
            "*replaymod*",
            "*Axiom*",
            "*bbs*",
            "*.disabled",
            "*.bak*",
            "_backup_*"
    ));

    public static final List<String> BUILTIN_CLIENT_PROTECTED = List.of(
            "*bbs*",
            "*replaymod*",
            "*axiom*"
    );

    public List<String> clientWhitelistPatterns = new ArrayList<>(List.of(
            "*journeymap*",
            "*iris*",
            "*sodium*",
            "*indium*",
            "*bbs*",
            "*replaymod*",
            "*axiom*"
    ));

    public List<HotModuleSpec> syncHotModules = new ArrayList<>(List.of(
            new HotModuleSpec(
                    "mc_1000ai_hunt",
                    "config/mc-1000ai-hunt/hot.jar",
                    "com.aihunt.shell.AiHuntAgent",
                    "loadFromPathOrDefault",
                    "SINGLE_NULL_STRING"
            ),
            new HotModuleSpec(
                    "mc_prop_hunt",
                    "config/mc-prop-hunt/hot.jar",
                    "com.prophunt.shell.PropHuntBridge",
                    "loadHotJar",
                    "PATH_AND_REASON"
            )
    ));

    public static final class HotModuleSpec {
        public String id;
        public String relativePath;
        public String reloadClass;
        public String reloadMethod;
        public String reloadArgType; // "SINGLE_NULL_STRING" | "SINGLE_PATH" | "PATH_AND_REASON" | "NO_ARG"

        public HotModuleSpec() {}

        public HotModuleSpec(String id, String relativePath, String reloadClass, String reloadMethod, String reloadArgType) {
            this.id = id;
            this.relativePath = relativePath;
            this.reloadClass = reloadClass;
            this.reloadMethod = reloadMethod;
            this.reloadArgType = reloadArgType;
        }
    }

    public boolean isHost() {
        return "HOST".equalsIgnoreCase(role);
    }

    /**
     * Resolves the HTTP base URL for CLIENT sync calls.
     * Supports plain IP/domain (e.g. "203.0.113.10" -> uses syncPort) as well as
     * explicit host:port / FRP address strings (e.g. "203.0.113.10:25565" -> keeps 62274).
     */
    public String resolveClientBaseUrl() {
        String raw = hostAddress == null ? "" : hostAddress.trim();
        if (raw.startsWith("http://")) raw = raw.substring(7);
        else if (raw.startsWith("https://")) raw = raw.substring(8);
        while (raw.endsWith("/")) raw = raw.substring(0, raw.length() - 1);
        if (raw.isEmpty()) return "";

        int colonIdx = raw.lastIndexOf(':');
        boolean hasExplicitPort = false;
        if (colonIdx > 0 && !(raw.startsWith("[") && !raw.endsWith("]") && raw.indexOf(']') > colonIdx)) {
            String maybePort = raw.substring(colonIdx + 1);
            if (maybePort.matches("\\d{1,5}")) {
                hasExplicitPort = true;
            }
        }
        return hasExplicitPort ? ("http://" + raw) : ("http://" + raw + ":" + syncPort);
    }

    public String resolveClientTargetDisplay() {
        String base = resolveClientBaseUrl();
        return base.startsWith("http://") ? base.substring(7) : base;
    }

    public static Path configPath(Path gameDir) {
        return gameDir.resolve("config").resolve("mc-mod-sync").resolve("config.json");
    }

    public static SyncConfig load(Path gameDir) {
        Path p = configPath(gameDir);
        if (Files.isRegularFile(p)) {
            try {
                String json = Files.readString(p, StandardCharsets.UTF_8);
                SyncConfig parsed = GSON.fromJson(json, SyncConfig.class);
                if (parsed != null) {
                    parsed.normalize();
                    return parsed;
                }
            } catch (Throwable t) {
                System.err.println("[ModSync] Failed to parse config.json, using defaults: " + t.getMessage());
            }
        }
        SyncConfig def = new SyncConfig();
        def.normalize();
        def.save(gameDir);
        return def;
    }

    public void save(Path gameDir) {
        normalize();
        Path p = configPath(gameDir);
        try {
            Files.createDirectories(p.getParent());
            Files.writeString(p, GSON.toJson(this), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            System.err.println("[ModSync] Failed to save config.json: " + t.getMessage());
        }
    }

    public void normalize() {
        if (!"HOST".equalsIgnoreCase(role)) {
            role = "CLIENT";
        } else {
            role = "HOST";
        }
        if (hostAddress == null) hostAddress = "";
        hostAddress = hostAddress.trim();
        if (syncPort < 1024 || syncPort > 65535) syncPort = 25565;
        if (syncToken == null) syncToken = "";
        if (connectTimeoutMs < 500 || connectTimeoutMs > 30000) connectTimeoutMs = 3000;
        if (readTimeoutMs < 2000 || readTimeoutMs > 120000) readTimeoutMs = 20000;
        if (hostIgnorePatterns == null) hostIgnorePatterns = new ArrayList<>();
        if (clientWhitelistPatterns == null) clientWhitelistPatterns = new ArrayList<>();
        if (syncHotModules == null) syncHotModules = new ArrayList<>();
    }

    public static boolean matchesAny(String fileName, List<String> patterns) {
        if (fileName == null || patterns == null) return false;
        String lower = fileName.toLowerCase(Locale.ROOT);
        for (String pat : patterns) {
            if (pat == null || pat.isBlank()) continue;
            String p = pat.trim().toLowerCase(Locale.ROOT);
            if (wildcardMatch(lower, p)) return true;
        }
        return false;
    }

    public static boolean isSelfJar(String fileName) {
        if (fileName == null) return false;
        String lower = fileName.toLowerCase(Locale.ROOT);
        return lower.startsWith("mc-mod-sync") && lower.endsWith(".jar");
    }

    private static boolean wildcardMatch(String text, String pattern) {
        StringBuilder sb = new StringBuilder("^");
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            switch (c) {
                case '*' -> sb.append(".*");
                case '?' -> sb.append('.');
                default -> sb.append(Pattern.quote(String.valueOf(c)));
            }
        }
        sb.append('$');
        return text.matches(sb.toString());
    }
}
