/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.worker;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Masks resolved secret values in worker output.
 *
 * <p>Masking is exact-value and deliberately best-effort, matching the design's documented limits:
 * values shorter than four characters are not masked (replacing them would destroy otherwise useful
 * output) and values transformed by the build cannot be recognised. The masking output stream keeps
 * a tail of {@code longestSecret - 1} characters so a secret split across two writes is still
 * replaced.
 */
public final class SecretMasker {

    /** Values shorter than this are not masked, matching CodeBuild's practical limit. */
    static final int MIN_MASK_LENGTH = 4;

    private final Set<String> secrets = new LinkedHashSet<>();

    /** Adds a secret value. Empty/short values are ignored. */
    public synchronized void addSecret(String value) {
        if (value != null && value.length() >= MIN_MASK_LENGTH) {
            secrets.add(value);
        }
    }

    /** Masks values of well-known credential variables from the worker environment. */
    public void addCredentialEnvironment() {
        List<String> knownKeys = List.of(
                "AWS_ACCESS_KEY_ID",
                "AWS_SECRET_ACCESS_KEY",
                "AWS_SESSION_TOKEN",
                "AWS_SECURITY_TOKEN",
                "AWS_WEB_IDENTITY_TOKEN",
                "CODEBUILD_GIT_USER",
                "CODEBUILD_GIT_PASSWORD");
        for (String key : knownKeys) {
            addSecret(System.getenv(key));
        }
        for (java.util.Map.Entry<String, String> entry : System.getenv().entrySet()) {
            String key = entry.getKey().toUpperCase(java.util.Locale.ROOT);
            if (key.contains("SECRET") || key.contains("PASSWORD") || key.contains("TOKEN")
                    || key.contains("PRIVATE_KEY") || key.contains("CREDENTIAL")) {
                addSecret(entry.getValue());
            }
        }
    }

    public synchronized String mask(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = text;
        for (String secret : sortedSecrets()) {
            if (result.contains(secret)) {
                result = result.replace(secret, "***");
            }
        }
        return result;
    }

    private synchronized int maxSecretLength() {
        int max = 0;
        for (String secret : secrets) {
            max = Math.max(max, secret.length());
        }
        return max;
    }

    private synchronized List<String> sortedSecrets() {
        List<String> copy = new ArrayList<>(secrets);
        copy.sort(Comparator.comparingInt(String::length).reversed());
        return copy;
    }

    /** Wraps a stream so every byte sequence written through it is masked. */
    public static PrintStream maskingPrintStream(OutputStream delegate, SecretMasker masker) {
        return new PrintStream(new MaskingOutputStream(delegate, masker), true,
                StandardCharsets.UTF_8);
    }

    /** Streaming masker that does not require line boundaries. */
    static final class MaskingOutputStream extends OutputStream {
        private final OutputStream delegate;
        private final SecretMasker masker;
        private final StringBuilder pending = new StringBuilder();

        MaskingOutputStream(OutputStream delegate, SecretMasker masker) {
            this.delegate = delegate;
            this.masker = masker;
        }

        @Override
        public synchronized void write(int value) throws IOException {
            pending.append(new String(new byte[] {(byte) value}, StandardCharsets.UTF_8));
            emitSafe();
        }

        @Override
        public synchronized void write(byte[] buffer, int offset, int length) throws IOException {
            pending.append(new String(buffer, offset, length, StandardCharsets.UTF_8));
            emitSafe();
        }

        @Override
        public synchronized void flush() throws IOException {
            emitCompleteMatches();
            // Do not hold ordinary log output back: only retain a suffix that could still become
            // a secret once the next write arrives.
            int keep = masker.secretPrefixSuffixLength(pending.toString());
            if (pending.length() > keep) {
                int emitLength = pending.length() - keep;
                writeOut(pending.substring(0, emitLength));
                pending.delete(0, emitLength);
            }
            delegate.flush();
        }

        @Override
        public synchronized void close() throws IOException {
            emitCompleteMatches();
            // At end of input a partial secret can never be completed, so mask it rather than
            // leaking a prefix of a configured value.
            String rest = pending.toString();
            int partial = masker.secretPrefixSuffixLength(rest);
            if (partial > 0) {
                writeOut(rest.substring(0, rest.length() - partial));
                writeOut("***");
            } else {
                writeOut(rest);
            }
            pending.setLength(0);
            delegate.close();
        }

        private void emitCompleteMatches() throws IOException {
            while (true) {
                Match match = masker.earliestMatch(pending.toString());
                if (match == null) {
                    return;
                }
                writeOut(pending.substring(0, match.start));
                writeOut("***");
                pending.delete(0, match.start + match.length);
            }
        }

        private void emitSafe() throws IOException {
            int max = masker.maxSecretLength();
            if (max == 0) {
                writeOut(pending.toString());
                pending.setLength(0);
                return;
            }
            emitCompleteMatches();
            // Keep enough tail that a secret straddling two writes is not emitted in pieces.
            int keep = max - 1;
            if (pending.length() > keep) {
                int emitLength = pending.length() - keep;
                writeOut(pending.substring(0, emitLength));
                pending.delete(0, emitLength);
            }
        }

        private void writeOut(String text) throws IOException {
            if (!text.isEmpty()) {
                delegate.write(text.getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    /** Finds the earliest occurrence of any registered secret. */
    synchronized Match earliestMatch(String text) {
        Match best = null;
        for (String secret : secrets) {
            int index = text.indexOf(secret);
            if (index >= 0 && (best == null || index < best.start
                    || (index == best.start && secret.length() > best.length))) {
                best = new Match(index, secret.length());
            }
        }
        return best;
    }

    record Match(int start, int length) {
    }

    /**
     * Returns the length of the longest suffix of {@code text} that is a proper prefix of a
     * registered secret. Such a suffix must stay buffered across a flush so a secret split over
     * two writes is not partially emitted.
     */
    synchronized int secretPrefixSuffixLength(String text) {
        int max = maxSecretLength();
        int limit = Math.min(Math.max(0, max - 1), text.length());
        for (int length = limit; length > 0; length--) {
            String suffix = text.substring(text.length() - length);
            for (String secret : secrets) {
                if (secret.length() > length && secret.startsWith(suffix)) {
                    return length;
                }
            }
        }
        return 0;
    }

    /** Convenience for tests/tools that need the raw masked value. */
    public static String maskValue(SecretMasker masker, String value) {
        return masker == null ? value : masker.mask(value);
    }
}