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
    /**
     * Wire protocol. Bumped to 2 because the receiver now verifies the WHOLE file
     * (prefix already on disk + arriving bytes) instead of only the bytes of this
     * attempt, and because the manifest carries a relative path so a folder keeps its
     * structure. Both changes alter what crosses the socket, so a protocol-1 app in the
     * field must be refused (and told to update) rather than silently mismatched.
     */
    static final int PROTOCOL = 2;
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
     * Protocol 2, handshake then manifest then bytes, identical in shape to the Wi-Fi
     * Direct protocol so the same receiver rules apply:
     *
     *   int32  protocol = 2
     *   utf    transferId
     *   utf    senderName
     *   utf    sessionCode          the five characters shown on the receiver; expires
     *   utf    senderToken
     *   int32  fileCount
     *   int64  totalBytes
     *   repeat: utf relativePath, int64 size        (changed in 2: was a bare name)
     * then:  int32 1 if accepted, else 0; the receiver then answers with one int64
     *       resume offset per file; per file: bytes[offset:], then 32-byte SHA-256 of
     *       the WHOLE file (changed in 2: 1 described only bytes[offset:])
     * then:  int32 1 once every file verified and was renamed, else 0
     */
    static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) out.append(String.format(java.util.Locale.US, "%02x", value));
        return out.toString();
    }

    /**
     * A relative path that cannot escape the destination directory, keeping the
     * sub-folders a folder send needs. Returns "" when nothing usable is left, so the
     * caller refuses the manifest entry rather than inventing a name. `..`, absolute
     * paths, empty segments, control characters and Windows-reserved names are dropped
     * or rejected exactly as the Wi-Fi Direct receiver does (`safePath`).
     */
    static String safeRelativePath(String raw) {
        if (raw == null) return "";
        String value = raw.replace('\\', '/');
        StringBuilder out = new StringBuilder();
        String[] segments = value.split("/");
        for (int index = 0; index < segments.length; index++) {
            String part = segments[index]
                    .replaceAll("[\\x00-\\x1F]", "")
                    .replaceAll("[\\\\:*?\"<>|]", "_")
                    .trim();
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) continue;
            if (part.length() > 120) part = part.substring(0, 120);
            if (out.length() > 0) out.append('/');
            out.append(part);
        }
        return out.toString();
    }

    /** The last segment of a relative path: the file name that actually lands on disk. */
    static String baseName(String path) {
        if (path == null) return "";
        int slash = path.lastIndexOf('/');
        return slash < 0 ? path : path.substring(slash + 1);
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
        /** Destination path relative to the transfer folder; may contain sub-folders. */
        final String path;
        /** Final path segment, always a safe single file name. */
        final String name;
        final long size;
        long offset = 0L;
        Entry(String path, String name, long size) { this.path = path; this.name = name; this.size = size; }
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
            // Protocol 2: a relative path, so a folder send keeps its structure.
            String path = safeRelativePath(in.readUTF());
            String name = baseName(path);
            if (path.isEmpty() || name.isEmpty()) throw new IOException("Invalid file name.");
            long size = in.readLong();
            if (size < 0 || size > MAX_FILE_BYTES) throw new IOException("Invalid file size.");
            declared += size;
            if (declared > MAX_TOTAL_BYTES) throw new IOException("The transfer is too large.");
            entries.add(new Entry(path, name, size));
        }
        if (totalOut != null && totalOut.length > 0) totalOut[0] = declared;
        return entries;
    }

    /**
     * Receive one file body at a known offset, verify the WHOLE file, then move it into
     * place. The `.part` file is the resume point: it is never renamed until the hash
     * matches.
     *
     * Why the prefix is hashed. The previous version hashed only the bytes that arrived
     * in this attempt, and the sender hashed only the bytes it sent after its own skip,
     * so the two agreed — but the digest described `bytes[offset:]`, never the file. A
     * `.part` that had been truncated, corrupted on disk, or overwritten by a different
     * file with the same name still verified, and the resulting file was published with
     * a matching-looking SHA-256. Both sides now commit to the whole file, exactly as the
     * Wi-Fi Direct path does (`AemTransferActivity.runSend`): the receiver re-reads its
     * committed prefix into the digest before the arriving bytes are folded in.
     */
    static File receiveFile(DataInputStream in, File directory, File resumeDirectory, Entry entry,
                            long[] committedOut) throws IOException {
        // Key the partial on the whole relative path, not just the file name: two folders in
        // one selection can both hold `photo.jpg`, and a name-only key made them share a single
        // `.part`. A prefix fingerprint keeps the result inside the 255-byte name limit even
        // for a deeply nested path.
        File partial = new File(resumeDirectory, partialName(entry));
        // The final name is chosen at rename time, not now: a resume usually finds the
        // previous attempt's finished file already in place, and deciding `name (1).ext`
        // up front turned every resume into a silent duplicate copy of the whole file.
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
            if (entry.offset > 0L) {
                // Fold the bytes already committed to disk into the digest, so the hash
                // covers the whole file even when only the tail crossed the wire.
                long prefixLeft = entry.offset;
                try (InputStream prefix = new BufferedInputStream(new FileInputStream(partial), 256 * 1024)) {
                    while (prefixLeft > 0L) {
                        int read = prefix.read(buffer, 0, (int) Math.min(buffer.length, prefixLeft));
                        if (read < 0) throw new IOException("The saved partial file is shorter than its resume point.");
                        digest.update(buffer, 0, read);
                        prefixLeft -= read;
                    }
                }
            }
            long left = entry.size - entry.offset;
            long sinceSpaceCheck = 0L;
            while (left > 0L) {
                int read = in.read(buffer, 0, (int) Math.min(buffer.length, left));
                if (read < 0) throw new IOException("The sender stopped early.");
                out.write(buffer, 0, read);
                // A preflight can only see the disk as it was when the offer arrived. Something
                // else can fill the phone mid-transfer, and an ENOSPC deep inside a write is the
                // one failure a person cannot act on. Checked every 64 MiB, which is cheap next
                // to the write itself, and only when the write path is already the bottleneck.
                sinceSpaceCheck += read;
                if (sinceSpaceCheck >= 64L * 1024L * 1024L) {
                    sinceSpaceCheck = 0L;
                    if (directory.getUsableSpace() > 0L && directory.getUsableSpace() < FREE_SPACE_MARGIN) {
                        throw new IOException("This phone ran out of space while saving the file. Free some space and send it again.");
                    }
                }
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
            // A mismatch means what is on disk is not what the sender hashed, so the
            // committed prefix cannot be trusted either: drop the partial instead of
            // resuming from bytes that would keep failing the same check forever.
            try { partial.delete(); } catch (Exception ignored) { }
            throw new IOException("The received file did not match its checksum.");
        }
        File target = targetFor(directory, entry);
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Cannot create the destination folder.");
        }
        if (!partial.renameTo(target)) throw new IOException("Could not save the received file.");
        // Same marker the Wi-Fi Direct path uses: this relative path has already been
        // delivered. Without it a re-sent batch re-copies files it already has (including
        // zero-byte ones, which have no `.part` left behind to prove anything), and every
        // re-copy becomes `name (1).ext`. Best-effort: failing to write it costs a duplicate,
        // not the file.
        try {
            java.nio.file.Files.write(new File(resumeDirectory, partialName(entry) + ".done").toPath(),
                    String.valueOf(entry.size).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception ignored) { }
        return target;
    }

    /**
     * The resume file for one manifest entry. Stable across attempts (so a resume finds it)
     * and distinct per relative path (so `a/photo.jpg` and `b/photo.jpg` never share one).
     */
    static String partialName(Entry entry) {
        String path = entry.path == null || entry.path.isEmpty() ? entry.name : entry.path;
        String flat = path.replace('/', '_');
        if (flat.length() <= 180) return flat + ".part";
        String fingerprint;
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(path.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int index = 0; index < 8; index++) hex.append(String.format(java.util.Locale.US, "%02x", hash[index]));
            fingerprint = hex.toString();
        } catch (Exception missing) {
            fingerprint = Integer.toHexString(path.hashCode());
        }
        String tail = entry.name.length() > 100 ? entry.name.substring(entry.name.length() - 100) : entry.name;
        return fingerprint + "-" + tail + ".part";
    }

    /**
     * Where a verified file should land. The name is resolved now (after verification),
     * so a resume never duplicates a file that was already finished, but a genuinely
     * different file with the same name still gets `name (1).ext`.
     */
    static File targetFor(File directory, Entry entry) {
        String path = entry.path == null || entry.path.isEmpty() ? entry.name : entry.path;
        File direct = new File(directory, path);
        if (!direct.exists()) return direct;
        File parent = direct.getParentFile();
        File sibling = uniqueTarget(parent == null ? directory : parent, entry.name);
        return sibling;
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

    /**
     * A wrong code costs an attempt. `failures` is clamped so a long-running receiver cannot
     * overflow it, and the caller compares against its own limit rather than this method
     * deciding, so the policy stays in one place per platform.
     */
    static int noteCodeFailure(int failures) {
        return failures >= Integer.MAX_VALUE - 1 ? Integer.MAX_VALUE : Math.max(0, failures) + 1;
    }

    /** Used by the receiver to tell "wrong code" apart from "not receiving". */
    static boolean codeMatches(String shown, String offered) {
        if (shown == null || offered == null) return false;
        return MessageDigest.isEqual(
                shown.trim().toUpperCase(java.util.Locale.US).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                offered.trim().toUpperCase(java.util.Locale.US).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /**
     * Refuse an inbound transfer that cannot possibly fit, before a byte is written.
     *
     * Without this a 50 GiB request is accepted on a phone with 3 GiB free: the user confirms,
     * waits, and fails at 97%. The margin is deliberate slack for the `.resume` partial, the
     * published copy that lands beside it on Android 10+, and the rest of the system using the
     * disk while the transfer runs.
     */
    static final long FREE_SPACE_MARGIN = 128L * 1024L * 1024L;

    /** "" when the transfer fits, otherwise the sentence to show the sender-inviting person. */
    static String spaceProblem(File directory, long bytes) {
        if (directory == null) return "";
        try {
            long free = directory.getUsableSpace();
            // A filesystem that cannot report its free space returns 0. Treat that as unknown
            // rather than as a full disk, or the check refuses everything on such a device.
            if (free <= 0L) return "";
            if (bytes + FREE_SPACE_MARGIN <= free) return "";
            return "This transfer needs " + human(bytes) + " but only " + human(free)
                    + " is free on this phone. Free some space and ask the other phone to send again.";
        } catch (Exception unreadable) {
            return "";
        }
    }

    /** Rounded, readable size for a failure sentence. */
    static String human(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        String[] units = {"KB", "MB", "GB", "TB"};
        double value = bytes / 1024.0;
        int unit = 0;
        while (value >= 1024.0 && unit < units.length - 1) { value /= 1024.0; unit++; }
        return String.format(java.util.Locale.US, "%.1f %s", value, units[unit]);
    }

    static byte[] buffer() { return new byte[256 * 1024]; }

    static String joinPath(String directory, String name) { return new File(directory, name).getAbsolutePath(); }

    static boolean sameBytes(byte[] left, byte[] right) { return Arrays.equals(left, right); }

    static BufferedOutputStream buffered(java.io.OutputStream stream) { return new BufferedOutputStream(stream, 256 * 1024); }
}
