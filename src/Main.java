import NavidromeProxy.NavidromeProxy;
import NavidromeProxy.Request;

import java.io.IOException;
import java.util.Map;

public class Main {
    public static void main(String[] args) throws IOException {
        Request navidrome = new Request(env("NAVIDROME_URL", "http://navidrome:4533"), Map.of(),
                Map.of("u", required("NAVIDROME_USER"), "p", required("NAVIDROME_PASSWORD")));
        Request slskd = new Request(env("SLSKD_URL", "http://slskd:5030"),
                Map.of("X-API-Key", required("SLSKD_API_KEY")));
        int port = Integer.parseInt(env("PORT", "8080"));

        // One admin login serves both for searching the library and for scans
        new NavidromeProxy(navidrome, navidrome, slskd).start(port);
        System.out.println("Proxy listening on port " + port);
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String required(String name) {
        String value = env(name, null);
        if (value == null) {
            System.err.println("Missing environment variable: " + name);
            System.exit(1);
        }
        return value;
    }
}