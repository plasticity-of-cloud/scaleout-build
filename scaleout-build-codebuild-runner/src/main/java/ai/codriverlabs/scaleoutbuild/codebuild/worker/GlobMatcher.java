/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.worker;

import java.util.regex.Pattern;

/**
 * Minimal buildspec glob matcher.
 *
 * <p>Supported forms are the ones CodeBuild documents for artifact/report file selection:
 * {@code *} within one path segment, {@code **} across segments, {@code ?} for one character, and
 * character classes. Paths are always matched with {@code /} separators.
 */
public final class GlobMatcher {

    private final Pattern pattern;

    private GlobMatcher(Pattern pattern) {
        this.pattern = pattern;
    }

    public static GlobMatcher compile(String glob) {
        return new GlobMatcher(Pattern.compile(toRegex(glob)));
    }

    public boolean matches(String path) {
        return pattern.matcher(path).matches();
    }

    static String toRegex(String glob) {
        StringBuilder regex = new StringBuilder("^");
        int i = 0;
        while (i < glob.length()) {
            char c = glob.charAt(i);
            switch (c) {
                case '*' -> {
                    int starStart = i;
                    while (i < glob.length() && glob.charAt(i) == '*') {
                        i++;
                    }
                    boolean doubleStar = i - starStart >= 2;
                    if (doubleStar) {
                        if (i < glob.length() && glob.charAt(i) == '/') {
                            // "**/" also matches zero directories.
                            regex.append("(?:[^/]+/)*");
                            i++;
                        } else {
                            regex.append(".*");
                        }
                    } else {
                        regex.append("[^/]*");
                    }
                }
                case '?' -> {
                    regex.append("[^/]");
                    i++;
                }
                case '[' -> {
                    int end = findClassEnd(glob, i);
                    if (end < 0) {
                        regex.append("\\[");
                        i++;
                    } else {
                        String content = glob.substring(i + 1, end);
                        if (content.startsWith("!")) {
                            content = "^" + content.substring(1);
                        }
                        regex.append('[').append(content.replace("\\", "\\\\")).append(']');
                        i = end + 1;
                    }
                }
                case '\\' -> {
                    if (i + 1 < glob.length()) {
                        regex.append(Pattern.quote(String.valueOf(glob.charAt(i + 1))));
                        i += 2;
                    } else {
                        regex.append("\\\\");
                        i++;
                    }
                }
                default -> {
                    if ("\\.^$|+(){}".indexOf(c) >= 0) {
                        regex.append('\\');
                    }
                    regex.append(c);
                    i++;
                }
            }
        }
        return regex.append('$').toString();
    }

    private static int findClassEnd(String glob, int start) {
        for (int i = start + 1; i < glob.length(); i++) {
            if (glob.charAt(i) == ']') {
                return i;
            }
        }
        return -1;
    }
}