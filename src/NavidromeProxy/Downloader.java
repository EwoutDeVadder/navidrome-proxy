package NavidromeProxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Queues the exact slskd file selected from a search result and can wait for
 * slskd to report that the transfer has completed successfully.
 */
public class Downloader {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long DOWNLOAD_TIMEOUT_MILLIS = 15 * 60 * 1000L;
    private static final long POLL_INTERVAL_MILLIS = 1_000L;

    private final Request slskd;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Set<String> requested = ConcurrentHashMap.newKeySet();

    public Downloader(Request slskd) {
        this.slskd = slskd;
    }

    /** Returns immediately; retained for callers that only need to queue a file. */
    public void download(String username, String filename, long size) {
        String key = key(username, filename, size);
        if (!requested.add(key)) {
            return;
        }

        worker.submit(() -> {
            try {
                queueExactFile(username, filename, size);
            } catch (Exception e) {
                requested.remove(key);
                System.err.println("Could not queue slskd file: " + e);
            }
        });
    }

    /**
     * Queues the selected file once, then waits until slskd reports Succeeded
     * (or a terminal failure / timeout). This is used before asking Navidrome
     * to scan the library.
     */
    public boolean downloadAndWait(String username, String filename, long size)
            throws IOException, InterruptedException {
        String key = key(username, filename, size);
        if (requested.add(key)) {
            try {
                queueExactFile(username, filename, size);
            } catch (IOException | InterruptedException e) {
                requested.remove(key);
                throw e;
            }
        }

        long deadline = System.currentTimeMillis() + DOWNLOAD_TIMEOUT_MILLIS;
        String encodedUsername = encodePathSegment(username);
        String path = "/api/v0/transfers/downloads/" + encodedUsername;

        while (System.currentTimeMillis() < deadline) {
            JsonNode transfers = call(slskd.get(path, Map.of()));

            JsonNode directories = transfers.path("directories");

            if (directories.isArray()) {
                for (JsonNode directory : directories) {
                    JsonNode files = directory.path("files");

                    if (!files.isArray()) {
                        continue;
                    }

                    for (JsonNode transfer : files) {
                        if (!filename.equals(transfer.path("filename").asText())
                                || transfer.path("size").asLong(-1) != size) {
                            continue;
                        }

                        String state = transfer.path("state").asText("");

                        if (state.contains("Succeeded")
                                || state.contains("Completed")) {
                            return true;
                        }

                        if (state.contains("Cancelled")
                                || state.contains("TimedOut")
                                || state.contains("Errored")
                                || state.contains("Rejected")
                                || state.contains("Aborted")
                                || state.contains("Failed")) {
                            requested.remove(key);
                            System.err.println("slskd download failed: " + state
                                    + " for " + filename);
                            return false;
                        }
                    }
                }
            }

            Thread.sleep(POLL_INTERVAL_MILLIS);
        }

        requested.remove(key);
        System.err.println("Timed out waiting for slskd download: " + filename);
        return false;
    }

    private void queueExactFile(String username, String filename, long size)
            throws IOException, InterruptedException {
        String encodedUsername = encodePathSegment(username);
        String body = JSON.writeValueAsString(
                List.of(Map.of("filename", filename, "size", size))
        );

        call(slskd.postJson(
                "/api/v0/transfers/downloads/" + encodedUsername,
                body
        ));

        System.out.println("Queued from " + username + ": " + filename);
    }

    private static String key(String username, String filename, long size) {
        return username + "|" + filename + "|" + size;
    }

    private static String encodePathSegment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static JsonNode call(java.net.http.HttpResponse<String> response)
            throws IOException {
        if (response.statusCode() / 100 != 2) {
            throw new IOException("slskd answered " + response.statusCode()
                    + ": " + response.body());
        }
        return response.body().isBlank() ? JSON.nullNode() : JSON.readTree(response.body());
    }
}
