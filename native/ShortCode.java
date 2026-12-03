package com.aem.store;

/**
 * The five-character connect code a receiving phone shows.
 *
 * Why a short code replaced the long {@code aem1:address:port:token:name} line: the
 * long code was too long to read out or type, and it carried three things a sender
 * does not need. The port is constant, the name arrives in the handshake, and the long
 * token protects a port that only members of the Wi-Fi Direct group can reach. What a
 * short code has to do is prove the sender dialled the phone the person meant, and five
 * characters from a 32-symbol alphabet do that.
 *
 * The alphabet is Crockford base32 minus I, L, O and U, so nothing in a code looks like
 * a digit. Reading one back is forgiving: O becomes 0, I and L become 1, U becomes V,
 * and spaces or dashes are ignored.
 *
 * Mirrors `src/domain/transferLink.ts`, which is what the tests cover.
 */
final class ShortCode {
    static final int LENGTH = 5;
    static final String ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    /** Codes a person would read as "something went wrong". */
    private static final String[] RESERVED = {"00000", "11111", "12345", "ABCDE", "AAAAA", "99999"};

    private ShortCode() { }

    static String normalise(String raw) {
        if (raw == null) return "";
        String upper = raw.toUpperCase(java.util.Locale.US);
        StringBuilder out = new StringBuilder(upper.length());
        for (int index = 0; index < upper.length(); index++) {
            char character = upper.charAt(index);
            if (character == ' ' || character == '-' || character == '\t') continue;
            if (character == 'O') character = '0';
            else if (character == 'I' || character == 'L') character = '1';
            else if (character == 'U') character = 'V';
            out.append(character);
        }
        return out.toString();
    }

    static boolean valid(String raw) {
        String code = normalise(raw);
        if (code.length() != LENGTH) return false;
        for (int index = 0; index < code.length(); index++) {
            if (ALPHABET.indexOf(code.charAt(index)) < 0) return false;
        }
        for (String reserved : RESERVED) if (reserved.equals(code)) return false;
        return true;
    }

    /** "K7M2Q" -> "K7 M2 Q", the way it is printed and read aloud. */
    static String format(String raw) {
        String code = normalise(raw);
        if (code.length() != LENGTH) return code;
        return code.substring(0, 2) + " " + code.substring(2, 4) + " " + code.substring(4);
    }

    /** A new code every time the receiver arms, so an old one cannot be replayed. */
    static String generate() {
        java.security.SecureRandom random = new java.security.SecureRandom();
        StringBuilder out = new StringBuilder(LENGTH);
        while (out.length() < LENGTH) {
            char character = ALPHABET.charAt(random.nextInt(ALPHABET.length()));
            out.append(character);
        }
        String code = out.toString();
        // generate() must never return a reserved code.
        return valid(code) ? code : generate();
    }
}
