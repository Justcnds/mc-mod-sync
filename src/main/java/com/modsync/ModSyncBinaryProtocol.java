package com.modsync;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Pure binary TCP framing protocol ("MDFS") for FriendModSync.
 * Contains ZERO HTTP headers/keywords so SakuraFRP / reverse proxies treat it
 * as opaque game TCP traffic and never trigger HTTP 501 Not Implemented blocks.
 */
public final class ModSyncBinaryProtocol {
    public static final byte[] MAGIC = new byte[]{'M', 'D', 'F', 'S'};
    public static final byte OP_MANIFEST = 1;
    public static final byte OP_FILE = 2;

    private ModSyncBinaryProtocol() {}

    public static boolean isMagic(byte[] fourBytes) {
        return fourBytes != null && fourBytes.length >= 4
                && fourBytes[0] == MAGIC[0]
                && fourBytes[1] == MAGIC[1]
                && fourBytes[2] == MAGIC[2]
                && fourBytes[3] == MAGIC[3];
    }

    /**
     * Handles an incoming binary sync connection after the 4-byte MAGIC has already been read.
     */
    public static void handleServerConnection(InputStream rawIn, OutputStream rawOut,
                                              Path gameDir, SyncConfig config) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(rawIn, 8192));
        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(rawOut, 65536));

        String token = readShortUtf(in);
        byte op = in.readByte();
        String expected = config.syncToken == null ? "" : config.syncToken.trim();
        if (!expected.isEmpty() && !expected.equals(token)) {
            writeResponseHeader(out, 403, 0L);
            out.flush();
            return;
        }

        if (op == OP_MANIFEST) {
            ManifestBuilder.BuiltManifest built = ManifestBuilder.build(gameDir, config);
            byte[] jsonBytes = HostHttpServer.toJsonBytes(built.manifest());
            writeResponseHeader(out, 200, jsonBytes.length);
            out.write(jsonBytes);
            out.flush();
            return;
        }

        if (op == OP_FILE) {
            String kind = readShortUtf(in);
            String name = readShortUtf(in);
            ManifestBuilder.BuiltManifest built = ManifestBuilder.build(gameDir, config);
            Path target = "hot".equalsIgnoreCase(kind)
                    ? built.hotPathsById().get(name)
                    : built.modPathsByName().get(name);
            if (target == null || !Files.isRegularFile(target)) {
                writeResponseHeader(out, 404, 0L);
                out.flush();
                return;
            }
            long len = Files.size(target);
            writeResponseHeader(out, 200, len);
            try (InputStream fis = Files.newInputStream(target)) {
                byte[] buf = new byte[65536];
                int r;
                while ((r = fis.read(buf)) != -1) {
                    out.write(buf, 0, r);
                }
            }
            out.flush();
            return;
        }

        writeResponseHeader(out, 400, 0L);
        out.flush();
    }

    public static String fetchManifestBinary(String host, int port, String token,
                                             int connectTimeoutMs, int readTimeoutMs) throws IOException {
        try (Socket sock = openBinarySocket(host, port, connectTimeoutMs, readTimeoutMs)) {
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(sock.getOutputStream(), 1024));
            DataInputStream in = new DataInputStream(new BufferedInputStream(sock.getInputStream(), 32768));

            out.write(MAGIC);
            writeShortUtf(out, token == null ? "" : token.trim());
            out.writeByte(OP_MANIFEST);
            out.flush();

            int status = readResponseStatus(in);
            long len = in.readLong();
            if (status == 403) throw new IOException("同步密钥 (syncToken) 不匹配");
            if (status != 200) throw new IOException("房主返回错误状态码 " + status);
            if (len < 0 || len > 32 * 1024 * 1024L) throw new IOException("清单大小异常: " + len);

            byte[] data = in.readNBytes((int) len);
            if (data.length != len) throw new EOFException("清单接收不完整");
            return new String(data, StandardCharsets.UTF_8);
        }
    }

    public static void downloadFileBinary(String host, int port, String token,
                                          int connectTimeoutMs, int readTimeoutMs,
                                          String kind, String name, Path destFile) throws IOException {
        try (Socket sock = openBinarySocket(host, port, connectTimeoutMs, readTimeoutMs)) {
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(sock.getOutputStream(), 1024));
            DataInputStream in = new DataInputStream(new BufferedInputStream(sock.getInputStream(), 65536));

            out.write(MAGIC);
            writeShortUtf(out, token == null ? "" : token.trim());
            out.writeByte(OP_FILE);
            writeShortUtf(out, kind);
            writeShortUtf(out, name);
            out.flush();

            int status = readResponseStatus(in);
            long len = in.readLong();
            if (status == 403) throw new IOException("同步密钥 (syncToken) 不匹配");
            if (status == 404) throw new IOException("房主未找到文件: " + name);
            if (status != 200) throw new IOException("下载 " + name + " 失败，状态码 " + status);
            if (len < 0 || len > 512L * 1024 * 1024) throw new IOException("文件大小异常: " + len);

            Path part = destFile.resolveSibling(destFile.getFileName() + ".part");
            try (OutputStream fos = new BufferedOutputStream(Files.newOutputStream(part), 65536)) {
                byte[] buf = new byte[65536];
                long remaining = len;
                while (remaining > 0) {
                    int toRead = (int) Math.min(buf.length, remaining);
                    int r = in.read(buf, 0, toRead);
                    if (r < 0) throw new EOFException("下载 " + name + " 中途断开");
                    fos.write(buf, 0, r);
                    remaining -= r;
                }
            }
            Files.move(part, destFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static Socket openBinarySocket(String host, int port, int connectTimeoutMs, int readTimeoutMs) throws IOException {
        Socket sock = new Socket();
        sock.setTcpNoDelay(true);
        sock.connect(new InetSocketAddress(host, port), Math.max(1500, connectTimeoutMs));
        sock.setSoTimeout(Math.max(5000, readTimeoutMs));
        return sock;
    }

    private static void writeResponseHeader(DataOutputStream out, int status, long len) throws IOException {
        out.write(MAGIC);
        out.writeShort(status);
        out.writeLong(len);
    }

    private static int readResponseStatus(DataInputStream in) throws IOException {
        byte[] magic = in.readNBytes(4);
        if (!isMagic(magic)) {
            throw new IOException("协议响应头异常（对方可能未升级支持 MDFS 二进制同步）");
        }
        return in.readUnsignedShort();
    }

    private static void writeShortUtf(DataOutputStream out, String s) throws IOException {
        byte[] b = (s == null ? "" : s).getBytes(StandardCharsets.UTF_8);
        if (b.length > 65535) throw new IOException("字段过长");
        out.writeShort(b.length);
        out.write(b);
    }

    private static String readShortUtf(DataInputStream in) throws IOException {
        int len = in.readUnsignedShort();
        byte[] b = in.readNBytes(len);
        if (b.length != len) throw new EOFException("字符串读取不完整");
        return new String(b, StandardCharsets.UTF_8);
    }
}
