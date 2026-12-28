package com.scaleguard.server.http.reverse;

import com.scaleguard.server.http.auth.AuthUtils;
import com.scaleguard.server.login.LoginRoute;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** The status that {@code POST /signin} answers with. Scripts and monitors read a 500 as a server fault. */
public class SignInStatusTest {

    private static final String USER = System.getProperty("adminUser", "scaleguard");
    private static final String PASSWORD = System.getProperty("adminPassword", "Scaleguard123$");

    private static RequestRoutingResponse signIn(String user, String password) throws Exception {
        return new LoginRoute().handle("POST", "/signin",
                "{\"username\":\"" + user + "\",\"password\":\"" + password + "\"}");
    }

    private static int failedStatus(String user, String password) {
        Exception e = assertThrows(Exception.class, () -> signIn(user, password));
        assertEquals("invalid user name or password", e.getMessage());
        return DefaultResponseHandler.failureStatus(e).code();
    }

    @Test
    public void wrongPasswordIs401() {
        assertEquals(401, failedStatus(USER, PASSWORD + "x"));
    }

    @Test
    public void unknownUserIs401() {
        assertEquals(401, failedStatus(USER + "x", PASSWORD));
    }

    @Test
    public void rightPasswordIs200WithAValidToken() throws Exception {
        RequestRoutingResponse r = signIn(USER, PASSWORD);
        assertEquals(200, r.getStatus());
        String token = r.getBody().replaceAll(".*\"token\":\"([^\"]+)\".*", "$1");
        assertTrue(AuthUtils.isTokenValid(token));
    }

    @Test
    public void otherFailuresStay500() {
        assertEquals(500, DefaultResponseHandler.failureStatus(new IllegalStateException("database is locked")).code());
    }
}
