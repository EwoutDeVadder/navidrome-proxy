package NavidromeProxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class SongSuggestions {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_SUGGESTIONS = 5;
    private static final long CACHE_MILLIS = 30_000L;
    private static final int MAX_CACHE_ENTRIES = 256;

    private final Request slskd;
    private final Map<String, CacheEntry> cache = new ConcurrentHashMap<>();
    private final Map<String, Song> suggested = new ConcurrentHashMap<>();

    public record Song(
            String artist,
            String title,
            String album,
            String username,
            String filename,
            long size,
            int bitRate,
            int duration,
            String suffix
    ) {}

    private record Candidate(
            String username,
            String filename,
            long size,
            boolean freeSlot,
            boolean flac,
            int bitRate,
            int queue,
            String artist,
            String title,
            String album,
            int duration,
            String suffix
    ) {}

    private record CacheEntry(long createdAt, List<Candidate> candidates) {}

    public SongSuggestions(Request slskd) {
        this.slskd = slskd;
    }

    /** The file behind a generated "slskd-..." ID, or null if unknown. */
    public Song lookUp(String id) {
        return suggested.get(id);
    }

    public byte[] addTo(byte[] navidromeAnswer, String term)
            throws IOException, InterruptedException {
        JsonNode root = JSON.readTree(navidromeAnswer);
        JsonNode response = root.path("subsonic-response").path("searchResult3");
        if (!(response instanceof ObjectNode result)) {
            return navidromeAnswer;
        }

        ArrayNode songs = result.withArray("song");
        Set<String> seen = new HashSet<>();

        for (JsonNode song : songs) {
            seen.add(normalize(song.path("title").asText()) + "|"
                    + normalize(song.path("artist").asText()));
        }

        int added = 0;
        for (Candidate candidate : find(term)) {
            String duplicateKey = normalize(candidate.title()) + "|"
                    + normalize(candidate.artist());
            if (!seen.add(duplicateKey)) {
                continue;
            }

            String id = "slskd-" + UUID.randomUUID();
            Song song = new Song(
                    candidate.artist(),
                    candidate.title(),
                    candidate.album(),
                    candidate.username(),
                    candidate.filename(),
                    candidate.size(),
                    candidate.bitRate(),
                    candidate.duration(),
                    candidate.suffix()
            );
            suggested.put(id, song);

            String artistId = "slskd-artist-" + Integer.toUnsignedString(
                    normalize(candidate.artist()).hashCode(), 16);
            String albumId = "slskd-album-" + Integer.toUnsignedString(
                    (normalize(candidate.artist()) + "|" + normalize(candidate.album())).hashCode(), 16);

            songs.addObject()
                    .put("id", id)
                    .put("parent", id)
                    .put("title", "[SLSKD] " + candidate.title() + " - " + candidate.artist())
                    .put("artist", candidate.artist())
                    .put("artistId", artistId)
                    .put("album", candidate.album())
                    .put("albumId", albumId)
                    .put("duration", candidate.duration())
                    .put("contentType", contentType(candidate.suffix()))
                    .put("suffix", candidate.suffix())
                    .put("size", candidate.size())
                    .put("bitRate", candidate.bitRate())
                    .put("path", "slskd/" + id + "." + candidate.suffix())
                    .put("created", Instant.now().toString())
                    .put("isDir", false)
                    .put("isVideo", false)
                    .put("type", "music");

            if (++added >= MAX_SUGGESTIONS) {
                break;
            }
        }

        return JSON.writeValueAsBytes(root);
    }

    /**
     * Runs one slskd search per term during the cache window. This method is
     * synchronized so simultaneous identical requests do not start duplicate
     * searches.
     */
    private synchronized List<Candidate> find(String term)
            throws IOException, InterruptedException {
        String key = normalize(term);
        CacheEntry cached = cache.get(key);
        long now = System.currentTimeMillis();

        if (cached != null && now - cached.createdAt() < CACHE_MILLIS) {
            return cached.candidates();
        }

        JsonNode created = call(slskd.postJson(
                "/api/v0/searches",
                JSON.writeValueAsString(Map.of("searchText", term))
        ));

        String searchId = created.path("id").asText("");
        if (searchId.isBlank()) {
            throw new IOException("slskd did not return a search ID: " + created);
        }

        String searchPath = "/api/v0/searches/" + searchId;
        boolean complete = false;

        // slskd searches are asynchronous. Stop waiting after about 30 seconds.
        for (int attempt = 0; attempt < 5; attempt++) {
            JsonNode status = call(slskd.get(searchPath, Map.of()));
            if (status.path("isComplete").asBoolean(false)) {
                complete = true;
                break;
            }
            Thread.sleep(1_000L);
        }

        if (!complete) {
            // Fetch whatever responses have arrived rather than blocking forever.
            System.out.println("slskd search timed out; using available responses for: " + term);
        }

        JsonNode responses = call(slskd.get(searchPath + "/responses", Map.of()));
        List<Candidate> candidates = extractCandidates(responses, term);

        cache.put(key, new CacheEntry(now, List.copyOf(candidates)));
        if (cache.size() > MAX_CACHE_ENTRIES) {
            cache.entrySet().removeIf(entry ->
                    now - entry.getValue().createdAt() >= CACHE_MILLIS);
            if (cache.size() > MAX_CACHE_ENTRIES) {
                cache.clear();
            }
        }

        return candidates;
    }

    private static List<Candidate> extractCandidates(JsonNode responses, String searchTerm) {
        List<Candidate> candidates = new ArrayList<>();

        if (!responses.isArray()) {
            return candidates;
        }

        for (JsonNode response : responses) {
            String username = response.path("username").asText("");
            if (username.isBlank()) {
                continue;
            }

            for (JsonNode file : response.path("files")) {
                String filename = file.path("filename").asText("");
                if (filename.isBlank()) {
                    continue;
                }

                String normalizedPath = filename.replace('\\', '/');
                String basename = normalizedPath.substring(normalizedPath.lastIndexOf('/') + 1);
                int dot = basename.lastIndexOf('.');
                if (dot <= 0 || dot == basename.length() - 1) {
                    continue;
                }

                String suffix = basename.substring(dot + 1).toLowerCase(Locale.ROOT);
                boolean flac = suffix.equals("flac");
                int bitRate = file.path("bitRate").asInt(0);
                boolean goodMp3 = suffix.equals("mp3") && bitRate >= 320;

                // Retain the quality filter from the previous implementation.
                if (!flac && !goodMp3) {
                    continue;
                }

                long size = file.path("size").asLong(0);
                if (size <= 0) {
                    continue;
                }

                ParsedName parsed = parseName(normalizedPath);
                if (parsed.title().isBlank()) {
                    continue;
                }

                // Require at least one meaningful search token in the path/title.
                String searchable = normalizedPath.toLowerCase(Locale.ROOT);
                List<String> searchWords = words(searchTerm);
                if (!searchWords.isEmpty()
                        && searchWords.stream().noneMatch(searchable::contains)) {
                    continue;
                }

                candidates.add(new Candidate(
                        username,
                        filename,
                        size,
                        response.path("hasFreeUploadSlot").asBoolean(false),
                        flac,
                        bitRate,
                        response.path("queueLength").asInt(Integer.MAX_VALUE),
                        parsed.artist(),
                        parsed.title(),
                        parsed.album(),
                        file.path("length").asInt(0),
                        suffix
                ));
            }
        }

        candidates.sort(Comparator
                .comparing(Candidate::freeSlot).reversed()
                .thenComparing(Candidate::flac, Comparator.reverseOrder())
                .thenComparingInt(Candidate::queue));

        return candidates;
    }

    /**
     * Filename parsing is necessarily heuristic: Soulseek results are file
     * paths, not guaranteed structured artist/title metadata.
     */
    private static ParsedName parseName(String path) {
        String[] parts = path.split("/");
        String basename = parts[parts.length - 1];
        int dot = basename.lastIndexOf('.');
        String stem = dot > 0 ? basename.substring(0, dot) : basename;
        stem = stem.replaceFirst("(?i)^\\s*\\d{1,3}\\s*[-._ ]+\\s*", "").trim();

        String artist = "Unknown";
        String title = stem;

        int separator = stem.indexOf(" - ");
        if (separator > 0 && separator < stem.length() - 3) {
            artist = stem.substring(0, separator).trim();
            title = stem.substring(separator + 3).trim();
        } else if (parts.length >= 2) {
            // Fallback: use the immediate parent directory as the artist guess.
            artist = parts[parts.length - 2].trim();
        }

        String album = parts.length >= 2 ? parts[parts.length - 2] : "Unknown";
        if (album.isBlank()) album = "Unknown";
        if (artist.isBlank()) artist = "Unknown";

        return new ParsedName(artist, title, album);
    }

    private record ParsedName(String artist, String title, String album) {}

    private static List<String> words(String text) {
        List<String> result = new ArrayList<>();
        for (String word : text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) {
            if (word.length() > 1) result.add(word);
        }
        return result;
    }

    private static String normalize(String text) {
        return text == null ? "" : text.toLowerCase(Locale.ROOT).trim();
    }

    private static String contentType(String suffix) {
        return switch (suffix.toLowerCase(Locale.ROOT)) {
            case "flac" -> "audio/flac";
            case "mp3" -> "audio/mpeg";
            default -> "application/octet-stream";
        };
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
