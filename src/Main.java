import NavidromeProxy.NavidromeProxy;
import NavidromeProxy.Request;
import NavidromeProxy.TempSongs;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

public class Main {
    public static void main(String[] args) throws IOException {
        Request navidrome = new Request(env("NAVIDROME_URL", "http://navidrome:4533"), Map.of(),
                Map.of("u", required("NAVIDROME_USER"), "p", required("NAVIDROME_PASSWORD")));
        Request slskd = new Request(env("SLSKD_URL", "http://slskd:5030"),
                Map.of("X-API-Key", required("SLSKD_API_KEY")));
        int port = Integer.parseInt(env("PORT", "8080"));

        // One admin login serves both for searching the library and for scans
        new NavidromeProxy(navidrome, navidrome, slskd, tempSongs(navidrome)).start(port);
        System.out.println("Proxy listening on port " + port);
    }

    /** Off unless TEMP_SONG_HOURS is set; a dry run unless CLEANUP_DRY_RUN is "false". */
    private static TempSongs tempSongs(Request navidrome) throws IOException {
        double hours = Double.parseDouble(env("TEMP_SONG_HOURS", "0"));
        if (hours <= 0) return TempSongs.disabled();
        return new TempSongs(
                Path.of(env("DOWNLOADS_DIR", "/downloads")),
                Path.of(env("DATA_DIR", "/data")),
                Duration.ofSeconds(Math.round(hours * 3600)),
                !env("CLEANUP_DRY_RUN", "true").equalsIgnoreCase("false"),
                navidrome);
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