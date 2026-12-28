package NavidromeProxy;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Receives requests from music apps and forwards them to Navidrome. */
public class NavidromeProxy {
    /** Headers that belong to one connection and must not be passed on. */
    private static final Set<String> SKIPPED_HEADERS = Set.of(
            "connection", "content-length", "expect", "host", "upgrade",
            "transfer-encoding", "keep-alive", "te", "trailer");

    private static final Pattern SUGGESTED_ID =
            Pattern.compile("slskd-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");

    /** Actions that only work on a song that is really in the library. */
    private static final Pattern NEEDS_REAL_SONG = Pattern.compile(
            "/rest/(stream|download|star|setRating|createPlaylist|updatePlaylist)(\\.view)?"
                    + "|/api/playlist/[^/]+/tracks");

    /** About one second of silent MP3 (44.1 kHz stereo, 128 kbps). */
    private static final byte[] SILENT_SECOND = silentMp3(38);

    private final Request navidrome;
    private final SongSuggestions suggestions;
    private final Downloader downloader;
    private final TempSongs tempSongs;

    /**
     * @param navidrome      used for forwarding and for searching the library
     * @param navidromeAdmin used for starting library scans
     * @param slskd          the slskd API
     */
    public NavidromeProxy(Request navidrome, Request navidromeAdmin, Request slskd) {
        this(navidrome, navidromeAdmin, slskd, TempSongs.disabled());
    }

