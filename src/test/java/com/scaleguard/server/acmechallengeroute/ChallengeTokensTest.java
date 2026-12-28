package com.scaleguard.server.acmechallengeroute;

import com.scaleguard.utils.JSON;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;

public class ChallengeTokensTest {
    @Test
    public void everyNameIsAnsweredAndAWildcardOrderBreaksNothing() {
        Map<String, String> t = new HashMap<>();
        AcmeChannelgeRoute.addTokens(JSON.parse("{\"httpChallenge\":{},\"dnsChallenge\":{\"dnsRecordValue\":\"x\"}}"), t);
        AcmeChannelgeRoute.addTokens(JSON.parse("{\"httpChallenge\":{\"token\":\"b\",\"content\":\"B\"},\"httpChallenges\":[{\"token\":\"a\",\"content\":\"A\"},{\"token\":\"b\",\"content\":\"B\"}]}"), t);
        AcmeChannelgeRoute.addTokens(JSON.parse("{\"httpChallenge\":{\"token\":\"old\",\"content\":\"O\"}}"), t);
        assertEquals(Map.of("a", "A", "b", "B", "old", "O"), t);
    }
}
