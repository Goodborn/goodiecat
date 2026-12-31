package app.goodiecat;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URL;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

// Finds Goodiecat on the Wi-Fi the phone is on, so nobody has to know its
// address: knocks on the usual ports of every device there and asks who
// answers. Only home networks are looked at, never the internet or a VPN.
final class Finder {
    static final class Found {
        final String base;
        final String name;
        // it knows the app token, so it really is the server the token is for
        final boolean proven;

        Found(String base, String name, boolean proven) {
            this.base = base;
            this.name = name;
            this.proven = proven;
        }
    }

    interface Listener {
        void found(Found f);
    }

    volatile boolean stopped;

    // Looks everywhere once; answers arrive through listener as they come, off
    // the main thread. port: one more to try first (the one used before, or 0).
    void search(int port, String token, Listener listener) {
        Set<Integer> ports = new LinkedHashSet<>();
        if (port > 0) ports.add(port);
        for (int p = 8080; p <= 8090; p++) ports.add(p);
        List<String> hosts = neighbours();
        if (hosts.isEmpty()) return;
        // devices that didn't even refuse a connection get less time from then on
        Set<String> silent = ConcurrentHashMap.newKeySet();
        ExecutorService pool = Executors.newFixedThreadPool(80);
        for (int p : ports) {
            for (String h : hosts) {
                pool.execute(() -> {
                    if (stopped || !open(h, p, silent)) return;
                    Found f = ask("http://" + h + ":" + p, token);
                    if (f != null && !stopped) listener.found(f);
                });
            }
        }
        pool.shutdown();
        try {
            if (!pool.awaitTermination(40, TimeUnit.SECONDS)) pool.shutdownNow();
        } catch (InterruptedException e) {
            pool.shutdownNow();
        }
    }

    private static boolean open(String host, int port, Set<String> silent) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), silent.contains(host) ? 250 : 700);
            return true;
        } catch (java.net.SocketTimeoutException e) {
            silent.add(host);
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    // every address on the home networks this phone is in
    private static List<String> neighbours() {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp() || n.isLoopback() || n.isPointToPoint() || n.getName().startsWith("tun") || n.getName().startsWith("rmnet")) continue;
                for (InetAddress a : Collections.list(n.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || !a.isSiteLocalAddress()) continue;
                    byte[] b = a.getAddress();
                    String net = (b[0] & 255) + "." + (b[1] & 255) + "." + (b[2] & 255) + ".";
                    for (int i = 1; i < 255; i++) {
                        if (i != (b[3] & 255) && !out.contains(net + i)) out.add(net + i);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    // Is this Goodiecat? null when it isn't. The token itself is never sent:
    // the server shows it knows it by signing a random number with it.
    static Found ask(String base, String token) {
        byte[] random = new byte[16];
        new SecureRandom().nextBytes(random);
        String nonce = hex(random);
        try {
            JSONObject hello = new JSONObject(get(base + "/api/goodiecat/hello?nonce=" + nonce));
            if (hello.optBoolean("goodiecat")) {
                boolean proven = false;
                if (!token.isEmpty()) {
                    Mac mac = Mac.getInstance("HmacSHA256");
                    mac.init(new SecretKeySpec(token.getBytes("UTF-8"), "HmacSHA256"));
                    byte[] want = hex(mac.doFinal(("goodiecat-hello:" + nonce).getBytes("UTF-8"))).getBytes("UTF-8");
                    proven = MessageDigest.isEqual(want, hello.optString("proof").getBytes("UTF-8"));
                }
                return new Found(base, hello.optString("name"), proven);
            }
        } catch (Exception ignored) {
        }
        // a Goodiecat from before it could say hello
        try {
            if ("Goodiecat".equals(new JSONObject(get(base + "/manifest.json")).optString("name"))) return new Found(base, "", false);
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(1500);
        c.setReadTimeout(3000);
        try (InputStream in = c.getInputStream()) {
            if (c.getResponseCode() != 200) throw new Exception("not here");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            // (some other device's page can be any size)
            for (int n; (n = in.read(buf)) > 0 && out.size() < 65536; ) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02x", x & 255));
        return s.toString();
    }
}
