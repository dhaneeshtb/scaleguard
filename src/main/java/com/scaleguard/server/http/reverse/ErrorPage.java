package com.scaleguard.server.http.reverse;

import com.scaleguard.server.http.utils.AppProperties;

/**
 * The page a person sees in a browser when ScaleGuard itself has to answer with an error: the application is not
 * reachable, the address has no route, too many requests. Programs keep getting the JSON they always got: the page is
 * only for a request that asks for a web page first ({@code Accept: text/html…}, what a browser sends when someone
 * opens an address). {@code -Dscaleguard.errorPages=false} turns it off.
 */
public final class ErrorPage {
    public static final boolean ON = !"false".equalsIgnoreCase(AppProperties.get("scaleguard.errorPages"));

    private ErrorPage() {}

    /** Whether the request is a person opening a page: its Accept header starts with text/html. */
    public static boolean wanted(String accept) {
        return accept != null && accept.regionMatches(true, 0, "text/html", 0, 9);
    }

    /** {title, what to tell the visitor} for a status. Says nothing about how the site is built. */
    static String[] words(int status) {
        return switch (status) {
            case 400 -> new String[]{"That request can't be handled", "Something about the request wasn't right. Check the address and try again."};
            case 401 -> new String[]{"Sign-in needed", "This address needs you to be signed in."};
            case 403 -> new String[]{"Access denied", "You don't have access to this address, or the request was blocked for safety."};
            case 404 -> new String[]{"Nothing here", "No site answers at this address. Check that it is typed correctly."};
            case 421 -> new String[]{"Wrong connection", "This address isn't served over this kind of connection. Reload the page."};
            case 429 -> new String[]{"Too many requests", "That was a lot of requests in a short time. Wait a moment, then try again."};
            case 502 -> new String[]{"This site can't be reached right now", "The application behind this address isn't answering. It may be starting or restarting: try again in a moment."};
            case 503 -> new String[]{"Temporarily unavailable", "The application behind this address is not available right now. Try again in a moment."};
            case 504 -> new String[]{"This is taking too long", "The application behind this address didn't answer in time. Try again in a moment."};
            default -> status >= 500
                    ? new String[]{"Something went wrong", "The request could not be completed. Try again in a moment."}
                    : new String[]{"That didn't work", "The request could not be completed."};
        };
    }

    static String escape(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    /**
     * The whole page: one file, no scripts, nothing fetched from anywhere, light and dark. {@code reference} is shown
     * small when given (an incident or trace id the visitor can quote); the technical message is not shown.
     */
    public static String html(int status, String reference) {
        String[] w = words(status);
        boolean retry = status == 429 || status >= 500;
        return "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<meta name=\"robots\" content=\"noindex\"><title>" + status + " · " + escape(w[0]) + "</title><style>"
                + ":root{color-scheme:light dark;--bg:#f6f8fa;--card:#fff;--ink:#0f172a;--soft:#64748b;--line:#e2e8f0}"
                + "@media(prefers-color-scheme:dark){:root{--bg:#0a0a0a;--card:#141414;--ink:#f1f5f9;--soft:#94a3b8;--line:#262626}}"
                + "*{box-sizing:border-box}body{margin:0;min-height:100vh;display:grid;place-items:center;background:var(--bg);color:var(--ink);"
                + "font:16px/1.5 system-ui,-apple-system,Segoe UI,Roboto,sans-serif;padding:24px}"
                + "main{width:100%;max-width:460px;background:var(--card);border:1px solid var(--line);border-radius:16px;padding:32px;text-align:center}"
                + ".code{font-size:56px;font-weight:700;line-height:1;letter-spacing:-.02em;background:linear-gradient(90deg,#2dd4bf,#22d3ee);"
                + "-webkit-background-clip:text;background-clip:text;color:transparent}"
                + "h1{font-size:20px;margin:16px 0 8px}p{margin:0;color:var(--soft)}"
                + "a.btn{display:inline-block;margin-top:24px;padding:10px 20px;border-radius:12px;font-weight:600;text-decoration:none;color:#020617;"
                + "background:linear-gradient(90deg,#2dd4bf,#22d3ee)}a.btn:focus-visible{outline:2px solid #22d3ee;outline-offset:3px}"
                + ".ref{margin-top:20px;font:12px ui-monospace,SFMono-Regular,Menlo,monospace;color:var(--soft);word-break:break-all}"
                + "footer{margin-top:24px;padding-top:16px;border-top:1px solid var(--line);font-size:12px;color:var(--soft)}footer b{color:var(--ink)}"
                + "</style></head><body><main><div class=\"code\" aria-hidden=\"true\">" + status + "</div><h1>" + escape(w[0]) + "</h1><p>" + escape(w[1]) + "</p>"
                + (retry ? "<a class=\"btn\" href=\"\">Try again</a>" : "")
                + (reference == null || reference.isEmpty() ? "" : "<div class=\"ref\">Reference: " + escape(reference) + "</div>")
                + "<footer>Protected by <b>ScaleGuard</b></footer></main></body></html>";
    }
}
