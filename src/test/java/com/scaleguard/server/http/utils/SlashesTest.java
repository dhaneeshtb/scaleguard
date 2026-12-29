package com.scaleguard.server.http.utils;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class SlashesTest {
    @Test
    public void sameAsTheRegexItReplaced() {
        for (String s : new String[]{"", "/", "///", "a", "/a", "a/", "//a//b//", "/waf/policy/x/", "waf", "/a/b?x=/", "https://idp.example.com//"}) {
            assertEquals(s, s.replaceAll("^/+|/+$", ""), Slashes.trim(s));
            assertEquals(s, s.replaceAll("/+$", ""), Slashes.trimEnd(s));
        }
    }
}
