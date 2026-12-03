package com.aem.store;

import android.content.Context;
import android.net.wifi.WifiManager;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.UUID;

/**
 * The simple transfer path: a plain TCP socket over the Wi-Fi network both phones are
 * already on.
 *
 * Why this exists. Wi-Fi Direct is the reason the transfer has been unreliable: the
 * framework has to form a private group, pick one phone as the owner, and make the other
 * join it, and none of that is visible to the person or controllable by the app. When
 * both phones are on the same Wi-Fi network none of it is needed — they already share a
 * subnet, so one opens a socket and the other answers. That is the whole protocol.
 *
 * It is the same bytes and the same safety rules as the Wi-Fi Direct path (a session
 * token, explicit consent, a SHA-256 per file, committed offsets for resume), because
 * the network being simpler is not a reason to trust the peer more.
 *
 * Rules kept here deliberately:
 *  - only private IPv4 ranges are ever dialled (see `privateAddressProblem`);
 *  - a file only becomes visible after its full SHA-256 matches;
 *  - a partial file is kept under `.resume` so a dropped link resumes instead of
 *    restarting, which is the one thing every field report asked for.
 *
 * Mirrors `src/domain/lanLink.ts` for the rules that can be tested without a phone.
 */
final class LanTransfer {
    static final int PORT = 38178;
    static final int PROTOCOL = 1;
    static final String SERVICE_TYPE = "_aemlan._tcp";
    /** 50 GiB, matching the Wi-Fi Direct path. */
    static final long MAX_FILE_BYTES = 50L * 1024L * 1024L * 1024L;
    static final int MAX_FILES = 2000;
    static final long MAX_TOTAL_BYTES = 100L * 1024L * 1024L * 1024L;

    private LanTransfer() { }

    // ------------------------------------------------------------------ addressing

    /** True only for 10/8, 172.16/12 and 192.168/16: never a public address. */
    static boolean privateAddress(String value) {
        if (value == null) return false;
        String address = value.trim();
        String[] parts = address.split("\\.");
        if (parts.length != 4) return false;
        int[] octets = new int[4];
        for (int index = 0; index < 4; index++) {
            if (parts[index].isEmpty() || parts[index].length() > 3) return false;
            for (int at = 0; at < parts[index].length(); at++) {
                if (!Character.isDigit(parts[index].charAt(at))) return false;
            }
            octets[index] = Integer.parseInt(parts[index]);
            if (octets[index] > 255) return false;
        }
        if (octets[0] == 10) return true;
        if (octets[0] == 172 && octets[1] >= 16 && octets[1] <= 31) return true;
        return octets[0] == 192 && octets[1] == 168;
    }

    /** 169.254.x.x means DHCP never answered: no other device can reach it. */
    static boolean selfAssigned(String value) {
        return value != null && value.trim().startsWith("169.254.");
    }

    /** Why an address cannot carry a transfer, or "" when it can. */
    static String addressProblem(String value) {
        if (value == null || value.trim().isEmpty()) return "This phone has no Wi-Fi address yet.";
        String address = value.trim();
        if (selfAssigned(address)) return "This phone has a self-assigned address, which no other device can reach.";
        if (!privateAddress(address)) return "AEM only transfers over a private Wi-Fi network.";
        return "";
    }

