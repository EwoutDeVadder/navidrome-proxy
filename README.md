# Navidrome slskd proxy

A small proxy between your music app and [Navidrome](https://www.navidrome.org/).
When you search, it adds matching songs from Soulseek (through [slskd](https://github.com/slskd/slskd)),
marked `[SLSKD]`. Playing one downloads it into your library.

    music app  ->  proxy :9985  ->  Navidrome :4533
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
| `PORT` | no | `9985` | Port inside the container, configurable            |

## Docker Compose

    services:
        navidrome-proxy:
            build: https://github.com/EwoutDeVadder/navidrome-proxy.git#master
            container_name: navidrome-proxy
            restart: unless-stopped
            ports:
                - "9985:9985"
            environment:
                NAVIDROME_URL: http://navidrome:4533
                NAVIDROME_USER: ${NAVIDROME_USER}
                NAVIDROME_PASSWORD: ${NAVIDROME_PASSWORD}
                SLSKD_URL: http://slskd:5030
                SLSKD_API_KEY: ${SLSKD_API_KEY}

Build like any other container `docker compose up -d --build`.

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
