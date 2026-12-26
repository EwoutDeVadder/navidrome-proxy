package NavidromeProxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.transform.TransformerException;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.FutureTask;

/** Adds songs found on Soulseek (through slskd) to Navidrome's search3 answer. */
public class SongSuggestions {
    private static final int MAX_SUGGESTIONS = 15;
    private static final long TYPING_PAUSE_MILLIS = 700;
    private static final long CACHE_MILLIS = 10 * 60 * 1000;

    private final Request slskd;
    private final Map<String, Search> cache = new ConcurrentHashMap<>();
    private final Map<String, Song> suggested = new ConcurrentHashMap<>();
    private final ExecutorService workers = Executors.newCachedThreadPool();
    /** What each user searched for last. */
    private final Map<String, String> latestTerms = new ConcurrentHashMap<>();

    public record Song(String artist, String title, String album, String username,
                       String filename, long size, int bitRate, int duration,
                       String suffix, boolean freeSlot, int queue) {}

    private record Search(long startedAt, FutureTask<List<Song>> result) {}

    public SongSuggestions(Request slskd) {
        this.slskd = slskd;
    }

    /** The file behind a "slskd-..." ID, or null if unknown. */
    public Song lookUp(String id) {
        return suggested.get(id);
    }

    /** Works for search2 and search3, answered in JSON or XML. */
    public byte[] addTo(byte[] navidromeAnswer, String term, boolean xml, String user)
            throws IOException, InterruptedException {
        return xml ? addToXml(navidromeAnswer, term, user)
                : addToJson(navidromeAnswer, term, user);
    }

    private byte[] addToJson(byte[] answer, String term, String user) throws IOException, InterruptedException {
        JsonNode root = Request.JSON.readTree(answer);
        JsonNode response = root.path("subsonic-response");
        String key = response.has("searchResult2") ? "searchResult2" : "searchResult3";
        if (!(response.path(key) instanceof ObjectNode result)) return answer;

        ArrayNode songs = result.withArray("song");
        Set<String> seen = new HashSet<>();
        for (JsonNode song : songs) {
            seen.add(clean(song.path("title").asText() + " " + song.path("artist").asText()));
        }
        songs.addAll(newEntries(term, user, seen));
        return Request.JSON.writeValueAsBytes(root);
    }

