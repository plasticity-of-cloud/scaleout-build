/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.worker;

/** S3 key/path-segment sanitisation for caller-influenced identifiers. */
public final class S3Keys {

    private S3Keys() {
    }

    public static String safeSegment(String value) {
        if (value == null || value.isBlank()) {
            return "_";
        }
        StringBuilder safe = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            safe.append(Character.isLetterOrDigit(c) || c == '.' || c == '_' || c == '-'
                    ? c : '_');
        }
        String result = safe.toString();
        if (result.equals(".") || result.equals("..") || result.isEmpty()) {
            return "_";
        }
        return result;
    }

    public static String safeReportGroup(String value) {
        if (value == null || value.isBlank()) {
            return "default";
        }
        StringBuilder safe = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            safe.append(Character.isLetterOrDigit(c) || c == '.' || c == '_' || c == '-' || c == ':'
                    ? c : '_');
        }
        String result = safe.toString();
        if (result.equals(".") || result.equals("..") || result.isEmpty()) {
            return "default";
        }
        return result;
    }

    public static String join(String prefix, String relative) {
        if (prefix == null || prefix.isBlank()) {
            return relative;
        }
        return prefix.endsWith("/") ? prefix + relative : prefix + "/" + relative;
    }

    /** Removes a trailing slash, if any. */
    public static String stripTrailingSlash(String value) {
        if (value == null) {
            return null;
        }
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }
}