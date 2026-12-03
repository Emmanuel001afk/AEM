package com.aem.store;

/**
 * The connect code a receiving phone shows, and the sender reads back.
 *
 * Format: {@code aem1:<address>:<port>:<sessionToken>:<device name>}
 *
 * Why this exists: discovery is the most fragile part of a Wi-Fi Direct transfer
 * and it is the part AEM cannot control. Every commercial nearby-transfer app has a
 * way to connect without it (a QR code, a typed address, a hotspot); before this,
 * a phone whose DNS-SD never delivered the receiver record simply could not be
 * reached. The code carries the receiver's *live* session token, which it only
 * advertises while Receive is on, so a code grants nothing that being on the same
 * link does not already grant, and it stops working the moment receiving stops.
 *
 * The parser is deliberately strict: a half-typed or foreign code must produce
 * "that code is not valid", never a dial to an address nobody chose. Mirrors
 * `src/domain/manualConnect.ts`, which is what the tests cover.
 */
final class ManualCode {
    static final String PREFIX = "aem1";

    final String address;
    final int port;
    final String token;
    final String name;

    private ManualCode(String address, int port, String token, String name) {
        this.address = address;
        this.port = port;
        this.token = token;
        this.name = name;
    }

    static ManualCode parse(String raw) {
        if (raw == null) return null;
        String text = raw.trim();
        if (text.isEmpty()) return null;
        // Tolerate share-sheet or scanner prefixes ("AEM transfer code: aem1:…").
        int start = text.indexOf(PREFIX + ":");
        if (start > 0) text = text.substring(start);
        String[] parts = text.split(":", 5);
        if (parts.length < 4 || !PREFIX.equals(parts[0])) return null;
        String address = parts[1] == null ? "" : parts[1].trim();
        if (!validAddress(address)) return null;
        int port;
        try { port = Integer.parseInt(parts[2] == null ? "" : parts[2].trim()); }
        catch (Exception error) { return null; }
        if (port < 1024 || port > 65535) return null;
        String token = parts[3] == null ? "" : parts[3].trim();
        if (!token.matches("[A-Za-z0-9_-]{16,128}")) return null;
        String name = parts.length > 4 && parts[4] != null ? parts[4].trim() : "";
        if (name.isEmpty()) name = "Nearby phone";
        return new ManualCode(address, port, token, name);
    }

    static boolean validAddress(String value) {
        if (value == null) return false;
        String[] parts = value.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) return false;
            for (int index = 0; index < part.length(); index++) {
                if (!Character.isDigit(part.charAt(index))) return false;
            }
            int octet;
            try { octet = Integer.parseInt(part); } catch (Exception error) { return false; }
            if (octet > 255) return false;
        }
        // Never dial the unspecified or limited-broadcast address.
        return !"0.0.0.0".equals(value) && !"255.255.255.255".equals(value);
    }
}
