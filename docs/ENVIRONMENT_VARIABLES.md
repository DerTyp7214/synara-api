# Environment Variables Documentation

This document describes the environment variables used by the Synara API and Proxy, based on the `application.yaml` configuration.

## Getting Started

You can define these variables in a `.env` file in the root of the project. An example file is provided in [`example.env`](../example.env).

Most variables have sensible defaults and are **optional**. Only variables without a default value in `application.yaml` (no `:` suffix) are strictly required to be provided by the environment.

### Default Precedence

1. **Environment Variables**: Any variable set in your environment (or `.env` file) takes highest precedence.
2. **Docker Defaults**: If running via Docker, variables set in the `Dockerfile` override standalone defaults.
3. **Standalone Defaults**: The default values defined in `application.yaml` are used if no other value is provided.

## Covers

| Variable | Description | Required | Default (Standalone) | Default (Docker) |
|:---|:---|:---:|:---|:---|
| `COVER_AUTO_DEBOUNCE_SECONDS` | Seconds to wait after the last content change before regenerating a cover. | No | `30` | - |
| `COVER_AUTO_GENERATE` | Whether covers are generated automatically for playlists and collections without one. | No | `true` | - |
| `COVER_NSFW_PACKS_ENABLED` | Whether NSFW cover asset packs may be used when a request opts in. | No | `false` | - |

## Credential Server

| Variable | Description | Required | Default (Standalone) | Default (Docker) |
|:---|:---|:---:|:---|:---|
| `CREDENTIAL_SERVER_ADMIN_KEY` | Admin key of the credential server. The credential server requires it as X-Admin-Key for its admin routes and answers 503 while it is unset. A Synara server uses the same variable to manage a connected credential server. | No | - | - |
| `CREDENTIAL_SERVER_CLIENT_ID` | Client id this Synara server uses to authenticate at the credential server. | No | - | - |
| `CREDENTIAL_SERVER_CLIENT_SECRET` | Client secret belonging to CREDENTIAL_SERVER_CLIENT_ID. | No | - | - |
| `CREDENTIAL_SERVER_DB_DRIVER` | JDBC driver of the credential server database. Use org.postgresql.Driver for PostgreSQL. | No | `org.sqlite.JDBC` | - |
| `CREDENTIAL_SERVER_DB_PASSWORD` | Database password of the credential server (PostgreSQL only). | No | - | - |
| `CREDENTIAL_SERVER_DB_URL` | JDBC URL of the credential server database. | No | `jdbc:sqlite:credentials.db` | - |
| `CREDENTIAL_SERVER_DB_USER` | Database user of the credential server (PostgreSQL only). | No | - | - |
| `CREDENTIAL_SERVER_ISSUER` | Issuer claim of the tokens signed by the credential server. | No | `synara-credentials` | - |
| `CREDENTIAL_SERVER_KEY_FILE` | Path of the generated master key file, used when no master key is set. | No | `master.key` | - |
| `CREDENTIAL_SERVER_MASTER_KEY` | Master key that encrypts the stored credentials and signing keys of the credential server. When empty, a key file is generated instead. | No | - | - |
| `CREDENTIAL_SERVER_PORT` | HTTP port of the credential server. | No | `8083` | - |
| `CREDENTIAL_SERVER_TOKEN_TTL_SECONDS` | Lifetime of the access tokens issued by the credential server in seconds. | No | `900` | - |
| `CREDENTIAL_SERVER_URL` | Base URL of a credential server this Synara server fetches third-party credentials from. Can also be set on the credential server settings page. | No | - | - |

## Database Configuration

