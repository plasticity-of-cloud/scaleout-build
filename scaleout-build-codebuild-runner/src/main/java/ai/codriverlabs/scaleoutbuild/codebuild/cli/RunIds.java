/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.cli;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;

/** Generates ULID-shaped run identifiers without adding a dependency. */
final class RunIds {

    private static final char[] CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();

    private RunIds() {
    }

    static String newRunId() {
        long timestamp = System.currentTimeMillis() & 0xFFFFFFFFFFFFL;
        byte[] randomness = new byte[10];
        RANDOM.nextBytes(randomness);

        char[] encoded = new char[26];
        for (int i = 9; i >= 0; i--) {
            encoded[i] = CROCKFORD[(int) (timestamp & 31)];
            timestamp >>>= 5;
        }
        encode(randomness, encoded, 10);
        return new String(encoded);
    }

    /**
     * Derives a stable run ID from a caller-provided idempotency key so a retry reuses the same
     * S3 keys and Step Functions execution name.
     */
    static String fromIdempotencyKey(String idempotencyKey) {
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
        byte[] hash = digest.digest(idempotencyKey.getBytes(StandardCharsets.UTF_8));
        byte[] first128Bits = new byte[16];
        System.arraycopy(hash, 0, first128Bits, 0, first128Bits.length);
        char[] encoded = new char[26];
        encode(first128Bits, encoded, 0);
        return new String(encoded);
    }

    static boolean validExecutionName(String value) {
        if (value == null || value.isEmpty() || value.length() > 80) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean allowed = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '-' || c == '_';
            if (!allowed) {
                return false;
            }
        }
        return true;
    }

    private static void encode(byte[] input, char[] output, int offset) {
        int buffer = 0;
        int bits = 0;
        int index = offset;
        for (byte value : input) {
            buffer = (buffer << 8) | (value & 0xff);
            bits += 8;
            while (bits >= 5) {
                bits -= 5;
                output[index++] = CROCKFORD[(buffer >>> bits) & 31];
            }
        }
        if (bits > 0 && index < output.length) {
            output[index] = CROCKFORD[(buffer << (5 - bits)) & 31];
        }
    }
}