    public NavidromeProxy(Request navidrome, Request navidromeAdmin, Request slskd,
                          TempSongs tempSongs) {
        this.tempSongs = tempSongs;
        this.navidrome = navidrome;
        this.suggestions = new SongSuggestions(slskd);
        this.downloader = new Downloader(slskd, navidrome, navidromeAdmin, tempSongs);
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
                byte[] body = exchange.getRequestBody().readAllBytes(); // can only be read once
                Map<String, String> params = params(exchange.getRequestURI(), body);
                String term = params.getOrDefault("query", "");

                // Never act on a suggestion for someone Navidrome doesn't accept
                if (mentionsSuggestion(exchange, body) && !isLoggedIn(exchange, body)) {
                    sendBack(exchange, navidrome.forward(exchange.getRequestMethod(),
                            pathAndQuery(exchange.getRequestURI()),
                            forwardableHeaders(exchange.getRequestHeaders()), body));
                    return; // unchanged, so Navidrome rejects it itself
                }

                if (answeredForSuggestion(exchange, body, params)) return;

                if (wantsSuggestions(exchange.getRequestURI(), params, term)) {
                    sendWithSuggestions(exchange, body, term);
                } else if (isUnfetched("stream", exchange.getRequestURI(), params)) {
                    streamWhenReady(exchange, body, params.get("id"));
                } else if (isUnfetched("scrobble", exchange.getRequestURI(), params)) {
                    sendOk(exchange, params, null); // the silence is not a play
                } else if (isUnfetched("getSong", exchange.getRequestURI(), params)) {
                    sendOk(exchange, params, suggestions.entry(suggestions.lookUp(params.get("id"))));
                } else {
                    forwardWithRealIds(exchange, body);
                }
            } catch (IOException e) {
                System.err.println("Proxy error: " + e
                        + (e.getCause() == null ? "" : " caused by " + e.getCause()));
                sendBadGateway(exchange);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                sendBadGateway(exchange);
            }
        }
    }

    /** A call about a suggested song that is not in the library yet. */
    private boolean isUnfetched(String method, URI uri, Map<String, String> params)
            throws InterruptedException {
        String id = params.getOrDefault("id", "");
        return uri.getPath().matches("/rest/" + method + "(\\.view)?")
                && suggestions.lookUp(id) != null && downloader.knownId(id) == null;
    }

    private static boolean mentionsSuggestion(HttpExchange exchange, byte[] body) {
        String request = pathAndQuery(exchange.getRequestURI())
                + "&" + new String(body, StandardCharsets.UTF_8);
        return SUGGESTED_ID.matcher(request).find() || request.startsWith("/api/album/slskd-album-");
    }

    /** Asks Navidrome, using only the caller's own login. */
    private boolean isLoggedIn(HttpExchange exchange, byte[] body)
            throws IOException, InterruptedException {
        Map<String, List<String>> headers = forwardableHeaders(exchange.getRequestHeaders());
        headers.keySet().removeIf(name -> name.equalsIgnoreCase("content-type")
                || name.equalsIgnoreCase("accept-encoding") || name.equalsIgnoreCase("range"));

        boolean nativeApi = exchange.getRequestURI().getPath().startsWith("/api/");
        String check = "/api/song?_start=0&_end=1"; // Feishin: the login is in a header
        if (!nativeApi) {
            String login = (exchange.getRequestURI().getRawQuery() + "&"
                    + new String(body, StandardCharsets.UTF_8));
            login = Arrays.stream(login.split("&"))
                    .filter(param -> param.matches("(u|p|t|s|v|c|apiKey|jwt)=.*"))
                    .collect(Collectors.joining("&"));
            check = "/rest/ping.view?f=json&" + login;
        }

        HttpResponse<InputStream> response = navidrome.forward("GET", check, headers, new byte[0]);
        try (InputStream in = response.body()) {
            if (response.statusCode() != 200) return false;
            return nativeApi || Request.JSON.readTree(in)
                    .path("subsonic-response").path("status").asText().equals("ok");
        }
    }

    /** Feishin also asks about suggestions in ways Navidrome answers with "data not found". */
    private boolean answeredForSuggestion(HttpExchange exchange, byte[] body,
                                          Map<String, String> params)
            throws IOException, InterruptedException {
        String path = exchange.getRequestURI().getPath();

        if (path.startsWith("/rest/reportPlayback")) {
            Matcher id = SUGGESTED_ID.matcher(pathAndQuery(exchange.getRequestURI())
                    + "&" + new String(body, StandardCharsets.UTF_8));
            if (!id.find() || downloader.knownId(id.group()) != null) return false;
            sendOk(exchange, params, null);
            return true;
        }
        if (!exchange.getRequestMethod().equals("GET")) return false;

        ObjectNode answer = null;
        if (path.startsWith("/api/song/")) {
            String id = path.substring("/api/song/".length());
            if (suggestions.lookUp(id) != null && downloader.knownId(id) == null) {
                answer = suggestions.nativeSong(id);
            }
        } else if (path.startsWith("/api/album/slskd-album-")) {
            answer = suggestions.nativeAlbum(path.substring("/api/album/".length()));
        }
        if (answer == null) return false;
        send(exchange, "application/json", answer.toString());
        return true;
    }

    /** Sends silence while downloading, then the song itself in the same stream. */
    private void streamWhenReady(HttpExchange exchange, byte[] body, String id)
            throws IOException, InterruptedException {
        downloader.start(id, suggestions.lookUp(id));

        exchange.getResponseHeaders().set("Content-Type", "audio/mpeg");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        if (exchange.getRequestMethod().equals("HEAD")) {
            exchange.sendResponseHeaders(200, -1);
            return;
        }
        exchange.sendResponseHeaders(200, 0); // 0 = length unknown

        OutputStream out = exchange.getResponseBody();
        SongSuggestions.Song song = suggestions.lookUp(id);
        play(out, speak("Downloading your song."));

        String realId;
        for (int second = 1; (realId = downloader.knownId(id)) == null; second++) {
            if (downloader.hasFailed(id)) {
                play(out, speak("Sorry, the download failed. Please try another result."));
                return; // ends the track
            }
            play(out, second % 20 == 0 ? speak(downloader.progress(song)) : SILENT_SECOND);
        }
        sendAsMp3(exchange, body, id, realId);
    }

    /** Sends audio at playing speed, so the app doesn't buffer far ahead. */
    private static void play(OutputStream out, byte[] mp3)
            throws IOException, InterruptedException {
        out.write(mp3);
        out.flush();
        Thread.sleep(mp3.length / 16); // 128 kbps is 16 bytes per millisecond
    }

    /** Spoken text in the same MP3 format as the silence; silence if that fails. */
    private static byte[] speak(String text) throws InterruptedException {
        try {
            List<Process> pipeline = ProcessBuilder.startPipeline(List.of(
                    new ProcessBuilder("espeak-ng", "-s", "150", "--stdout", text)
                            .redirectError(ProcessBuilder.Redirect.DISCARD),
                    new ProcessBuilder("ffmpeg", "-v", "quiet", "-i", "pipe:0",
                            "-ar", "44100", "-ac", "2", "-b:a", "128k",
                            "-write_xing", "0", "-id3v2_version", "0", "-f", "mp3", "-")
                            .redirectError(ProcessBuilder.Redirect.DISCARD)));
            byte[] mp3 = pipeline.get(1).getInputStream().readAllBytes();
            return mp3.length == 0 ? SILENT_SECOND : mp3;
        } catch (IOException e) {
            System.err.println("Cannot speak, is espeak-ng installed? " + e.getMessage());
            return SILENT_SECOND;
        }
    }

    /** ffmpeg converts the song to the same kind of MP3 as the silence. */
    private void sendAsMp3(HttpExchange exchange, byte[] body, String id, String realId)
            throws IOException {
        // The app's own login, from the URL or the form body. format=raw: the original file
        String query = exchange.getRequestURI().getRawQuery();
        String params = (query == null ? "" : query) + "&" + new String(body, StandardCharsets.UTF_8);
        params = params.replaceAll("(^|&)(format|maxBitRate|timeOffset)=[^&]*", "")
                .replace(id, realId);
        String source = navidrome.url("/rest/stream.view?" + params + "&format=raw");

        Process ffmpeg = new ProcessBuilder("ffmpeg", "-v", "quiet", "-i", source,
                "-map", "0:a:0", "-ar", "44100", "-ac", "2", "-b:a", "192k",
                "-write_xing", "0", "-id3v2_version", "0", "-f", "mp3", "-")
                .redirectError(ProcessBuilder.Redirect.DISCARD) // could show the login
                .start();
        try (InputStream song = ffmpeg.getInputStream()) {
            song.transferTo(exchange.getResponseBody());
        } finally {
            ffmpeg.destroy(); // also when the app skips
        }
    }

    private static byte[] silentMp3(int frames) {
        byte[] audio = new byte[417 * frames];
        for (int start = 0; start < audio.length; start += 417) {
            audio[start] = (byte) 0xFF; // frame header; an all-zero frame is silent
            audio[start + 1] = (byte) 0xFB;
            audio[start + 2] = (byte) 0x90;
        }
        return audio;
    }

    /** A successful Subsonic answer, in the format the app asked for. */
    private void sendOk(HttpExchange exchange, Map<String, String> params, ObjectNode song)
            throws IOException {
        boolean json = params.getOrDefault("f", "xml").startsWith("json");
        String answer;
        if (json) {
            answer = "{\"subsonic-response\":{\"status\":\"ok\",\"version\":\"1.16.1\""
                    + (song == null ? "" : ",\"song\":" + song) + "}}";
        } else {
            StringBuilder xml = new StringBuilder("<subsonic-response "
                    + "xmlns=\"http://subsonic.org/restapi\" status=\"ok\" version=\"1.16.1\">");
            if (song != null) {
                xml.append("<song");
                song.fields().forEachRemaining(field -> xml.append(' ').append(field.getKey())
                        .append("=\"").append(field.getValue().asText().replace("&", "&amp;")
                                .replace("<", "&lt;").replace("\"", "&quot;")).append('"'));
                xml.append("/>");
            }
            answer = xml.append("</subsonic-response>").toString();
        }
        send(exchange, json ? "application/json" : "application/xml", answer);
    }

    private static void send(HttpExchange exchange, String type, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    /** Forwards a request, swapping suggestion IDs for Navidrome IDs wherever they appear. */
    private void forwardWithRealIds(HttpExchange exchange, byte[] body)
            throws IOException, InterruptedException {
        URI uri = exchange.getRequestURI();
        boolean download = NEEDS_REAL_SONG.matcher(uri.getPath()).matches();

        String target = replaceIds(pathAndQuery(uri), download);
        String form = new String(body, StandardCharsets.UTF_8);
        if (form.contains("slskd-")) {
            body = replaceIds(form, download).getBytes(StandardCharsets.UTF_8);
        }

        trackUse(exchange, target + "&" + new String(body, StandardCharsets.UTF_8));

        sendBack(exchange, navidrome.forward(exchange.getRequestMethod(), target,
                forwardableHeaders(exchange.getRequestHeaders()), body));
    }

    /** Tells the cleanup what gets played and what the user wants to keep. */
    private void trackUse(HttpExchange exchange, String request) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if (path.matches("/rest/(star|setRating|createPlaylist|updatePlaylist)(\\.view)?")
                || path.startsWith("/api/playlist") && exchange.getRequestMethod().equals("POST")) {
            tempSongs.keep(request);
        } else if (path.matches("/rest/(stream|download|scrobble|reportPlayback)(\\.view)?")) {
            tempSongs.played(request);
        }
    }

    private String replaceIds(String text, boolean download)
            throws IOException, InterruptedException {
        Matcher matcher = SUGGESTED_ID.matcher(text);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            String id = matcher.group();
            String realId = downloader.knownId(id);
            SongSuggestions.Song song = suggestions.lookUp(id);
            if (realId == null && download && song != null) {
                realId = downloader.fetch(id, song);
            }
            matcher.appendReplacement(result,
                    Matcher.quoteReplacement(realId == null ? id : realId));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    private static boolean wantsSuggestions(URI uri, Map<String, String> params, String term) {
        return uri.getPath().matches("/rest/search[23](\\.view)?")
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

        HttpResponse<InputStream> response = navidrome.forward(exchange.getRequestMethod(),
                pathAndQuery(exchange.getRequestURI()), headers, body);
        byte[] answer;
        try (InputStream in = response.body()) {
            answer = in.readAllBytes();
        }

        String type = response.headers().firstValue("content-type").orElse("");
        if (type.contains("json") || type.contains("xml")) {
            try {
                answer = suggestions.addTo(answer, term, type.contains("xml"), user(exchange, body));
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

    private static String user(HttpExchange exchange, byte[] body) {
        Map<String, String> params = params(exchange.getRequestURI(), body);
        return params.getOrDefault("u", params.getOrDefault("apiKey", ""));
    }

    /** Parameters from the URL (GET) and from the body (POST). */
    private static Map<String, String> params(URI uri, byte[] body) {
        Map<String, String> result = new HashMap<>();
        String query = uri.getRawQuery() == null ? "" : uri.getRawQuery();
        String all = query + "&" + new String(body, StandardCharsets.UTF_8);

        for (String param : all.split("&")) {
            String[] pair = param.split("=", 2);
            if (pair.length == 2 && (Set.of("query", "id", "f", "u", "apiKey").contains(pair[0]) || pair[0].startsWith("song"))) {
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