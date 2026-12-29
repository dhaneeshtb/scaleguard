package com.scaleguard.server.http.utils;

/** Strips '/' from the ends of a path without a regular expression (the regex took quadratic time on "////…x"). */
public final class Slashes {
    private Slashes() {}

    /** Strips them from both ends. */
    public static String trim(String s) {
        int a = 0, b = s.length();
        while (a < b && s.charAt(a) == '/') a++;
        while (b > a && s.charAt(b - 1) == '/') b--;
        return s.substring(a, b);
    }

    /** Strips them from the end. */
    public static String trimEnd(String s) {
        int b = s.length();
        while (b > 0 && s.charAt(b - 1) == '/') b--;
        return s.substring(0, b);
    }
}
