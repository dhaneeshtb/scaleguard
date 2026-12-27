package com.scaleguard.server.http.reverse;

public interface RequestRoute {

    boolean isAuthNeeded();
    RequestRoutingResponse handle(String method,String uri,String body) throws Exception;


    /** The signed-in admin behind a request, for routes that record who did what. */
    record Caller(String user, String ip) {}

    default RequestRoutingResponse handle(String method, String uri, String body, Caller caller) throws Exception {
        return handle(method, uri, body);
    }

    /** True if {@link #handle} should get the query string too ("/path?a=b"); otherwise just the path. */
    default boolean receivesQueryString() {
        return false;
    }
}
