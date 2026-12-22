package com.echo.protocol.http;

import com.echo.entity.HttpRule;

/**
 * The comparison rules of HTTP rule path (matchKey), request comparison, path index of rule snapshot and rule sequence check all use this copy:
 * <ul>
 *   <li>{@code *}: all paths</li>
 *   <li>{@code /x/*}: Path  starting with {@code /x/}</li>
 *   <li>{@code /x/{id}/y}: {@code {id}} stands for one or more characters other than {@code /}, only on rules with
 *       {@link HttpRule#getPathTemplate() pathTemplate}; can be combined with a trailing {@code /*}</li>
 *   <li>Others: The path is exactly the same as</li>
 * </ul>
 */
public final class HttpPathPattern {

    /** Stands in for a variable's value when comparing two patterns; it cannot appear in a request path. */
    private static final char ANY_VALUE = '\u0001';

    private HttpPathPattern() {
    }

    /** Whether the rule path matches the request path. */
    public static boolean matches(HttpRule rule, String path) {
        return matches(rule.getMatchKey(), Boolean.TRUE.equals(rule.getPathTemplate()), path);
    }

    /** Whether the rule path matches the request path, with braces as plain text. */
    public static boolean matches(String pattern, String path) {
        return matches(pattern, false, path);
    }

    private static boolean matches(String pattern, boolean template, String path) {
        if ("*".equals(pattern)) {
            return true;
        }
        if (pattern == null || path == null) {
            return false;
        }
        if (pattern.equals(path)) {
            return true;
        }
        if (template) {
            return matchesTemplate(pattern, path);
        }
        return isPrefix(pattern) && path.regionMatches(0, pattern, 0, pattern.length() - 1);
    }

    /** Only match the request path that is exactly the same as itself (not {@code *}, {@code /x/*} or {@code {name}}). */
    public static boolean isExact(HttpRule rule) {
        String pattern = rule.getMatchKey();
        return pattern != null && !"*".equals(pattern) && !isPrefix(pattern) && !usesVariables(rule);
    }

    /** Whether the rule matches everything below a path ({@code /x/*}, {@code /x/{id}/*}). */
    public static boolean isPrefix(HttpRule rule) {
        return rule.getMatchKey() != null && isPrefix(rule.getMatchKey());
    }

    /** The text every matching path starts with: {@code /x/} for {@code /x/*} and {@code /x/{id}/y}, empty for {@code *}. */
    public static String commonPrefix(HttpRule rule) {
        String pattern = rule.getMatchKey();
        if (usesVariables(rule)) {
            return pattern.substring(0, firstVariable(pattern));
        }
        return "*".equals(pattern) ? "" : isPrefix(pattern) ? prefixOf(pattern) : pattern;
    }

    /** Whether {@code {name}} in the rule path stands for any value. */
    public static boolean usesVariables(HttpRule rule) {
        return Boolean.TRUE.equals(rule.getPathTemplate()) && hasVariables(rule.getMatchKey());
    }

    /** Whether the text contains {@code {name}}, whose name consists of letters, digits, {@code _}, {@code -} and {@code .}. */
    public static boolean hasVariables(String pattern) {
        return firstVariable(pattern) >= 0;
    }

    /** Position of the first {@code {name}}, or -1. */
    public static int firstVariable(String pattern) {
        if (pattern == null) {
            return -1;
        }
        int open = pattern.indexOf('{');
        while (open >= 0 && variableEnd(pattern, open) < 0) {
            open = pattern.indexOf('{', open + 1);
        }
        return open;
    }

    /** Number of {@code {name}} that stand for any value; 0 for exact, {@code /x/*} and {@code *} rules. */
    public static int variableCount(HttpRule rule) {
        if (!usesVariables(rule) || isPrefix(rule)) {
            return 0;
        }
        String pattern = rule.getMatchKey();
        int count = 0;
        for (int i = 0; i < pattern.length(); i++) {
            if (variableEnd(pattern, i) > 0) {
                count++;
            }
        }
        return count;
    }

    /** A path the pattern matches, using each variable's name as its value: {@code /users/{id}} → {@code /users/id}. */
    public static String samplePath(String pattern) {
        return replaceVariables(pattern, null);
    }

    /** Whether the request path matched by {@code broader} contains all the request paths matched by {@code narrower}. */
    public static boolean covers(HttpRule broader, HttpRule narrower) {
        String broaderPattern = broader.getMatchKey();
        String narrowerPattern = narrower.getMatchKey();
        if (broaderPattern == null || narrowerPattern == null) {
            return false;
        }
        if ("*".equals(broaderPattern)) {
            return true;
        }
        if ("*".equals(narrowerPattern) || (isPrefix(narrowerPattern) && !isPrefix(broaderPattern))) {
            return false;
        }
        String everyPath = isPrefix(narrowerPattern) ? prefixOf(narrowerPattern) : narrowerPattern;
        if (usesVariables(narrower)) {
            everyPath = replaceVariables(everyPath, String.valueOf(ANY_VALUE));
        }
        return matches(broader, everyPath);
    }

    /**
     * Compare character by character. A variable first takes one character; when the text after it does not fit, it takes one more,
     * up to the end of its path segment. Only the last variable needs this, as in ordinary wildcard matching. Allocates nothing.
     */
    private static boolean matchesTemplate(String pattern, String path) {
        boolean prefix = isPrefix(pattern);
        int patternEnd = prefix ? pattern.length() - 1 : pattern.length();
        int p = 0;
        int s = 0;
        int afterVariable = -1;
        int variableTo = 0;
        while (true) {
            if (p == patternEnd) {
                if (prefix || s == path.length()) {
                    return true;
                }
            } else {
                char expected = pattern.charAt(p);
                int close = expected == '{' ? variableEnd(pattern, p) : -1;
                if (close > 0) {
                    if (s < path.length() && path.charAt(s) != '/') {
                        p = close;
                        s++;
                        afterVariable = p;
                        variableTo = s;
                        continue;
                    }
                } else if (s < path.length() && expected == path.charAt(s)) {
                    if (expected == '/') {
                        afterVariable = -1;
                    }
                    p++;
                    s++;
                    continue;
                }
            }
            if (afterVariable < 0 || variableTo >= path.length() || path.charAt(variableTo) == '/') {
                return false;
            }
            p = afterVariable;
            s = ++variableTo;
        }
    }

    /** Position after the {@code }} of the {@code {name}} starting at {@code open}, or -1 when the brace is plain text. */
    private static int variableEnd(String pattern, int open) {
        if (pattern.charAt(open) != '{') {
            return -1;
        }
        for (int i = open + 1; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '}') {
                return i > open + 1 ? i + 1 : -1;
            }
            if (!Character.isLetterOrDigit(c) && c != '_' && c != '-' && c != '.') {
                return -1;
            }
        }
        return -1;
    }

    /** Replace each variable with {@code value}, or with its own name when null. */
    private static String replaceVariables(String pattern, String value) {
        StringBuilder text = new StringBuilder(pattern.length());
        for (int i = 0; i < pattern.length(); ) {
            int close = variableEnd(pattern, i);
            if (close > 0) {
                text.append(value != null ? value : pattern.substring(i + 1, close - 1));
                i = close;
            } else {
                text.append(pattern.charAt(i++));
            }
        }
        return text.toString();
    }

    private static boolean isPrefix(String pattern) {
        return pattern.endsWith("/*");
    }

    /** {@code /x/*} → {@code /x/} */
    private static String prefixOf(String pattern) {
        return pattern.substring(0, pattern.length() - 1);
    }
}