| Variable | Description | Required | Default (Standalone) | Default (Docker) |
|:---|:---|:---:|:---|:---|
| `BACKUP_DIR` | Directory for backups. The server keeps the 10 newest. Defaults to `~/.config/backups` when empty. | No | - | `/backups` |
| `DB_DRIVER` | JDBC driver class name. | No | `org.sqlite.JDBC` | - |
| `DB_PASSWORD` | Database password. | No | - | - |
| `DB_URL` | JDBC connection URL. | No | `jdbc:sqlite:data.db` | - |
| `DB_USER` | Database username. | No | - | - |
| `SETUP_FROM_BACKUP` | Path to a backup file to restore on first start (only if the database is empty). Copy the whole backup directory, the covers are stored next to the backups. The server stops after the restore, so run it with a restart policy. | No | - | - |
| `SETUP_FROM_MIRROR_PASSWORD` | Password for SETUP_FROM_MIRROR_USERNAME. | No | - | - |
| `SETUP_FROM_MIRROR_URL` | URL of another Synara server to copy on first start (only if the database is empty). A server behind the Synara proxy can't be used here. The server stops after the copy, so run it with a restart policy. | No | - | - |
| `SETUP_FROM_MIRROR_USERNAME` | Admin username on the server in SETUP_FROM_MIRROR_URL. | No | - | - |

## External Services

| Variable | Description | Required | Default (Standalone) | Default (Docker) |
|:---|:---|:---:|:---|:---|
| `ACOUSTID_API_KEY` | An AcoustID client API key used to identify songs without a MusicBrainz id by audio fingerprint. The Docker images set a default Synara key. Without a key, fingerprint matching is skipped. Overridable in the admin settings. | No | - | `Y2A24vXli6` |
| `APPLE_MUSIC_KEY_ID` | Apple Music Key ID. | No | - | - |
| `APPLE_MUSIC_P8_PATH` | Path to the Apple Music .p8 private key file. | No | - | - |
| `APPLE_MUSIC_STOREFRONT` | Apple Music storefront (country code) used for catalog requests. | No | `us` | - |
| `APPLE_MUSIC_TEAM_ID` | Apple Music Team ID. | No | - | - |
| `GAMDL_APPLE_AUTH_PATH` | Path to the Apple Account file of the gamdl importer (default ~/.gamdl/apple-auth.json). Sign in from the importer settings. gamdl rewrites the file on every run, so its folder must be writable. | No | - | - |
| `GAMDL_WVD_PATH` | Optional path to a Widevine .wvd device that gamdl uses as fallback CDM. | No | - | - |
| `IMAGE_CACHE_TOKEN` | Token for uploading covers to the image cache. Can also be set in the admin credential settings. | No | - | - |
| `IMAGE_CACHE_URL` | URL of an image cache that gives covers a public link for Discord Rich Presence. Empty turns it off. See `docs/IMAGE_CACHE.md`. | No | - | - |
| `LINKRESOLVER_API_KEY` | API key for the link resolver, which finds songs and albums on other streaming platforms. Empty turns these lookups off. Can also be set in the admin credential settings. | No | - | - |
| `LINKRESOLVER_URL` | Address of the link resolver. Set it to use a self-hosted one. Empty uses https://linkresolver.synara.audio. | No | `https://linkresolver.synara.audio` | - |
| `LYRICS_PROVIDERS` | Comma separated online lyrics providers to ask, in order of preference. Known ids are betterlyrics, unison, lyricsplus, kugou, lrclib and youtubemusic. Empty asks no online provider and only reads lyrics files next to the songs. | No | `betterlyrics,unison,lyricsplus,kugou,lrclib,youtubemusic` | - |
| `PODCAST_INDEX_API_KEY` | Podcast Index (podcastindex.org) API key used to search podcast directories. Can also be stored through the admin settings card, which takes precedence. | No | - | - |
| `PODCAST_INDEX_API_SECRET` | Podcast Index API secret belonging to PODCAST_INDEX_API_KEY. | No | - | - |
| `SPOTIFY_CLIENT_ID` | Spotify API Client ID. | No | - | - |
| `SPOTIFY_CLIENT_SECRET` | Spotify API Client Secret. | No | - | - |
| `TIDAL_CLIENT_ID` | Tidal API Client ID. | No | - | - |
| `TIDAL_CLIENT_SECRET` | Tidal API Client Secret. | No | - | - |
| `TIDDL_AUTH` | Optional Tidal client for tiddl in the form client_id;client_secret, the same value tiddl reads. When set, the credential server page sends it for tiddl sessions whenever the client id and secret fields are blank. | No | - | - |
| `TRANSCRIBER_URL` | Transcriber service URL. | No | `http://localhost:8000` | - |

