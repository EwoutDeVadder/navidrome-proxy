package NavidromeProxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Deletes songs the proxy downloaded that nobody kept. Only files on its own list
 * can ever be deleted, and in case of doubt a file stays.
 */
public class TempSongs {
    public record Entry(String path, long size, long modified, String username, String filename,
                        String id, String albumId, String artistId, long lastPlayed) {
        Entry played() {
            return new Entry(path, size, modified, username, filename, id, albumId, artistId,
                    System.currentTimeMillis());
        }

        /** True if the request names this song, its album or its artist. */
        boolean namedIn(String request) {
            return Stream.of(id, albumId, artistId)
                    .anyMatch(value -> !value.isEmpty() && request.contains(value));
        }
    }

    private final Path downloads, list;
    private final Duration keepFor;
    private final boolean dryRun;
    private final Request navidromeAdmin;
    private final Map<String, Entry> entries = new HashMap<>(); // by file path
    private Consumer<Entry> onDeleted = entry -> {};

    private TempSongs() {
        downloads = list = null;
        keepFor = null;
        dryRun = true;
        navidromeAdmin = null;
    }

    public static TempSongs disabled() {
        return new TempSongs();
    }

    public TempSongs(Path downloads, Path dataDir, Duration keepFor, boolean dryRun,
                     Request navidromeAdmin) throws IOException {
        this.downloads = downloads.toRealPath(); // fails if the folder isn't mounted
        this.list = dataDir.resolve("temp-songs.json");
        this.keepFor = keepFor;
        this.dryRun = dryRun;
        this.navidromeAdmin = navidromeAdmin;

        Files.createDirectories(dataDir);
        if (Files.exists(list)) { // a damaged list stops the start-up instead of being overwritten
            for (JsonNode node : Request.JSON.readTree(list.toFile())) {
                // Lists from an older version also held kept songs: those must not become deletable
                if (node.path("keep").asBoolean()) continue;
                ObjectNode fields = (ObjectNode) node;
                fields.remove("keep");
                Entry entry = Request.JSON.treeToValue(fields, Entry.class);
                entries.put(entry.path(), entry);
            }
        }
        save();
    }

    void start(Consumer<Entry> onDeleted) {
        if (list == null) return;
        this.onDeleted = onDeleted;
        System.out.println("Temporary songs are removed after " + keepFor.toMinutes() + " minutes"
                + (dryRun ? " (DRY RUN: nothing is deleted)" : ""));
        long every = Math.max(1, Math.min(300, keepFor.toSeconds() / 2));
        Executors.newSingleThreadScheduledExecutor()
                .scheduleWithFixedDelay(this::sweep, every, every, TimeUnit.SECONDS);
    }

