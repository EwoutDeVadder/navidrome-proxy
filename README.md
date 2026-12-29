# Navidrome slskd proxy

A small proxy between your music app and [Navidrome](https://www.navidrome.org/).
When you search, it adds matching songs from Soulseek (through [slskd](https://github.com/slskd/slskd)),
marked `[SLSKD]`. Playing one downloads it into your library.

    music app  ->  proxy :8080  ->  Navidrome :4533
                        |
                        +-------->  slskd :5030

- The app stays silent while the song downloads, then plays it automatically.
- Liking a suggestion or adding it to a playlist downloads it first.
- Everything else is passed on to Navidrome. Users keep their own login.

It works with apps that search through the Subsonic API.

### Adding it to an existing compose file

Copy the `navidrome-proxy` service (down below).

- The proxy, Navidrome and slskd share a Docker network.
- slskd downloads into a folder **inside Navidrome's music folder**.
- slskd has the same API key as the proxy.

## Settings

| Variable | Required | Default | Meaning                                            |
|---|---|---|----------------------------------------------------|
| `NAVIDROME_USER` | yes | | Navidrome **admin** account, used for library scans |
| `NAVIDROME_PASSWORD` | yes | | Its password                                       |
| `SLSKD_API_KEY` | yes | | slskd API key, 16 to 255 characters                |
| `NAVIDROME_URL` | no | `http://navidrome:4533` | Navidrome address, as seen from the proxy          |
| `SLSKD_URL` | no | `http://slskd:5030` | slskd address, as seen from the proxy              |
| `PORT` | no | `8080` | Port inside the container, configurable            |

## Docker Compose

    services:
        navidrome-proxy:
            build: https://github.com/EwoutDeVadder/navidrome-proxy.git#master
            container_name: navidrome-proxy
            restart: unless-stopped
            ports:
                - "8080:8080"
            environment:
                PORT: 8080
                NAVIDROME_URL: http://navidrome:4533
                NAVIDROME_USER: ${NAVIDROME_USER}
                NAVIDROME_PASSWORD: ${NAVIDROME_PASSWORD}
                SLSKD_URL: http://slskd:5030
                SLSKD_API_KEY: ${SLSKD_API_KEY}

Build like any other container `docker compose up -d --build`.

## Temporary songs (optional)

Songs you play but don't keep can be removed automatically.

- **Kept for good:** songs you like, rate or add to a playlist.
- **Removed:** other songs downloaded by the proxy, once they haven't been played for `TEMP_SONG_HOURS`.
- **Never touched:** files the proxy didn't download itself, including anything downloaded before you turned this on.

Add this to the `navidrome-proxy` service:

    environment:
        TEMP_SONG_HOURS: "24"
        CLEANUP_DRY_RUN: "true"
    volumes:
        - /path/to/slskd/downloads:/downloads
        - ./proxy-data:/data

Both folders must be writable by user `1000`: run `mkdir -p proxy-data && sudo chown 1000:1000 proxy-data`,
and run slskd with `user: "1000:1000"` (its existing files must be owned by that user too).

| Variable | Default | Meaning |
|---|---|---|
| `TEMP_SONG_HOURS` | off | Hours without being played before removal |
| `CLEANUP_DRY_RUN` | `true` | Only log what would be deleted. Set to `false` to really delete |
| `DOWNLOADS_DIR` | `/downloads` | slskd's download folder, as seen by the proxy |
| `DATA_DIR` | `/data` | Where the list of temporary songs is kept |

Start with the dry run and check the logs for `would delete`.

**Limits:** Navidrome doesn't show the admin other users' likes, so use the proxy (not Navidrome's own port)
when liking songs. Deleted songs can stay listed as missing in Navidrome.

## Good to know

- Anyone with a Navidrome login on this proxy can trigger downloads.
- Song and album lookups for suggestions are answered without a login. Do not expose more than needed.
- Restarting the proxy forgets suggestions; search again.
- Seeking is unreliable during the first play of a new song.
- Soulseek is a sharing network; consider sharing files in slskd. Only download what you are allowed to.

Logs: `docker compose logs -f navidrome-proxy`

## Might add in the future if requested

- A way to choose which profiles can or can't request songs

## Notice

Made with the help of AI tools such as Claude and ChatGPT.