## General & Authentication

| Variable | Description | Required | Default (Standalone) | Default (Docker) |
|:---|:---|:---:|:---|:---|
| `CLIENT_ID` | Initial admin username (only on first run). | No | - | - |
| `CLIENT_SECRET` | Initial admin password (only on first run). | No | - | - |
| `CREDENTIALS_ENCRYPTION_KEY` | Key that encrypts credentials stored through the admin settings, for example the Podcast Index and AcoustID keys. Generate one with `openssl rand -base64 32`. When unset, a random key is generated once into CREDENTIALS_KEY_FILE. Keep this value, or the key file, to read stored credentials after restoring a backup on another host. | No | - | - |
| `CREDENTIALS_KEY_FILE` | Key file used when CREDENTIALS_ENCRYPTION_KEY is unset. Defaults to `~/.config/synara/credentials.key` and is created on first start. | No | - | - |
| `JWT_AUDIENCE` | The audience claim for JWT tokens. | No | `synara-api` | - |
| `JWT_ISSUER` | The issuer claim for JWT tokens. | No | `synara` | - |
| `JWT_REALM` | The realm for JWT authentication. | No | `Access to 'Synara-API'` | - |
| `JWT_SECRET` | Secret key for signing tokens. | No | `changeme` | - |
| `PORT` | The port the server listens on. | No | `8080` | - |
| `TRUSTED_PROXIES` | Comma separated IP addresses or CIDR ranges of the reverse proxies in front of this server, for example `127.0.0.1,172.18.0.0/16`. Only for connections from these the client address is taken from the `X-Forwarded-For` header. The Synara proxy reads the same variable for reverse proxies in front of it. | No | - | - |

## Metrics

| Variable | Description | Required | Default (Standalone) | Default (Docker) |
|:---|:---|:---:|:---|:---|
| `METRICS_ENABLED` | Whether to collect RPC call usage metrics (invocation counts per call, per user, over time). | No | `true` | - |
| `METRICS_EVENT_LOG_RETENTION_HOURS` | How long (in hours) individual call events are retained in the capped event log before pruning. Lifetime totals are never pruned. | No | `24` | - |
| `METRICS_FLUSH_INTERVAL_SECONDS` | How often (in seconds) buffered in-memory call counts are flushed to the database. | No | `60` | - |

## Other

| Variable | Description | Required | Default (Standalone) | Default (Docker) |
|:---|:---|:---:|:---|:---|
| `ENTITY_CHANGE_RETENTION_DAYS` | How long (in days) recorded library changes are kept for clients that ask what changed since their last pull. A client that was away longer reads everything again. | No | `30` | - |
| `SERVER_SSL_SUPPORTED` |  | No | `false` | - |
| `VERSION_GROUP_REBUILD_MAX_WAIT_SECONDS` | Longest time in seconds that album changes wait until the versions of an album are grouped again, even while further changes keep arriving. A value below VERSION_GROUP_REBUILD_QUIET_SECONDS counts as that value. | No | `5` | - |
| `VERSION_GROUP_REBUILD_QUIET_SECONDS` | Seconds without a further album change before the versions of an album are grouped again. A value below 1 counts as 1. | No | `1` | - |
| `WORKER_THREAD_MULTIPLIER` | Multiplier for background worker threads. Scales the number of parallel tasks relative to CPU cores. | No | `1.0` | - |
| `YOUTUBE_API_KEY` | Youtube API key for YouTube Data API v3 (Downloader). | No | - | - |