    private byte[] addToXml(byte[] answer, String term, String user) throws IOException, InterruptedException {
        try {
            Document document = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                    .parse(new ByteArrayInputStream(answer));
            Node result = document.getElementsByTagName("searchResult3").item(0);
            if (result == null) result = document.getElementsByTagName("searchResult2").item(0);
            if (result == null) return answer;

            Set<String> seen = new HashSet<>();
            NodeList existing = document.getElementsByTagName("song");
            for (int i = 0; i < existing.getLength(); i++) {
                Element song = (Element) existing.item(i);
                seen.add(clean(song.getAttribute("title") + " " + song.getAttribute("artist")));
            }
            for (ObjectNode entry : newEntries(term, user, seen)) {
                Element song = document.createElementNS(result.getNamespaceURI(), "song");
                entry.fields().forEachRemaining(field ->
                        song.setAttribute(field.getKey(), field.getValue().asText()));
                result.appendChild(song);
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            TransformerFactory.newInstance().newTransformer()
                    .transform(new DOMSource(document), new StreamResult(bytes));
            return bytes.toByteArray();
        } catch (ParserConfigurationException | SAXException | TransformerException e) {
            throw new IOException("Could not edit the XML answer", e);
        }
    }

    private List<ObjectNode> newEntries(String term, String user, Set<String> seen)
            throws IOException, InterruptedException {
        List<ObjectNode> entries = new ArrayList<>();
        for (Song song : find(term, user)) {
            if (entries.size() == MAX_SUGGESTIONS) break;
            if (seen.add(clean(song.title() + " " + song.artist()))) entries.add(entry(song));
        }
        System.out.println("Added " + entries.size() + " slskd suggestions for: " + term);
        return entries;
    }

    /** The song as a Subsonic client expects it. */
    public ObjectNode entry(Song song) {
        // The same file always gets the same ID, also in later searches
        String file = song.username() + "|" + song.filename() + "|" + song.size();
        String id = "slskd-" + UUID.nameUUIDFromBytes(file.getBytes(StandardCharsets.UTF_8));
        suggested.put(id, song);

        return Request.JSON.createObjectNode()
                .put("id", id)
                .put("parent", id)
                .put("title", "[SLSKD] " + song.title() + " - " + song.artist())
                .put("artist", song.artist())
                .put("artistId", "slskd-artist-" + Integer.toHexString(clean(song.artist()).hashCode()))
                .put("album", song.album())
                .put("albumId", "slskd-album-" + Integer.toHexString(clean(song.album()).hashCode()))
                .put("duration", song.duration())
                .put("contentType", contentType(song.suffix()))
                .put("suffix", song.suffix())
                .put("size", song.size())
                .put("bitRate", song.bitRate())
                .put("path", "slskd/" + id + "." + song.suffix())
                .put("created", Instant.now().toString())
                .put("isDir", false)
                .put("isVideo", false)
                .put("type", "music");
    }

    /** A suggestion in the format of Navidrome's /api/song. */
    public ObjectNode nativeSong(String id) {
        Song song = suggested.get(id);
        ObjectNode node = entry(song);
        String artistId = node.path("artistId").asText();
        node.put("title", "[SLSKD] " + song.title())
                .put("albumArtist", song.artist())
                .put("albumArtistId", artistId)
                .put("createdAt", node.path("created").asText())
                .put("updatedAt", node.path("created").asText());
        addNativeDefaults(node);
        return node;
    }

    /** A made-up album in the format of Navidrome's /api/album, or null if unknown. */
    public ObjectNode nativeAlbum(String albumId) {
        for (Song song : suggested.values()) {
            ObjectNode node = entry(song);
            if (!albumId.equals(node.path("albumId").asText())) continue;

            String now = node.path("created").asText();
            ObjectNode album = Request.JSON.createObjectNode()
                    .put("id", albumId)
                    .put("name", song.album())
                    .put("artist", song.artist())
                    .put("artistId", node.path("artistId").asText())
                    .put("albumArtist", song.artist())
                    .put("albumArtistId", node.path("artistId").asText())
                    .put("songCount", 1)
                    .put("duration", song.duration())
                    .put("size", song.size())
                    .put("createdAt", now)
                    .put("updatedAt", now);
            addNativeDefaults(album);
            return album;
        }
        return null;
    }

    private static void addNativeDefaults(ObjectNode node) {
        node.putArray("genres");
        node.putObject("participants");
        node.putObject("tags");
        node.put("playCount", 0).put("rating", 0).put("starred", false)
                .put("compilation", false).put("year", 0);
    }

    /** Waits for typing to stop. Identical requests share one search. */
    private List<Song> find(String term, String user) throws IOException, InterruptedException {
        String key = clean(term);
        if (key.isEmpty()) return List.of();

        latestTerms.put(user, key);
        Thread.sleep(TYPING_PAUSE_MILLIS);
        if (!key.equals(latestTerms.get(user))) return List.of(); // the user typed on

        long now = System.currentTimeMillis();
        cache.values().removeIf(search -> now - search.startedAt() > CACHE_MILLIS);
        Search search = cache.computeIfAbsent(key,
                k -> new Search(now, new FutureTask<>(() -> searchSlskd(term, key))));
        workers.execute(search.result()); // does nothing if it already started

        try {
            // Apps give up on slow requests (Resonus after 15 seconds)
            List<Song> found = search.result().get(11, TimeUnit.SECONDS);
            if (found.isEmpty()) cache.remove(key, search);
            return found;
        } catch (TimeoutException e) {
            System.out.println("slskd is still searching, search again for: " + term);
            return List.of();
        } catch (ExecutionException e) {
            cache.remove(key, search);
            throw new IOException("slskd search failed", e.getCause());
        }
    }

    private List<Song> searchSlskd(String term, String key) throws IOException, InterruptedException {
        // In Soulseek a leading "-" excludes a word, so drop "artist - title" dashes
        String path = "/api/v0/searches/" + startSearch(term.replaceAll("(^|\\s)-+", " ").trim());

        // Results only become available once the search has finished
        if (!finished(path, key, 8)) {
            slskd.put(path); // stop it, which keeps what was found so far
            if (!latestTerms.containsValue(key)) return List.of(); // nobody wants it anymore
            finished(path, key, 2);
        }
        return rank(slskd.getJson(path + "/responses", Map.of()), term);
    }

    private synchronized String startSearch(String text) throws IOException, InterruptedException {
        return slskd.postJson("/api/v0/searches",
                        Map.of("searchText", text, "searchTimeout", 5000, "responseLimit", 100))
                .path("id").asText();
    }

    /** False on time-out, or as soon as every user has moved on to another search. */
    private boolean finished(String path, String key, int seconds) throws IOException, InterruptedException {
        for (int i = 0; i < seconds * 2 && latestTerms.containsValue(key); i++) {
            if (slskd.getJson(path, Map.of()).path("isComplete").asBoolean()) return true;
            Thread.sleep(500);
        }
        return false;
    }

    /** Best matches first: words in artist/title, then free slot, FLAC, bit rate, queue. */
    private static List<Song> rank(JsonNode responses, String term) {
        List<String> words = Arrays.asList(clean(term).split(" "));
        List<Song> songs = new ArrayList<>();

        for (JsonNode response : responses) {
            for (JsonNode file : response.path("files")) {
                String filename = file.path("filename").asText();
                String suffix = filename.substring(filename.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
                int bitRate = file.path("bitRate").asInt();
                boolean lossy = Set.of("mp3", "m4a", "ogg", "opus").contains(suffix);
                boolean goodQuality = suffix.equals("flac") || lossy && (bitRate == 0 || bitRate >= 192);

                // Every word must appear somewhere in folder or file name
                if (!goodQuality || !words.stream().allMatch(clean(filename)::contains)) continue;
                songs.add(parse(response, file, suffix));
            }
        }

        Comparator<Song> order = Comparator
                .<Song>comparingLong(song -> {
                    String name = clean(song.artist() + " " + song.title());
                    return -words.stream().filter(name::contains).count();
                })
                .thenComparing(song -> !song.freeSlot())
                .thenComparing(song -> !song.suffix().equals("flac"))
                .thenComparingInt(song -> -song.bitRate())
                .thenComparingInt(Song::queue);
        songs.sort(order);
        return songs;
    }

    /** Guesses the tags from paths such as Artist\Album\01 - Title.flac. */
    private static Song parse(JsonNode response, JsonNode file, String suffix) {
        String filename = file.path("filename").asText();
        String[] parts = filename.split("[\\\\/]");
        String name = parts[parts.length - 1];
        String stem = name.substring(0, Math.max(name.lastIndexOf('.'), 0))
                .replaceFirst("^((\\d{1,2}-)?\\d{1,3}\\s*[-._)]\\s*|\\d{2}\\s+)", "");
        List<String> segments = Arrays.stream(stem.split(" - "))
                .filter(segment -> !segment.matches("\\s*\\d+\\s*"))
                .toList();

        String album = parts.length >= 2 ? parts[parts.length - 2] : "Unknown";
        String artist = parts.length >= 3 ? parts[parts.length - 3] : album;
        if (segments.size() > 1) artist = segments.get(0);
        String title = segments.isEmpty() ? stem : segments.get(segments.size() - 1);

        return new Song(artist.trim(), title.trim(), album.trim(),
                response.path("username").asText(), filename, file.path("size").asLong(),
                file.path("bitRate").asInt(), file.path("length").asInt(), suffix,
                response.path("hasFreeUploadSlot").asBoolean(), response.path("queueLength").asInt());
    }

    /** Lower case, without accents or punctuation. */
    private static String clean(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}]+", " ")
                .trim();
    }

    private static String contentType(String suffix) {
        return switch (suffix) {
            case "flac" -> "audio/flac";
            case "mp3" -> "audio/mpeg";
            case "m4a" -> "audio/mp4";
            default -> "audio/ogg";
        };
    }
}