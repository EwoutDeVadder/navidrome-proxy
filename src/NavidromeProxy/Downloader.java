package NavidromeProxy;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Turns a suggestion into a real Navidrome song: download, scan, find. */
public class Downloader {
    private static final long DOWNLOAD_TIMEOUT_MILLIS = 15 * 60 * 1000;

    private final Request slskd, navidrome, navidromeAdmin;
    private final ExecutorService workers = Executors.newCachedThreadPool();
    /** One job per suggestion ID. A finished job holds the Navidrome song ID. */
    private final Map<String, Future<String>> jobs = new ConcurrentHashMap<>();

    public Downloader(Request slskd, Request navidrome, Request navidromeAdmin) {
        this.slskd = slskd;
        this.navidrome = navidrome;
        this.navidromeAdmin = navidromeAdmin;
    }

    /** The Navidrome ID if this suggestion is already in the library, otherwise null. */
    public String knownId(String suggestedId) throws InterruptedException {
        Future<String> job = jobs.get(suggestedId);
        try {
            return job != null && job.isDone() ? job.get() : null;
        } catch (ExecutionException e) {
            return null;
        }
    }

    /** Starts the download without waiting. A failed one is tried again. */
    public void start(String suggestedId, SongSuggestions.Song song) {
        jobs.compute(suggestedId, (id, job) -> job == null || job.isDone() && failed(job)
                ? workers.submit(() -> {
            try {
                return downloadAndIndex(song);
            } catch (Exception e) {
                System.err.println("Download failed: " + e);
                throw e;
            }
        })
                : job);
    }

    public boolean hasFailed(String suggestedId) {
        Future<String> job = jobs.get(suggestedId);
        return job != null && job.isDone() && failed(job);
    }

    private static boolean failed(Future<String> job) {
        try {
            job.get(); // only called when done, so this does not wait
            return false;
        } catch (ExecutionException e) {
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Downloads if needed and waits. Simultaneous requests share one job. */
    public String fetch(String suggestedId, SongSuggestions.Song song)
            throws IOException, InterruptedException {
        Future<String> job = jobs.computeIfAbsent(suggestedId,
                id -> workers.submit(() -> downloadAndIndex(song)));
        try {
            return job.get();
        } catch (ExecutionException e) {
            jobs.remove(suggestedId, job); // allow a retry
            throw new IOException("Could not get " + song.filename(), e.getCause());
        }
    }

    private String downloadAndIndex(SongSuggestions.Song song)
            throws IOException, InterruptedException {
        String transfers = "/api/v0/transfers/downloads/" + Request.encode(song.username());

        if (!"done".equals(state(transfers, song))) {
            slskd.postJson(transfers,
                    List.of(Map.of("filename", song.filename(), "size", song.size())));
            System.out.println("Queued from " + song.username() + ": " + song.filename());
            waitForDownload(transfers, song);
        }

        for (int attempt = 0; attempt < 60; attempt++) {
            if (attempt % 15 == 0) call(navidromeAdmin, "startScan", Map.of());
            Thread.sleep(2000);
            String id = findSongId(song, attempt % 5 == 0);
            if (id != null) {
                System.out.println("In library: " + song.title() + " (" + id + ")");
                return id;
            }
        }
        throw new IOException("Downloaded, but Navidrome did not index it");
    }

    private void waitForDownload(String transfers, SongSuggestions.Song song)
            throws IOException, InterruptedException {
        long deadline = System.currentTimeMillis() + DOWNLOAD_TIMEOUT_MILLIS;
        while (System.currentTimeMillis() < deadline) {
            String state = state(transfers, song);
            if ("done".equals(state)) return;
            if ("failed".equals(state)) throw new IOException("slskd reports a failed download");
            Thread.sleep(1000);
        }
        throw new IOException("Download timed out");
    }

    /** "done", "busy", "failed", or "none" if slskd has no such transfer. */
    private String state(String transfers, SongSuggestions.Song song)
            throws IOException, InterruptedException {
        JsonNode user;
        try {
            user = slskd.getJson(transfers, Map.of());
        } catch (IOException e) {
            if (e.getMessage() != null && e.getMessage().contains("answered 404")) return "none";
            throw e;
        }

        String result = "none";
        for (JsonNode directory : user.path("directories")) {
            for (JsonNode file : directory.path("files")) {
                if (!song.filename().equals(file.path("filename").asText())) continue;
                String state = file.path("state").asText(); // e.g. "Completed, Errored"
                if (state.contains("Succeeded")) return "done";
                if (!state.contains("Completed")) result = "busy";
                else if (result.equals("none")) result = "failed";
            }
        }
        return result;
    }

    /** Matches on exact file size, as file names and tags often differ. */
    private String findSongId(SongSuggestions.Song song, boolean wholeLibrary)
            throws IOException, InterruptedException {
        String id = searchBySize(song.title(), 0, song.size()).id();
        if (id != null || !wholeLibrary) return id;

        for (int offset = 0; ; offset += 500) {
            Page page = searchBySize("\"\"", offset, song.size());
            if (page.id() != null || page.count() < 500) return page.id();
        }
    }

    private record Page(String id, int count) {}

    private Page searchBySize(String query, int offset, long size)
            throws IOException, InterruptedException {
        JsonNode songs = call(navidrome, "search3", Map.of("query", query,
                "songCount", "500", "songOffset", Integer.toString(offset),
                "artistCount", "0", "albumCount", "0"))
                .path("searchResult3").path("song");
        for (JsonNode song : songs) {
            if (song.path("size").asLong() == size) {
                return new Page(song.path("id").asText(), songs.size());
            }
        }
        return new Page(null, songs.size());
    }

    private static JsonNode call(Request server, String method, Map<String, String> params)
            throws IOException, InterruptedException {
        Map<String, String> query = new java.util.HashMap<>(params);
        query.putAll(Map.of("f", "json", "v", "1.16.1", "c", "slskd-proxy"));
        JsonNode response = server.getJson("/rest/" + method + ".view", query)
                .path("subsonic-response");
        if (!"ok".equals(response.path("status").asText())) {
            throw new IOException("Navidrome " + method + " failed: " + response.path("error"));
        }
        return response;
    }
}