package com.modsync;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Fast SHA-256 hashing with size+mtime memoization.
 */
public final class HashUtil {
    private record CachedHash(long size, long mtime, String sha256) {}
    private static final Map<Path, CachedHash> CACHE = new ConcurrentHashMap<>();

    private HashUtil() {}

    public static String sha256Cached(Path file) throws IOException {
        Path norm = file.toAbsolutePath().normalize();
        long size = Files.size(norm);
        long mtime = Files.getLastModifiedTime(norm).toMillis();
        CachedHash c = CACHE.get(norm);
        if (c != null && c.size() == size && c.mtime() == mtime) {
            return c.sha256();
        }
        String hash = sha256(norm);
        CACHE.put(norm, new CachedHash(size, mtime, hash));
        return hash;
    }

    public static String sha256(Path file) throws IOException {
        MessageDigest md = newDigest();
        byte[] buf = new byte[65536];
        try (InputStream in = Files.newInputStream(file)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        }
        return toHex(md.digest());
    }

    public static String sha256(byte[] bytes) {
        MessageDigest md = newDigest();
        md.update(bytes);
        return toHex(md.digest());
    }

    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
