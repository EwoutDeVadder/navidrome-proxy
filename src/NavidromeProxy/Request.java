package NavidromeProxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** HTTP access to one service. */
public class Request {
    static final ObjectMapper JSON = new ObjectMapper();

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    /** For app requests: redirects are passed back to the app, not followed here. */
    private final HttpClient forwarder = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private final String baseUrl;
    private final Map<String, String> defaultHeaders;

    private final Map<String, String> defaultQuery;

    public Request(String baseUrl, Map<String, String> defaultHeaders) {
        this(baseUrl, defaultHeaders, Map.of());
    }

    /** defaultQuery is added to every getJson call, for example a Subsonic login. */
    public Request(String baseUrl, Map<String, String> defaultHeaders,
                   Map<String, String> defaultQuery) {
        this.defaultQuery = Map.copyOf(defaultQuery);
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.defaultHeaders = Map.copyOf(defaultHeaders);
    }

    /** The full address, for tools that fetch it themselves. */
    public String url(String pathAndQuery) {
        return baseUrl + pathAndQuery;
    }

    public JsonNode getJson(String path, Map<String, String> query)
            throws IOException, InterruptedException {
        Map<String, String> all = new HashMap<>(defaultQuery);
        all.putAll(query);
        String params = all.entrySet().stream()
                .map(e -> e.getKey() + "=" + encode(e.getValue()))
                .collect(Collectors.joining("&"));
        return sendJson("GET", params.isEmpty() ? path : path + "?" + params, null);
    }

    public JsonNode postJson(String path, Object body) throws IOException, InterruptedException {
        return sendJson("POST", path, JSON.writeValueAsString(body));
    }

    public JsonNode put(String path) throws IOException, InterruptedException {
        return sendJson("PUT", path, null);
    }

    public JsonNode delete(String path) throws IOException, InterruptedException {
        return sendJson("DELETE", path, null);
    }

    /** Passes an app's request on unchanged, using the app's own headers. */
    public HttpResponse<InputStream> forward(String method, String rawPathAndQuery,
                                             Map<String, List<String>> headers, byte[] body)
            throws IOException, InterruptedException {
        HttpRequest.Builder out = HttpRequest.newBuilder(URI.create(baseUrl + rawPathAndQuery))
                .method(method, body.length == 0
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(body));
        headers.forEach((name, values) -> values.forEach(value -> out.header(name, value)));
        return forwarder.send(out.build(), HttpResponse.BodyHandlers.ofInputStream());
    }

    static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private JsonNode sendJson(String method, String pathAndQuery, String json)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + pathAndQuery))
                .timeout(Duration.ofSeconds(30))
                .method(method, json == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(json));
        if (json != null) request.header("Content-Type", "application/json");
        defaultHeaders.forEach(request::header);

        HttpResponse<String> response =
                client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) {
            throw new IOException(baseUrl + " answered " + response.statusCode()
                    + ": " + response.body());
        }
        return response.body().isBlank() ? JSON.nullNode() : JSON.readTree(response.body());
    }
}