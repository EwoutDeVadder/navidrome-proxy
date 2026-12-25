package NavidromeProxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

/** Receives requests from music apps and forwards them to Navidrome. */
public class NavidromeProxy {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int SCAN_TIMEOUT_SECONDS = 300;

    /** Headers that belong to one connection and must not be passed on. */
    private static final Set<String> SKIPPED_HEADERS = Set.of(
            "connection", "content-length", "expect", "host", "upgrade",
            "transfer-encoding", "keep-alive", "te", "trailer"
    );

    private final Request navidrome;
    private final Request navidromeAdmin;
    private final Request slskd;
    private final SongSuggestions suggestions;
    private final Downloader downloader;
    /** Maps generated slskd IDs to the real Navidrome IDs after indexing. */
    private final Map<String, String> resolvedSongIds = new ConcurrentHashMap<>();

    /**
     * @param navidrome      normal Navidrome request/account used for library
     *                       searches and forwarding the music app's requests
     * @param navidromeAdmin separate Navidrome admin request/account used only
     *                       for starting and checking library scans
     * @param slskd          slskd API request
     */
    public NavidromeProxy(Request navidrome, Request navidromeAdmin, Request slskd) {
        this.navidrome = navidrome;
        this.navidromeAdmin = navidromeAdmin;
        this.slskd = slskd;
        this.suggestions = new SongSuggestions(slskd);
        this.downloader = new Downloader(slskd);
    }