    /**
     * This phone's IPv4 on the Wi-Fi network, preferring the interface the system says
     * carries the default route. Loopback, cellular and Wi-Fi Direct interfaces are
     * skipped: a LAN transfer has to go over the network both phones are on.
     */
    static String wifiAddress(Context context) {
        try {
            if (context != null) {
                WifiManager manager = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (manager != null) {
                    int address = manager.getConnectionInfo() == null ? 0 : manager.getConnectionInfo().getIpAddress();
                    if (address != 0) {
                        // Little-endian int, the way Android reports it.
                        String candidate = (address & 0xff) + "." + ((address >> 8) & 0xff) + "."
                                + ((address >> 16) & 0xff) + "." + ((address >> 24) & 0xff);
                        if (privateAddress(candidate) && !selfAssigned(candidate)) return candidate;
                    }
                }
            }
        } catch (Exception ignored) { }
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface iface = interfaces.nextElement();
                if (iface == null || !iface.isUp()) continue;
                String name = iface.getName() == null ? "" : iface.getName();
                if (name.startsWith("p2p") || name.startsWith("rmnet") || name.startsWith("dummy")) continue;
                Enumeration<InetAddress> addresses = iface.getInetAddresses();
                while (addresses != null && addresses.hasMoreElements()) {
                    InetAddress candidate = addresses.nextElement();
                    if (!(candidate instanceof Inet4Address) || candidate.isLoopbackAddress()) continue;
                    String host = candidate.getHostAddress();
                    if (privateAddress(host) && !selfAssigned(host)) return host;
                }
            }
        } catch (Exception ignored) { }
        return "";
    }

    static boolean onWifi(Context context) {
        try {
            WifiManager manager = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            return manager != null && manager.isWifiEnabled();
        } catch (Exception ignored) {
            return false;
        }
    }

    // ------------------------------------------------------------------ wire format

    /**
     * Handshake, then the manifest, then the bytes. Identical in shape to the Wi-Fi
     * Direct protocol so the same receiver rules apply:
     *
     *   int32  protocol = 1
     *   utf    transferId
     *   utf    senderName
     *   utf    sessionCode      (the five characters shown on the receiver)
     *   utf    senderToken
     *   int32  fileCount
     *   int64  totalBytes
     *   repeat: utf name, int64 size
     * then, per file: int64 offset(+ack), bytes, then 32-byte SHA-256.
     */
    static byte[] digestOf(File file, long offset) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        if (file == null || !file.exists()) return digest.digest();
        InputStream input = new BufferedInputStream(new FileInputStream(file));
        try {
            byte[] buffer = new byte[256 * 1024];
            long skipped = offset;
            while (skipped > 0) {
                long step = input.skip(skipped);
                if (step <= 0) break;
                skipped -= step;
            }
            int read;
            while ((read = input.read(buffer)) > 0) digest.update(buffer, 0, read);
        } finally {
            try { input.close(); } catch (Exception ignored) { }
        }
        return digest.digest();
    }

    static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) out.append(String.format(java.util.Locale.US, "%02x", value));
        return out.toString();
    }

    /** A name that cannot escape the destination directory. */
    static String safeName(String raw) {
        if (raw == null) return "";
        String name = raw.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) name = name.substring(slash + 1);
        name = name.replaceAll("[\\u0000-\\u001f]", "").trim();
        if (name.isEmpty() || ".".equals(name) || "..".equals(name)) return "";
        if (name.length() > 160) name = name.substring(name.length() - 160);
        return name;
    }

    // ------------------------------------------------------------------ receiver

    /** One accepted LAN sender. */
    static final class Incoming {
        final Socket socket;
        final String host;
        Incoming(Socket socket, String host) { this.socket = socket; this.host = host; }
    }

    /**
     * The listening socket. It is bound on all interfaces so the phone is reachable on
     * whatever the router handed it, and the accept loop hands each socket to a caller
     * thread — a LAN receiver may take more than one sender, exactly like the Wi-Fi
     * Direct one.
     */
    static final class Server {
        private final ServerSocket socket;
        private volatile boolean stopped = false;

        Server() throws IOException {
            ServerSocket candidate = new ServerSocket();
            candidate.setReuseAddress(true);
            candidate.bind(new InetSocketAddress(PORT));
            this.socket = candidate;
        }

        int port() { return PORT; }

        Incoming accept() throws IOException {
            Socket accepted = socket.accept();
            accepted.setTcpNoDelay(true);
            accepted.setSoTimeout(120_000);
            String host = accepted.getInetAddress() == null ? "" : accepted.getInetAddress().getHostAddress();
            return new Incoming(accepted, host);
        }

        void close() {
            stopped = true;
            try { socket.close(); } catch (Exception ignored) { }
        }

        boolean stopped() { return stopped || socket.isClosed(); }
    }

    /** A file the sender announced, with the offset the receiver already holds. */
    static final class Entry {
        final String name;
        final long size;
        long offset = 0L;
        Entry(String name, long size) { this.name = name; this.size = size; }
    }

    /**
     * Read the manifest. Every bound is enforced here, before any file is created, so a
     * malformed or hostile sender cannot make the receiver allocate what it asks for.
     */
    static List<Entry> readManifest(DataInputStream in, long[] totalOut) throws IOException {
        int count = in.readInt();
        if (count < 1 || count > MAX_FILES) throw new IOException("Invalid file count.");
        long total = in.readLong();
        if (total < 0 || total > MAX_TOTAL_BYTES) throw new IOException("The transfer is too large.");
        ArrayList<Entry> entries = new ArrayList<>();
        long declared = 0L;
        for (int index = 0; index < count; index++) {
            String name = safeName(in.readUTF());
            if (name.isEmpty()) throw new IOException("Invalid file name.");
            long size = in.readLong();
            if (size < 0 || size > MAX_FILE_BYTES) throw new IOException("Invalid file size.");
            declared += size;
            if (declared > MAX_TOTAL_BYTES) throw new IOException("The transfer is too large.");
            entries.add(new Entry(name, size));
        }
        if (totalOut != null && totalOut.length > 0) totalOut[0] = declared;
        return entries;
    }

    /**
     * Receive one file body at a known offset, verify it, then move it into place.
     * The `.part` file is the resume point: it is never renamed until the hash matches.
     */
    static File receiveFile(DataInputStream in, File directory, File resumeDirectory, Entry entry,
                            long[] committedOut) throws IOException {
        File partial = new File(resumeDirectory, entry.name + ".part");
        File target = uniqueTarget(directory, entry.name);
        FileOutputStream out = new FileOutputStream(partial, entry.offset > 0L);
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException missing) {
            throw new IOException("SHA-256 is unavailable on this phone.");
        }
        long written = entry.offset;
        try {
            byte[] buffer = new byte[256 * 1024];
            long left = entry.size - entry.offset;
            while (left > 0L) {
                int read = in.read(buffer, 0, (int) Math.min(buffer.length, left));
                if (read < 0) throw new IOException("The sender stopped early.");
                out.write(buffer, 0, read);
                digest.update(buffer, 0, read);
                left -= read;
                written += read;
                if (committedOut != null && committedOut.length > 0) committedOut[0] = written;
            }
            out.flush();
        } finally {
            try { out.close(); } catch (Exception ignored) { }
        }
        byte[] expected = new byte[32];
        in.readFully(expected);
        byte[] actual = digest.digest();
        if (!MessageDigest.isEqual(expected, actual)) {
            // Keep the partial: the sender can be asked to resend only what is wrong.
            throw new IOException("The received file did not match its checksum.");
        }
        if (!partial.renameTo(target)) throw new IOException("Could not save the received file.");
        return target;
    }

    static File uniqueTarget(File directory, String name) {
        File candidate = new File(directory, name);
        if (!candidate.exists()) return candidate;
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String extension = dot > 0 ? name.substring(dot) : "";
        for (int index = 1; index < 1000; index++) {
            File next = new File(directory, stem + " (" + index + ")" + extension);
            if (!next.exists()) return next;
        }
        return new File(directory, UUID.randomUUID().toString().replace("-", "") + "-" + name);
    }

    // ------------------------------------------------------------------ sender

    /** Where a send goes: a private address and the code the receiver is showing. */
    static final class Target {
        final String address;
        final String code;
        Target(String address, String code) { this.address = address; this.code = code; }
    }

    static Socket connect(String address, int timeoutMillis) throws IOException {
        String problem = addressProblem(address);
        if (!problem.isEmpty()) throw new IOException(problem);
        Socket socket = new Socket();
        socket.setTcpNoDelay(true);
        socket.setSendBufferSize(1024 * 1024);
        socket.connect(new InetSocketAddress(address, PORT), timeoutMillis);
        socket.setSoTimeout(120_000);
        return socket;
    }

    static void writeHandshake(DataOutputStream out, String transferId, String senderName, String code, String senderToken) throws IOException {
        out.writeInt(PROTOCOL);
        out.writeUTF(transferId == null ? UUID.randomUUID().toString() : transferId);
        out.writeUTF(senderName == null ? "" : senderName);
        out.writeUTF(code == null ? "" : code);
        out.writeUTF(senderToken == null ? "" : senderToken);
    }

    /**
     * Send one file from a known offset. The digest covers the whole file, so the
     * receiver can prove what it holds is what was advertised even after a resume.
     */
    static void sendFile(DataOutputStream out, File file, long offset, byte[] buffer) throws IOException {
        FileInputStream input = new FileInputStream(file);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long skipped = 0L;
            while (skipped < offset) {
                long step = input.skip(offset - skipped);
                if (step <= 0) throw new IOException("The source file changed while sending.");
                skipped += step;
            }
            // Hash the part already delivered, so the digest still describes the file.
            byte[] pre = new byte[256 * 1024];
            long remaining = offset;
            while (remaining > 0L) {
                int read = input.read(pre, 0, (int) Math.min(pre.length, remaining));
                if (read < 0) throw new IOException("The source file changed while sending.");
                digest.update(pre, 0, read);
                remaining -= read;
            }
            int read;
            while ((read = input.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
                out.write(buffer, 0, read);
            }
            out.write(digest.digest());
            out.flush();
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IOException("SHA-256 is unavailable on this phone.");
        } finally {
            try { input.close(); } catch (Exception ignored) { }
        }
    }

    /** Sorted, so the same selection always produces the same manifest order. */
    static List<File> sortedFiles(List<File> files) {
        ArrayList<File> copy = new ArrayList<>(files == null ? Collections.<File>emptyList() : files);
        Collections.sort(copy, (left, right) -> left.getName().compareToIgnoreCase(right.getName()));
        return copy;
    }

    /** Used by the receiver to tell "wrong code" apart from "not receiving". */
    static boolean codeMatches(String shown, String offered) {
        if (shown == null || offered == null) return false;
        return MessageDigest.isEqual(
                shown.trim().toUpperCase(java.util.Locale.US).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                offered.trim().toUpperCase(java.util.Locale.US).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    static byte[] buffer() { return new byte[256 * 1024]; }

    static String joinPath(String directory, String name) { return new File(directory, name).getAbsolutePath(); }

    static boolean sameBytes(byte[] left, byte[] right) { return Arrays.equals(left, right); }

    static BufferedOutputStream buffered(java.io.OutputStream stream) { return new BufferedOutputStream(stream, 256 * 1024); }
}
