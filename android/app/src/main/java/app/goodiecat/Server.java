package app.goodiecat;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

// Where the user's Goodiecat lives, as entered on the setup screen: a home
// address (LAN), an optional remote one (Tailscale, VPN, ...) and the app
// token that unlocks start / stop / restart.
final class Server {
    static final String PREFS = "server";
    static final String TOKEN_HEADER = "X-Goodiecat-Token";

    final String home;
    final String remote;
    final String token;

    private Server(String home, String remote, String token) {
        this.home = home;
        this.remote = remote;
        this.token = token;
    }

    static Server load(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return new Server(p.getString("home", ""), p.getString("remote", ""), p.getString("token", ""));
    }

    static void save(Context ctx, String home, String remote, String token) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("home", normalize(home))
                .putString("remote", normalize(remote))
                .putString("token", token.trim())
                .apply();
    }

    boolean isConfigured() {
        return !home.isEmpty();
    }

    // "192.168.1.10:8080/" -> "http://192.168.1.10:8080"
    static String normalize(String address) {
        String a = address.trim();
        if (a.isEmpty()) return "";
        if (!a.contains("://")) a = "http://" + a;
        while (a.endsWith("/")) a = a.substring(0, a.length() - 1);
        return a;
    }

    List<String> bases() {
        List<String> list = new ArrayList<>();
        if (!home.isEmpty()) list.add(home);
        if (!remote.isEmpty()) list.add(remote);
        return list;
    }

    // What a check of one address found: the address to use from now on (it can
    // differ from the one typed, e.g. when http:// redirects to https://), or
    // null when nothing answered; certProblem when it answered over https with
    // a certificate the phone doesn't trust.
    static final class Probe {
        final String base;
        final boolean certProblem;

        Probe(String base, boolean certProblem) {
            this.base = base;
            this.certProblem = certProblem;
        }
    }

    // the first address that answers, or null; call off the main thread
    Probe reachableBase() {
        boolean cert = false;
        for (String b : bases()) {
            Probe p = probe(b, b.equals(home) ? 1500 : 5000);
            if (p.base != null) return p;
            cert |= p.certProblem;
        }
        return new Probe(null, cert);
    }

    static boolean reachable(String base, int timeoutMs) {
        return probe(base, timeoutMs).base != null;
    }

    // Asks /api/healthz. Redirects are followed by hand so that a server which
    // moves the whole site (http -> https, or a new path behind a reverse
    // proxy) is followed to its real address. Any other answer below 500, a
    // proxy's login page included, still counts as reachable.
    static Probe probe(String base, int timeoutMs) {
        String current = base;
        try {
            for (int hop = 0; hop < 5; hop++) {
                URL url = new URL(current + "/api/healthz");
                HttpURLConnection c = (HttpURLConnection) url.openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(timeoutMs);
                c.setReadTimeout(5000);
                int code = c.getResponseCode();
                String location = c.getHeaderField("Location");
                c.disconnect();
                if (code >= 300 && code < 400 && location != null) {
                    String next = new URL(url, location).toString();
                    int q = next.indexOf('?');
                    if (q >= 0) next = next.substring(0, q);
                    if (next.endsWith("/api/healthz")) {
                        current = normalize(next.substring(0, next.length() - "/api/healthz".length()));
                        continue;
                    }
                }
                // no such page: some other device has this address now
                if (code == 404 || code == 405) return new Probe(null, false);
                return new Probe(code < 500 ? current : null, false);
            }
            return new Probe(null, false);
        } catch (javax.net.ssl.SSLException e) {
            return new Probe(null, true);
        } catch (Exception e) {
            return new Probe(null, false);
        }
    }

    static int port(String base) {
        return base.isEmpty() ? 0 : Math.max(0, Uri.parse(base).getPort());
    }

    // a plain numbered address at home, the kind a router hands out anew
    static boolean isHomeAddress(String base) {
        String h = host(base);
        return h != null && h.matches("(10\\.\\d+|192\\.168|172\\.(1[6-9]|2\\d|3[01]))\\.\\d+\\.\\d+");
    }

    static String host(String base) {
        return base.isEmpty() ? "" : Uri.parse(base).getHost();
    }

    // a link to one of the user's machines, under either address
    boolean ownsHost(String host) {
        return host != null && (host.equalsIgnoreCase(host(home)) || (!remote.isEmpty() && host.equalsIgnoreCase(host(remote))));
    }
}