    /** Files already there that look like this song. Call before downloading. */
    Set<Path> existing(SongSuggestions.Song song) throws IOException {
        Set<Path> found = new HashSet<>();
        if (list == null) return found;

        String name = song.filename().substring(
                Math.max(song.filename().lastIndexOf('\\'), song.filename().lastIndexOf('/')) + 1);
        int dot = name.lastIndexOf('.');
        // slskd adds _<number> when the name is taken
        Pattern pattern = Pattern.compile(Pattern.quote(name.substring(0, dot)) + "(_\\d+)?"
                + Pattern.quote(name.substring(dot)));

        Files.walkFileTree(downloads, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                if (attributes.isRegularFile() && attributes.size() == song.size()
                        && pattern.matcher(file.getFileName().toString()).matches()) {
                    found.add(file);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException error) {
                return FileVisitResult.CONTINUE;
            }
        });
        return found;
    }

    /** Lists the file this download created, if it can be told apart for certain. */
    void add(SongSuggestions.Song song, Set<Path> before, String id)
            throws IOException, InterruptedException {
        if (list == null) return;
        Set<Path> created = existing(song);
        created.removeAll(before);
        if (created.size() != 1) {
            System.out.println("Not marked as temporary (file not identified): " + song.filename());
            return;
        }
        Path file = created.iterator().next();
        JsonNode details = Downloader.call(navidromeAdmin, "getSong", Map.of("id", id)).path("song");
        synchronized (this) {
            entries.put(file.toString(), new Entry(file.toString(), Files.size(file),
                    Files.getLastModifiedTime(file).toMillis(), song.username(), song.filename(), id,
                    details.path("albumId").asText(), details.path("artistId").asText(),
                    System.currentTimeMillis()));
            save();
        }
    }

    /** The request plays something: restart the clock. */
    synchronized void played(String request) throws IOException {
        if (list == null) return;
        entries.replaceAll((path, entry) ->
                request.contains(entry.id()) ? entry.played() : entry);
        save();
    }

    /** The request likes, rates or adds something to a playlist: take it off the list for good. */
    synchronized void keep(String request) throws IOException {
        if (list == null) return;
        if (entries.values().removeIf(entry -> entry.namedIn(request))) save();
    }

    private boolean expired(Entry entry) {
        return System.currentTimeMillis() - entry.lastPlayed() > keepFor.toMillis();
    }

    private void sweep() {
        try {
            List<Entry> old;
            synchronized (this) {
                old = entries.values().stream().filter(this::expired).toList();
            }
            if (old.isEmpty()) return;

            Set<String> protectedIds = likedOrInPlaylists();
            boolean deleted = false;
            for (Entry entry : old) {
                if (protectedIds.contains(entry.id()) || protectedIds.contains(entry.albumId())
                        || protectedIds.contains(entry.artistId()) || rated(entry)) {
                    keep(entry.id());
                } else {
                    deleted |= delete(entry.path());
                }
            }
            if (deleted) Downloader.call(navidromeAdmin, "startScan", Map.of());
        } catch (Exception e) {
            System.err.println("Cleanup skipped, nothing more deleted: " + e);
        }
    }

    /** What Navidrome shows the admin: own likes and everyone's playlists. */
    private Set<String> likedOrInPlaylists() throws IOException, InterruptedException {
        Set<String> ids = new HashSet<>();
        JsonNode starred = Downloader.call(navidromeAdmin, "getStarred2", Map.of()).path("starred2");
        for (String kind : new String[]{"song", "album", "artist"}) {
            starred.path(kind).forEach(item -> ids.add(item.path("id").asText()));
        }
        JsonNode playlists = Downloader.call(navidromeAdmin, "getPlaylists", Map.of())
                .path("playlists").path("playlist");
        for (JsonNode playlist : playlists) {
            Downloader.call(navidromeAdmin, "getPlaylist", Map.of("id", playlist.path("id").asText()))
                    .path("playlist").path("entry")
                    .forEach(song -> ids.add(song.path("id").asText()));
        }
        return ids;
    }

    /** Also true when Navidrome can't tell, so that the file stays. */
    private boolean rated(Entry entry) throws InterruptedException {
        try {
            return Downloader.call(navidromeAdmin, "getSong", Map.of("id", entry.id()))
                    .path("song").path("userRating").asInt() > 0;
        } catch (IOException e) {
            System.err.println("Keeping " + entry.path() + ": " + e.getMessage());
            return true;
        }
    }

    private synchronized boolean delete(String path) throws IOException {
        Entry entry = entries.get(path);
        if (entry == null || !expired(entry)) return false; // played or kept in the meantime

        Path file = Path.of(path);
        boolean unchanged = Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                && file.toRealPath().startsWith(downloads)
                && Files.size(file) == entry.size()
                && Files.getLastModifiedTime(file).toMillis() == entry.modified();
        if (!unchanged) { // gone, moved or edited: not ours to delete anymore
            entries.remove(path);
            save();
            return false;
        }
        if (dryRun) {
            System.out.println("DRY RUN, would delete: " + path);
            return false;
        }
        Files.delete(file);
        System.out.println("Deleted temporary song: " + path);
        entries.remove(path);
        save();
        Path folder = file.getParent();
        if (!folder.equals(downloads)) {
            try (var content = Files.list(folder)) {
                if (content.findAny().isEmpty()) Files.delete(folder); // only an empty folder
            }
        }
        onDeleted.accept(entry);
        return true;
    }

    private synchronized void save() throws IOException {
        Path temporary = list.resolveSibling("temp-songs.json.tmp");
        Request.JSON.writeValue(temporary.toFile(), new ArrayList<>(entries.values()));
        Files.move(temporary, list, StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
    }
}