## Proxy Configuration

| Variable | Description | Required | Default (Standalone) | Default (Docker) |
|:---|:---|:---:|:---|:---|
| `PROXY_CONTROL_PORT` | Port of the Synara proxy. Behind an HTTPS reverse proxy, use its HTTPS port. | No | `8081` | - |
| `PROXY_HOSTNAME` | Hostname of the Synara proxy this server connects to. Empty means no proxy. | No | - | - |
| `PROXY_ID` | Id of this server on the Synara proxy, part of its address there (`<proxy>/<PROXY_ID>/`). Must be unique on the proxy, `proxy` and `instances` are reserved. When empty, a random id is used that changes with every restart. | No | - | - |
| `PROXY_KEY` | Shared key between the proxy and the servers it tunnels. The proxy refuses every server tunnel while its own PROXY_KEY is empty, and a server needs the same value to connect. | No | - | - |
| `PROXY_NAME` | Name of this server in the proxy's server list. | No | - | - |
| `PROXY_SSL` | Set to true when the Synara proxy is behind an HTTPS reverse proxy. | No | `false` | - |

## Recommendations

| Variable | Description | Required | Default (Standalone) | Default (Docker) |
|:---|:---|:---:|:---|:---|
| `AUDIO_EMBED_URL` | URL of the audio embedding service (audio-embed, Effnet-Discogs). Empty disables per-song audio embeddings. | No | - | - |
| `RECSYS_DATA_DIR` | Shared directory used to exchange training data with the recommendation (recsys) service. Empty disables recommendation training. | No | - | - |

## Redis Configuration

| Variable | Description | Required | Default (Standalone) | Default (Docker) |
|:---|:---|:---:|:---|:---|
| `REDIS_CACHE_ANIMATED_IMAGES` | Whether to cache animated cover bytes in Redis. | No | `false` | - |
| `REDIS_HOST` | Redis server hostname. | No | - | - |
| `REDIS_INDEX_PREFIX` | Prefix for Redis Search indices. | No | `synara` | - |
| `REDIS_PORT` | Redis server port. | No | - | - |
| `REDIS_USE_SEARCH` | Whether to use RediSearch for ranked searching. | No | `false` | - |

## Single Sign-On

| Variable | Description | Required | Default (Standalone) | Default (Docker) |
|:---|:---|:---:|:---|:---|
| `OIDC_ADMIN_GROUPS` | Comma separated provider groups whose members are admins. When set, every sign-in through the provider grants or revokes admin rights accordingly. The last remaining admin is never demoted. Empty leaves admin rights to Synara. | No | - | - |
| `OIDC_CAPABILITY_GROUPS` | Provider groups per capability, for example `EDIT=music-editors,staff;DELETE=staff`. Every sign-in through the provider grants or revokes the named capabilities accordingly, all others stay managed in Synara. Capabilities are IMPORT, EDIT, DELETE and PODCAST_EDIT. | No | - | - |
| `OIDC_CLIENT_ID` | Client id of this server at the OpenID Connect provider. | No | - | - |
| `OIDC_CLIENT_SECRET` | Client secret belonging to OIDC_CLIENT_ID. Empty for a public client that uses PKCE only. | No | - | - |
| `OIDC_CREATE_ACCOUNTS` | Whether an unknown identity gets a new Synara account at its first sign-in. When false, an identity must be linked to an account first. | No | `false` | - |
| `OIDC_GROUPS_CLAIM` | Name of the claim that lists the groups of a user. | No | `groups` | - |
| `OIDC_ISSUER` | Issuer URL of the OpenID Connect provider, exactly as the provider states it. Must be `https`, or `http` on a loopback address. OIDC_ISSUER, OIDC_CLIENT_ID and OIDC_PUBLIC_URL together turn the sign-in on. | No | - | - |
| `OIDC_LABEL` | Name of the sign-in. Clients show it on the button `Sign in with …`, for example the name of the provider. | No | `SSO` | - |
| `OIDC_PUBLIC_URL` | Address the browser of a user reaches this server at, for example `https://music.example.com`, or `https://proxy.example.com/<PROXY_ID>` behind the Synara proxy. Register `<OIDC_PUBLIC_URL>/oidc/callback` as redirect URI at the provider. | No | - | - |
| `OIDC_SCOPES` | Space separated scopes to request from the provider. Must contain `openid`. | No | `openid profile email` | - |
| `OIDC_WEB_URLS` | Comma separated further addresses the web admin of this server is opened at. The sign-in may return to `/admin` below OIDC_PUBLIC_URL and below each of these, but never at the address of this server on the Synara proxy. | No | - | - |
| `PASSWORD_LOGIN` | Who may sign in with username and password: `everyone`, `admins` or `off`. Other values than `everyone` need a complete OpenID Connect configuration and are ignored without one. With `off`, app versions without OpenID Connect sign-in cannot sign in and other servers cannot mirror from this one. | No | `everyone` | - |

