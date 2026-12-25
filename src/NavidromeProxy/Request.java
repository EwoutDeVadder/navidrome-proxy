
package NavidromeProxy;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

public class Request {
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private final String baseUrl;
    private final Map<String, String> defaultHeaders;

    public Request(String baseUrl, Map<String, String> defaultHeaders) {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.defaultHeaders = Map.copyOf(defaultHeaders);
    }

    public HttpResponse<String> get(String path, Map<String, String> query)
            throws IOException, InterruptedException {
        return send("GET", path, query, null);
    }

    public HttpResponse<String> postJson(String path, String json)
            throws IOException, InterruptedException {
        return send("POST", path, Map.of(), json);
    }

    private HttpResponse<String> send(
            String method, String path, Map<String, String> query, String json)
            throws IOException, InterruptedException {

        HttpRequest.Builder request = request(path, query)
                .timeout(Duration.ofSeconds(30));

        if (json != null) {
            request.header("Content-Type", "application/json");
        }

        request.method(method, json == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(json));

        return client.send(
                request.build(),
                HttpResponse.BodyHandlers.ofString()
        );
    }

    public HttpResponse<InputStream> stream(
            String path, Map<String, String> query)
            throws IOException, InterruptedException {
        return client.send(
                request(path, query).GET().build(),
                HttpResponse.BodyHandlers.ofInputStream()
        );
    }

    private HttpRequest.Builder request(
            String path, Map<String, String> query) {

        String params = query.entrySet().stream()
                .map(e -> encode(e.getKey()) + "=" + encode(e.getValue()))
                .collect(Collectors.joining("&"));

        String url = baseUrl + path
                + (params.isEmpty() ? "" : "?" + params);

        HttpRequest.Builder builder =
                HttpRequest.newBuilder(URI.create(url));

        defaultHeaders.forEach(builder::header);

        return builder;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    public HttpResponse<InputStream> forward(
            String method,
            String rawPathAndQuery,
            Map<String, List<String>> headers,
            byte[] body)
            throws IOException, InterruptedException {

        HttpRequest.Builder out = HttpRequest.newBuilder(
                URI.create(baseUrl + rawPathAndQuery)
        ).method(method, body.length == 0
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(body));

        headers.forEach((name, values) ->
                values.forEach(value -> out.header(name, value)));

        // Use this Request's configured authentication headers.
        defaultHeaders.forEach(out::setHeader);

        return client.send(
                out.build(),
                HttpResponse.BodyHandlers.ofInputStream()
        );
    }
}