    public void start(int port) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", this::handle);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
    }

    private void handle(HttpExchange exchange) {
        try (exchange) {
            try {
                byte[] body = exchange.getRequestBody().readAllBytes();
                Map<String, String> params = params(exchange.getRequestURI(), body);
                String term = params.getOrDefault("query", "");

                if (isSuggestedSong(exchange.getRequestURI(), params)) {
                    startDownloadAndStream(exchange, body, params.get("id"));
                } else if (isSuggestedSongAction(exchange.getRequestURI(), body)) {
                    forwardSuggestedSongAction(exchange, body);
                } else if (wantsSuggestions(exchange.getRequestURI(), params, term)) {
                    sendWithSuggestions(exchange, body, term);
                } else {
                    sendBack(exchange, forwardToNavidrome(
                            exchange, body, forwardableHeaders(exchange.getRequestHeaders())));
                }
            } catch (IOException e) {
                System.err.println("Proxy error: " + e);
                sendBadGateway(exchange);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                sendBadGateway(exchange);
            }
        }
    }

    private static boolean isSuggestedSong(URI uri, Map<String, String> params) {
        String path = uri.getPath();
        return (path.startsWith("/rest/stream") || path.startsWith("/rest/download"))
                && params.getOrDefault("id", "").startsWith("slskd-");
    }

    /** Downloads the selected file, scans it into Navidrome, then streams its real ID. */
    private void startDownloadAndStream(HttpExchange exchange, byte[] body, String suggestedId)
            throws IOException, InterruptedException {
        SongSuggestions.Song song = suggestions.lookUp(suggestedId);
        if (song == null) {
            System.out.println("Unknown or expired slskd suggestion ID: " + suggestedId);
            exchange.sendResponseHeaders(404, -1);
            return;
        }

        if (!downloader.downloadAndWait(song.username(), song.filename(), song.size())) {
            exchange.sendResponseHeaders(504, -1);
            return;
        }

        startLibraryScanAndWait();
        String realSongId = findSongId(song);
        if (realSongId == null) {
            System.err.println("Downloaded file was not found in Navidrome after scanning: "
                    + song.artist() + " - " + song.title());
            exchange.sendResponseHeaders(404, -1);
            return;
        }
        else{
            System.err.println("Downloaded file found ( "+ realSongId +" ): "
                    + song.artist() + " - " + song.title());
        }
        resolvedSongIds.put(suggestedId, realSongId);

        byte[] forwardedBody = replaceFormId(body, realSongId);
        String forwardedPath = replaceQueryId(exchange.getRequestURI(), realSongId);
        HttpResponse<InputStream> response = navidrome.forward(
                exchange.getRequestMethod(),
                forwardedPath,
                forwardableHeaders(exchange.getRequestHeaders()),
                forwardedBody
        );
        sendBack(exchange, response);
    }

    /**
     * Subsonic actions that refer to song IDs rather than playlist IDs.
     * updatePlaylist and createPlaylist may contain repeated song ID parameters.
     */
    private static Set<String> songIdParameters(URI uri) {
        String path = uri.getPath();
        if (path.endsWith("/star.view") || path.endsWith("/star")
                || path.endsWith("/unstar.view") || path.endsWith("/unstar")) {
            return Set.of("id");
        }
        if (path.endsWith("/updatePlaylist.view") || path.endsWith("/updatePlaylist")) {
            return Set.of("songIdToAdd");
        }
        if (path.endsWith("/createPlaylist.view") || path.endsWith("/createPlaylist")) {
            return Set.of("songId");
        }
        return Set.of();
    }

    private static boolean isSuggestedSongAction(URI uri, byte[] body) {
        Set<String> names = songIdParameters(uri);
        if (names.isEmpty()) {
            return false;
        }
        return containsSuggestedId(uri.getRawQuery(), names)
                || containsSuggestedId(new String(body, StandardCharsets.UTF_8), names);
    }

    private static boolean containsSuggestedId(String encodedParams, Set<String> names) {
        if (encodedParams == null || encodedParams.isBlank()) {
            return false;
        }
        for (String part : encodedParams.split("&")) {
            String[] pair = part.split("=", 2);
            String name = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
            String value = pair.length == 2
                    ? URLDecoder.decode(pair[1], StandardCharsets.UTF_8) : "";
            if (names.contains(name) && value.startsWith("slskd-")) {
                return true;
            }
        }
        return false;
    }

    private void forwardSuggestedSongAction(HttpExchange exchange, byte[] body)
            throws IOException, InterruptedException {
        URI uri = exchange.getRequestURI();
        Set<String> names = songIdParameters(uri);
        String forwardedPath = replaceSuggestedIds(uri.getRawPath(), uri.getRawQuery(), names);
        byte[] forwardedBody = replaceSuggestedIdsInForm(body, names);

        HttpResponse<InputStream> response = navidrome.forward(
                exchange.getRequestMethod(),
                forwardedPath,
                forwardableHeaders(exchange.getRequestHeaders()),
                forwardedBody
        );
        sendBack(exchange, response);
    }

    private String replaceSuggestedIds(String path, String encodedParams, Set<String> names)
            throws IOException, InterruptedException {
        if (encodedParams == null || encodedParams.isBlank()) {
            return path;
        }
        return path + "?" + rewriteSuggestedParams(encodedParams, names);
    }

    private byte[] replaceSuggestedIdsInForm(byte[] body, Set<String> names)
            throws IOException, InterruptedException {
        if (body.length == 0) {
            return body;
        }
        String rewritten = rewriteSuggestedParams(
                new String(body, StandardCharsets.UTF_8), names);
        return rewritten.getBytes(StandardCharsets.UTF_8);
    }

    private String rewriteSuggestedParams(String encodedParams, Set<String> names)
            throws IOException, InterruptedException {
        String[] parts = encodedParams.split("&", -1);
        for (int i = 0; i < parts.length; i++) {
            String[] pair = parts[i].split("=", 2);
            String name = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
            if (!names.contains(name) || pair.length != 2) {
                continue;
            }

            String value = URLDecoder.decode(pair[1], StandardCharsets.UTF_8);
            if (value.startsWith("slskd-")) {
                String realId = resolveSuggestedSongId(value);
                parts[i] = pair[0] + "=" + URLEncoder.encode(realId, StandardCharsets.UTF_8);
            }
        }
        return String.join("&", parts);
    }

    /** Resolves a suggested song even when the user favourites/adds it before playing it. */
    private synchronized String resolveSuggestedSongId(String suggestedId)
            throws IOException, InterruptedException {
        String cached = resolvedSongIds.get(suggestedId);
        if (cached != null) {
            return cached;
        }

        SongSuggestions.Song song = suggestions.lookUp(suggestedId);
        if (song == null) {
            throw new IOException("Unknown or expired slskd suggestion ID: " + suggestedId);
        }
        if (!downloader.downloadAndWait(song.username(), song.filename(), song.size())) {
            throw new IOException("slskd download did not complete for " + song.filename());
        }

        startLibraryScanAndWait();
        String realId = findSongId(song);
        if (realId == null) {
            throw new IOException("Downloaded song was not found in Navidrome: "
                    + song.artist() + " - " + song.title());
        }

        resolvedSongIds.put(suggestedId, realId);
        return realId;
    }

    private void startLibraryScanAndWait() throws IOException, InterruptedException {
        JsonNode start = callNavidrome(navidromeAdmin.get(
                "/rest/startScan.view", Map.of("f", "json")));
        requireSubsonicSuccess(start, "startScan");

        boolean sawScanning = false;
        for (int attempt = 0; attempt < SCAN_TIMEOUT_SECONDS; attempt++) {
            JsonNode status = callNavidrome(navidromeAdmin.get(
                    "/rest/getScanStatus.view", Map.of("f", "json")));
            requireSubsonicSuccess(status, "getScanStatus");

            boolean scanning = status.path("subsonic-response")
                    .path("scanStatus").path("scanning").asBoolean(false);
            if (scanning) {
                sawScanning = true;
            } else if (sawScanning || attempt >= 5) {
                return;
            }
            Thread.sleep(1_000L);
        }
        throw new IOException("Timed out waiting for Navidrome's library scan to finish");
    }

    private String findSongId(SongSuggestions.Song song)
            throws IOException, InterruptedException {
        String query = song.artist() + " " + song.title();
        JsonNode result = callNavidrome(navidrome.get("/rest/search3.view", Map.of(
                "query", query,
                "songCount", "50",
                "songOffset", "0",
                "f", "json"
        )));
        requireSubsonicSuccess(result, "search3");

        JsonNode songs = result.path("subsonic-response")
                .path("searchResult3").path("song");
        String wantedTitle = normalize(song.title());
        String wantedArtist = normalize(song.artist());
        String titleOnlyMatch = null;

        if (songs.isArray()) {
            for (JsonNode candidate : songs) {
                String candidateTitle = normalize(candidate.path("title").asText(""));
                String candidateArtist = normalize(candidate.path("artist").asText(""));
                String id = candidate.path("id").asText("");
                if (id.isBlank() || !candidateTitle.equals(wantedTitle)) {
                    continue;
                }
                if (wantedArtist.equals("unknown") || candidateArtist.equals(wantedArtist)) {
                    return id;
                }
                if (titleOnlyMatch == null) {
                    titleOnlyMatch = id;
                }
            }
        }
        return titleOnlyMatch;
    }

    private static JsonNode callNavidrome(HttpResponse<String> response) throws IOException {
        if (response.statusCode() / 100 != 2) {
            throw new IOException("Navidrome answered " + response.statusCode()
                    + ": " + response.body());
        }
        if (response.body().isBlank()) {
            throw new IOException("Navidrome returned an empty API response");
        }
        return JSON.readTree(response.body());
    }

    private static void requireSubsonicSuccess(JsonNode response, String operation)
            throws IOException {
        JsonNode subsonic = response.path("subsonic-response");
        if (!"ok".equalsIgnoreCase(subsonic.path("status").asText(""))) {
            JsonNode error = subsonic.path("error");
            throw new IOException("Navidrome " + operation + " failed: "
                    + error.path("message").asText(error.toString()));
        }
    }

    private static String normalize(String value) {
        return value == null ? "" : value.toLowerCase(java.util.Locale.ROOT)
                                    .replaceAll("[^\\p{L}\\p{N}]", "");
    }

    private static String replaceQueryId(URI uri, String realId) {
        String rawQuery = uri.getRawQuery();
        if (rawQuery == null || rawQuery.isBlank()) {
            return uri.getRawPath();
        }
        String[] parts = rawQuery.split("&", -1);
        for (int i = 0; i < parts.length; i++) {
            String[] pair = parts[i].split("=", 2);
            String name = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
            if (name.equals("id")) {
                parts[i] = pair[0] + "=" + URLEncoder.encode(realId, StandardCharsets.UTF_8);
            }
        }
        return uri.getRawPath() + "?" + String.join("&", parts);
    }

    private static byte[] replaceFormId(byte[] body, String realId) {
        if (body.length == 0) {
            return body;
        }
        String form = new String(body, StandardCharsets.UTF_8);
        String[] parts = form.split("&", -1);
        boolean changed = false;
        for (int i = 0; i < parts.length; i++) {
            String[] pair = parts[i].split("=", 2);
            String name = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
            if (name.equals("id")) {
                parts[i] = pair[0] + "=" + URLEncoder.encode(realId, StandardCharsets.UTF_8);
                changed = true;
            }
        }
        return changed ? String.join("&", parts).getBytes(StandardCharsets.UTF_8) : body;
    }

    private static boolean wantsSuggestions(URI uri, Map<String, String> params, String term) {
        return uri.getPath().startsWith("/rest/search3")
                && !term.isBlank()
                && !term.equals("\"\"")
                && !params.getOrDefault("songCount", "20").equals("0")
                && params.getOrDefault("songOffset", "0").equals("0");
    }

    private void sendWithSuggestions(HttpExchange exchange, byte[] body, String term)
            throws IOException, InterruptedException {
        Map<String, List<String>> headers =
                forwardableHeaders(exchange.getRequestHeaders());
        headers.keySet().removeIf(name -> name.equalsIgnoreCase("accept-encoding"));

        HttpResponse<InputStream> response = forwardToNavidrome(exchange, body, headers);
        byte[] answer;
        try (InputStream in = response.body()) {
            answer = in.readAllBytes();
        }

        String type = response.headers().firstValue("content-type").orElse("");
        if (type.contains("json")) {
            try {
                answer = suggestions.addTo(answer, term);
                System.out.println("Added slskd suggestions for: " + term);
            } catch (IOException e) {
                System.err.println("Could not add slskd suggestions: " + e);
                // Still return Navidrome's original response.
            }
        }

        // The body may have changed, so do not forward its old length or compression headers.
        forwardableHeaders(response.headers().map()).forEach((name, values) -> {
            if (!name.equalsIgnoreCase("content-length")
                    && !name.equalsIgnoreCase("content-encoding")) {
                values.forEach(value -> exchange.getResponseHeaders().add(name, value));
            }
        });

        exchange.sendResponseHeaders(response.statusCode(),
                answer.length == 0 ? -1 : answer.length);
        if (answer.length > 0) {
            exchange.getResponseBody().write(answer);
        }
    }

    private HttpResponse<InputStream> forwardToNavidrome(
            HttpExchange exchange, byte[] body, Map<String, List<String>> headers)
            throws IOException, InterruptedException {
        return navidrome.forward(
                exchange.getRequestMethod(),
                pathAndQuery(exchange.getRequestURI()),
                headers,
                body
        );
    }

    /** Parameters from the URL (GET) and from the body (POST). */
    private static Map<String, String> params(URI uri, byte[] body) {
        Map<String, String> result = new HashMap<>();
        String query = uri.getRawQuery() == null ? "" : uri.getRawQuery();
        String all = query + "&" + new String(body, StandardCharsets.UTF_8);

        for (String param : all.split("&")) {
            String[] pair = param.split("=", 2);
            if (pair.length == 2 && (
                    pair[0].equals("query")
                            || pair[0].equals("id")
                            || pair[0].startsWith("song"))) {
                result.put(
                        URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
                        URLDecoder.decode(pair[1], StandardCharsets.UTF_8)
                );
            }
        }
        return result;
    }

    private void sendBack(HttpExchange exchange, HttpResponse<InputStream> response)
            throws IOException {
        try (InputStream body = response.body()) {
            forwardableHeaders(response.headers().map()).forEach((name, values) ->
                    values.forEach(value -> exchange.getResponseHeaders().add(name, value)));

            int status = response.statusCode();
            long length = response.headers().firstValueAsLong("content-length").orElse(-1);
            boolean isHead = exchange.getRequestMethod().equals("HEAD");

            if (isHead || status == 204 || status == 304 || length == 0) {
                if (isHead && length >= 0) {
                    exchange.getResponseHeaders().set("Content-Length", Long.toString(length));
                }
                exchange.sendResponseHeaders(status, -1);
            } else {
                exchange.sendResponseHeaders(status, Math.max(length, 0));
                body.transferTo(exchange.getResponseBody());
            }
        }
    }

    private static String pathAndQuery(URI uri) {
        String query = uri.getRawQuery();
        return uri.getRawPath() + (query == null ? "" : "?" + query);
    }

    private static Map<String, List<String>> forwardableHeaders(
            Map<String, List<String>> headers) {
        Map<String, List<String>> result = new HashMap<>();
        headers.forEach((name, values) -> {
            if (!name.startsWith(":")
                    && !SKIPPED_HEADERS.contains(name.toLowerCase())) {
                result.put(name, values);
            }
        });
        return result;
    }

    private static void sendBadGateway(HttpExchange exchange) {
        try {
            exchange.sendResponseHeaders(502, -1);
        } catch (IOException ignored) {
            // The response had already started, or the app disconnected.
        }
    }
}