## Storage & Paths

| Variable | Description | Required | Default (Standalone) | Default (Docker) |
|:---|:---|:---:|:---|:---|
| `AUDIO_ALBUMS_PATH` | Base path for albums. | No | `music/albums` | `/data/Synara/Albums` |
| `AUDIO_AUTO_TRANSCODE_QUALITIES` | Bitrates for auto-transcoding (Opus). | No | - | - |
| `AUDIO_AUTO_TRANSCODE_QUALITIES_AAC` | Bitrates for auto-transcoding (AAC). | No | - | - |
| `AUDIO_CUSTOM_PATH` | Path for custom uploaded audio. | No | `music/custom` | `/data/Synara/custom` |
| `AUDIO_LOSSLESS_FORMAT` | Lossless container for audio the server produces (custom uploads, downloader imports): FLAC, WAV, AIFF or ALAC (Apple Lossless in an m4a file). | No | `FLAC` | `FLAC` |
| `AUDIO_PLAYLISTS_PATH` | Base path for playlists. | No | `music/playlists` | `/data/Synara/Playlists` |
| `AUDIO_TRACKS_PATH` | Base path for audio tracks. | No | `music/tracks` | `/data/Synara/Tracks` |
| `AUDIO_TRACKS_SECONDARY_PATH` | Optional secondary audio path. | No | - | `/data/Synara/other` |
| `AUDIO_TRANSCODE_PATH` | Path for transcoded files. | No | `music/transcode` | `/data/Synara/Transcode` |
| `DATA_ANIMATED_IMAGES_PATH` | Path for cached animated covers. | No | `data/animated-images` | `/data/Synara/AnimatedImages` |
| `DATA_COVER_ASSETS_PATH` | Path containing cover asset packs (one directory with pack.json per pack). | No | `data/cover-assets` | `/app/cover-assets` |
| `DATA_IMAGES_PATH` | Path for cached images/covers. | No | `data/images` | `/data/Synara/Images` |
| `DATA_QUIZZES_PATH` | Path for the encrypted bundles of friend quizzes. | No | `data/quizzes` | `/data/Synara/Quizzes` |
| `PODCASTS_IMPORTS_PATH` | Folder where episodes of IMPORT-mode feed subscriptions are stored (<showId>/<episodeId>.<ext>). | No | `podcasts/imports` | `/data/Synara/podcasts/imports` |
| `PODCASTS_LIBRARY_PATH` | Root folder of local podcast shows: one sub-folder per show, audio files inside become episodes. | No | `podcasts/library` | `/data/Synara/podcasts/library` |
| `YTDLP_CONFIG_PATH` | Path to yt-dlp.conf for yt-dlp. | No | - | `/data/config/yt-dlp.conf` |

