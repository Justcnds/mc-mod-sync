package com.modsync;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Builds the authoritative mod & hot.jar manifest from the host game directory.
 * Strictly free of net.minecraft.* classes.
 */
public final class ManifestBuilder {
    public static final class FileEntry {
        public String name;
        public String relativePath;
        public String sha256;
        public long size;
        public String hotModuleId; // null for normal mods/*.jar

        public FileEntry() {}

        public FileEntry(String name, String relativePath, String sha256, long size, String hotModuleId) {
            this.name = name;
            this.relativePath = relativePath;
            this.sha256 = sha256;
            this.size = size;
            this.hotModuleId = hotModuleId;
        }
    }

    public static final class SyncManifest {
        public long generatedAtMs;
        public List<FileEntry> mods = new ArrayList<>();
        public List<FileEntry> hotModules = new ArrayList<>();
        public List<String> hostIgnorePatterns = new ArrayList<>();
    }

    public record BuiltManifest(SyncManifest manifest, Map<String, Path> modPathsByName, Map<String, Path> hotPathsById) {}

    public static BuiltManifest build(Path gameDir, SyncConfig cfg) throws IOException {
        SyncManifest m = new SyncManifest();
        m.generatedAtMs = System.currentTimeMillis();
        if (cfg.hostIgnorePatterns != null) {
            m.hostIgnorePatterns.addAll(cfg.hostIgnorePatterns);
        }

        Map<String, Path> modMap = new LinkedHashMap<>();
        Map<String, Path> hotMap = new LinkedHashMap<>();

        Path modsDir = gameDir.resolve("mods");
        if (Files.isDirectory(modsDir)) {
            List<Path> jars;
            try (Stream<Path> s = Files.list(modsDir)) {
                jars = s.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                        .sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)))
                        .toList();
            }
            for (Path jar : jars) {
                String fn = jar.getFileName().toString();
                if (SyncConfig.isSelfJar(fn)) continue;
                if (SyncConfig.matchesAny(fn, cfg.hostIgnorePatterns)) continue;

                String hash = HashUtil.sha256Cached(jar);
                long size = Files.size(jar);
                m.mods.add(new FileEntry(fn, "mods/" + fn, hash, size, null));
                modMap.put(fn, jar.toAbsolutePath().normalize());
            }
        }

        if (cfg.syncHotModules != null) {
            for (SyncConfig.HotModuleSpec spec : cfg.syncHotModules) {
                if (spec == null || spec.id == null || spec.relativePath == null) continue;
                Path target = resolveSafeRelative(gameDir, spec.relativePath);
                if (target == null || !Files.isRegularFile(target)) continue;
                String hash = HashUtil.sha256Cached(target);
                long size = Files.size(target);
                String normRel = spec.relativePath.replace('\\', '/');
                m.hotModules.add(new FileEntry(target.getFileName().toString(), normRel, hash, size, spec.id));
                hotMap.put(spec.id, target.toAbsolutePath().normalize());
            }
        }

        return new BuiltManifest(m, modMap, hotMap);
    }

    public static Path resolveSafeRelative(Path root, String relativePath) {
        if (root == null || relativePath == null || relativePath.isBlank()) return null;
        String clean = relativePath.replace('\\', '/').trim();
        while (clean.startsWith("/")) clean = clean.substring(1);
        Path normRoot = root.toAbsolutePath().normalize();
        Path resolved = normRoot.resolve(clean).normalize();
        if (!resolved.startsWith(normRoot)) return null;
        return resolved;
    }
}
