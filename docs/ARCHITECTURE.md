# Architecture

How the Synara server is put together: modules, request flow, package layout, and where background work and generated code fit in. For building a client against the server, start at [docs/README.md](README.md) instead.

## Modules

| Module | Role |
|---|---|
| `:server` | The Ktor application: RPC/REST routing, services, database access, workers. |
| `:common-rpc` | Multiplatform module shared with client apps: RPC interfaces, data models, doc annotations (`@RpcDoc`, `@RestGet`, ...). Git submodule, see [Common-rpc submodule](DEVELOPMENT.md#common-rpc-submodule-workflow). |
| `:common-rpc:compiler` | KSP processor that generates the client-side service registry from the `common-rpc` interfaces. |
| `:common-rpc:doc-compiler` | KSP processor that reads the doc annotations and writes [RPC_SERVICES.md](RPC_SERVICES.md) and [MODELS.md](MODELS.md). |
| `:common-rpc:rest-compiler` | KSP processor that generates the REST route registration functions (`register<Service>Rest`) into `dev.dertyp.routing.rest` during `:server:kspKotlin`, and writes [REST_API.md](REST_API.md). |
| `:proxy` + `:common-proxy` | Standalone reverse proxy in front of one or more Synara servers, which dial out to it and receive kRPC websockets and plain HTTP (the REST API) through that connection; see [Reverse proxy](#reverse-proxy), [Tunnel protocol](DEVELOPMENT.md#proxy-tunnel-protocol), `docker-compose.proxy.yml` and `Dockerfile.proxy`. |
| `:listen-backup` + `:common-listen-backup` | Standalone receiver that stores a copy of listening history; see [LISTEN_BACKUP.md](LISTEN_BACKUP.md). |
| `:credential-server` + `:common-credentials` | Standalone server that holds secrets (importer logins, API keys, plugin credentials) for one or more Synara servers. See [CREDENTIAL_SERVER.md](CREDENTIAL_SERVER.md), `docker-compose.credentials.yml` and `Dockerfile.credentials`. |
| `:plugin-api` | Interfaces (`ISynaraPlugin`, `IImporter`, ...) third-party plugins implement; see [PLUGINS.md](PLUGINS.md). |
| `:mock-server` | Generates RPC and REST endpoints with dummy data for client development; see [MOCK_SERVER.md](MOCK_SERVER.md). |

Three Python sidecars run alongside the server (see `docker-compose.yml`). Each is a small FastAPI/script service with its own `Dockerfile`.

| Sidecar | What it does | How the server talks to it |
| --- | --- | --- |
| `transcriber/` | WhisperX-based lyrics/vocal transcription and alignment | Over HTTP, from `services/LyricsService.kt` (`analysis.transcriber`, `TRANSCRIBER_URL`). |
| `audio-embed/` | Essentia MusiCNN audio embeddings for recommendations | Over HTTP, from `services/AudioEmbeddingService.kt` (`analysis.audioEmbedding`, `AUDIO_EMBED_URL`). |
| `recsys/` | Word2Vec/K-Means-based recommendation model training | No HTTP API: `services/RecommendationService.kt` writes the training data and a `request.ready` marker into the shared directory `recsys.dataDir` (`RECSYS_DATA_DIR`, mounted into both containers) and reads the embeddings back once `result.ready` appears. |

## Request flow

```mermaid
flowchart LR
    Client -->|"optional: kRPC and REST"| Proxy[":proxy"]
    Proxy -.->|"tunnel opened by the server"| Ktor
    Client --> Ktor["Ktor Application\n(Routing.kt)"]
    Ktor -->|"/rpc/services"| RpcRegistry["RpcRegistry.kt\nregisterAuthenticatedServices"]
    Ktor -->|"generated REST route"| RestRegistry["RestRegistry.kt\n+ generated dev.dertyp.routing.rest"]
    RpcRegistry --> Wrap["wrapper chain\ncaching -> metrics -> clientCompat -> authorization -> logging"]
    RestRegistry --> Wrap
    Wrap --> Service["Rpc*Service / Service"]
    Service --> Exposed[("Exposed / SQLite or PostgreSQL")]
    Service --> Redis[("Redis: cache, search, blob cache")]
    Service --> Files[("Files: audio, images, backups")]
```

Both `/rpc/services` (kRPC over CBOR, see `Routing.kt`) and the generated REST routes reach the same service instances and go through the same wrapper chain, so behavior (caching, metrics, client compatibility, authorization, logging) is identical regardless of transport. Authentication differs by where a route is registered:

- **`/rpc` and `/rpc/auth`** (`registerPublicServices` in `routing/RpcRegistry.kt`) are unauthenticated: stats, auth/login, and the handshake.
- **Their REST counterpart**, `registerPublicRestServices` (`routing/RestRegistry.kt`), is mounted inside an optional `synara-auth` scope (`authenticate("synara-auth", optional = true) { ... }` in `Routing.kt`): a bearer token is honoured when present, but only functions annotated `@RestPublic` (for example the image/cover-data endpoints) work without one — the rest of that block still requires a user to resolve.
- **Everything under `jwtService.authenticated { ... }`** (`registerAuthenticatedServices`/`registerAuthenticatedRestServices`) requires a valid JWT.

### Reverse proxy

The standalone `:proxy` does not connect to the servers behind it. Each server dials out to `/proxy/server` and keeps that websocket open (`services/ReverseProxyService.kt`), and the proxy assigns it an instance id. Clients reach the instance at `<proxyHost>:<port>/<instanceId>/...`. A websocket upgrade is relayed as kRPC. A plain HTTP request is tunnelled over the same connection (`HttpTunnelRoute.kt` in `:proxy`) when the server registered with `http=1`, the frame format is in [Tunnel protocol](DEVELOPMENT.md#proxy-tunnel-protocol).

The server replays every tunnelled request against its own HTTP port on 127.0.0.1 (`services/ReverseProxyHttpGateway.kt`), so it passes through the same authentication, wrapper chain, `Range` handling, SSE and compression as a direct request. Sessions created this way record the client address the proxy reports, or 127.0.0.1 when it reports none, and never one from an `X-Forwarded-For` header (see [Tunnel protocol](DEVELOPMENT.md#proxy-tunnel-protocol)).

Before it replays a request, `ReverseProxyRouteAllowlist` checks the method and path against the routes the generated code registers (`GeneratedRestRoutes.manifest`) plus some hand-written ones: the auth routes (`JwtService.HTTP_ROUTES`), the friend quiz routes (`QuizPublicRoutes.HTTP_ROUTES`), the streamed upload (`CustomAudioUploadRoutes.HTTP_ROUTES`) and the two routes of the single sign-on, `GET /oidc/callback` and `POST /oidc/confirm` (`OidcRoutes.HTTP_ROUTES`):

- `OPTIONS` is allowed for any of those paths.
- Anything else, such as Swagger, `/api.json`, `/static`, the mirror page and its `/admin/mirror/**` routes, MCP, the radio stream routes and the Subsonic API, is answered with `404` and never reaches the router.
- A path with a trailing slash, a `?` or `#` inside the path, or a `.` or `..` segment after decoding is not allowed.

The allowlist only applies to tunnelled HTTP. Mirroring itself works through the proxy: the server that copies a library reads everything from the source server over kRPC (`IMirrorService`, `IImageService`, see `services/RemoteMirrorService.kt`), and the proxy relays that websocket, so the source server can be one that is only reachable through the proxy. Only the mirror page (`routing/Mirror.kt`), which runs on the receiving server, has to be opened at that server's own address. See [Mirroring from another server](SERVER_ADMINISTRATION.md#mirroring-from-another-server).

#### Proxy configuration

The `:proxy` reads only `PORT` (default `8081`), `PROXY_KEY` and `TRUSTED_PROXIES`. The other `PROXY_*` variables configure the Synara server that dials out (`ProxyConfig` in `config/ServerConfig.kt`, used by `ReverseProxyService`):

- The server connects to `ws(s)://<PROXY_HOSTNAME>:<PROXY_CONTROL_PORT>/proxy/server` with the query parameters `id` (`PROXY_ID`), `name` (`PROXY_NAME`, shown in the proxy's public `GET /instances` list), `key` (`PROXY_KEY`) and `http=1`. It only connects when both the host and the port are set.
- The proxy serves the server tunnels, the kRPC websockets and the tunnelled HTTP of clients on that one port. `PROXY_CONTROL_PORT` is that port as seen from the outside, not a separate control interface.
- The same host, port and TLS flag are handed to clients by `GET /serverStats/proxyInfo` together with the assigned instance id, and they are used for friend quiz links.

**Instance id.** The proxy registers the server under the requested `id`. It refuses the reserved ids `proxy` and `instances`, and an id that another connected server already holds. An unset or blank `PROXY_ID` counts as no id. The server then requests a random id, the first 8 characters of a random UUID. `ReverseProxyService` is a singleton, so that id is picked once per server start and changes with every restart. Set `PROXY_ID` for an address that stays the same. The proxy treats a blank `id` parameter like a missing one and assigns its own random id, because a blank id could never be reached (`//rpc` routes as id `rpc`).

**HTTPS.** The `:proxy` has no TLS support of its own. It listens with plain HTTP on `PORT` (`Dockerfile.proxy` exposes `8081`). To serve it over HTTPS, put a TLS-terminating reverse proxy in front of it that also forwards websocket upgrades, then set `PROXY_SSL=true` and `PROXY_CONTROL_PORT` to the public HTTPS port (for example `443`) on every server. Also set `TRUSTED_PROXIES` of the `:proxy` to the address of that reverse proxy, or all clients count as one address, see [Behind a reverse proxy](SERVER_ADMINISTRATION.md#behind-a-reverse-proxy). The server then dials `wss://`, and clients receive `ssl = true` and that port from `proxyInfo`. Friend quizzes are only offered while `PROXY_SSL` is `true` (`QuizAvailabilityStatus.PROXY_NOT_TLS` otherwise).

### Wrapper chain

Each authenticated service instance is wrapped, outermost first:

1. `withCaching` (`utils/Caching.kt`, `@Cached` annotation)
2. `withMetrics` (`utils/Metrics.kt`, records to `RpcMetricsCollector` when enabled)
3. `withClientCompat` (`utils/ClientCompat.kt`, reshapes responses per `CompatRule` in `utils/CompatRule.kt` based on the client's declared feature support)
4. `withAuthorization` (`utils/Authorization.kt`, enforces `@RequiresCapability`/`@RequiresAdmin` from `common-rpc`)
5. `withLogging` (`utils/Logging.kt`)

All five are Java dynamic proxies over the service interface; read `RpcRegistry.wrap` for the exact composition.

## Package layout (`server/src/main/kotlin/dev/dertyp/`)

| Package | Contents |
|---|---|
| `core/` | Cross-cutting helpers: `ClientInfo`, `ContentSniffer` (magic-byte image/video sniffing), `CustomMigration` base, HTTP/file/path utilities, resource objects. |
| `config/` | `ServerConfig`, the typed view of `application.yaml`, and its Koin module. |
| `services/` | Business logic, one `Service` (or `Rpc*Service`) per domain. Subpackages: `audio/`, `cover/`, `credentials/` (local and remote credential providers), `gamdl/`, `hue/`, `import/`, `intake/`, `jobs/`, `metadata/`, `oidc/` (sign-in through an OpenID Connect provider: provider requests, ID token checks, one-time states and codes, connected identities and group rights), `podcast/`, `recommendation/`, `release/`, `schedule/` (workers), `soundcloud/`, `subsonic/`, `sync/`, `ui/`, `youtube/`. |
| `routing/` | `RpcRegistry.kt`, `RestRegistry.kt`, `rest/` (`RestCall`, `RestConvert`, `RestDefaults`, `RestFileProvider`, `RestRouteInfo` — support code the generated `register*Rest` functions build on), plus `RadioRoutes.kt`, `McpRoutes.kt`, `Mirror.kt` and `OidcRoutes.kt` (the callback and confirmation pages of the single sign-on, mounted only when OpenID Connect is configured. Its public URL is also a trusted host of `CookieOriginCheck`, and `POST /oidc/confirm` is exempt from that check because it only accepts a one-time token and ignores the cookie). |
| `db/` | Exposed `Table` objects, one file per table, plus `CustomMigrationTable.kt`, `MigrationBase.kt` and `MigrationBaseCheck.kt` (the startup check of the schema state) and `BackupSchemaCheck.kt` (the same rule for backups). The schema itself is SQL in `server/src/main/resources/db/migrations/`, see [Migrations](#migrations). |
| `migrations/custom/` | One-off data migrations (`@Migration("3.x")` classes extending `CustomMigration`), run by `services/CustomMigrationService.kt` after Flyway. The package is empty until the next data migration needs it. |
| `mcp/` | The read-only Model Context Protocol server, see [MCP.md](MCP.md). |
| `plugins/` | `PluginManager` (loads jars from `plugins/`), `JmDNSPlugin` (mDNS advertisement as `_synara-api._tcp.local.`, see [Discovery on the local network](SERVER_ADMINISTRATION.md#discovery-on-the-local-network-mdns)), `RedisCacheProvider`. |
| `serializers/` | Custom Gson type adapters (`OffsetDateTime`, `LocalDate`, `Duration`, ISO-8859-1 `ByteArray`) for the Gson instance `RedisCacheProvider` uses to serialize cached RPC/REST responses into Redis. |
| `utils/` | The wrapper chain, `CompatRule`s, and small helpers (`Barcodes`, `ColorUtils`, `HueColor`, `ImageUtils`, `UiComponentTree`, `UiSchemaCompat`). |
| `audio/` | Audio processing (e.g. `AtmosProcessor`, `Transcoder`, `LosslessFormat`). |
| `docs/` | `ApiConstantsDocs`, the program behind `:server:generateApiConstantsDocs` that writes [API_CONSTANTS.md](API_CONSTANTS.md), and `MarkdownDocReferences`, which turns `@Service.member` references in its doc texts into links to the generated RPC and model docs and fails the generator on an unresolved one. |

`Application.kt` is the Ktor entry point. It prints the startup banner (version, commit, build time, runtime), installs `CallLogging` and `JmDNSPlugin`, then installs Koin with `mainModule`, which only `includes(...)` one Koin module per domain: `coreModule`, `configModule`, `systemModule`, `authModule`, `oidcModule`, `libraryModule`, `listeningModule`, `audioModule`, `credentialsModule`, `metadataModule`, `releaseModule`, `importModule`, `intakeModule`, `podcastModule`, `coverModule`, `uiModule`, `scheduleModule`, `syncModule`, `hueModule`, `subsonicModule` and `mcpModule`. Each module lives next to the services it binds (`services/LibraryModule.kt`, `services/hue/HueModule.kt`, ...). `scheduleModule` binds every `@WorkerTask`-annotated class as a `Worker`, found by the `ClassGraph` scan in `services/schedule/WorkerTasks.kt`.

After Koin the order is:

1. `configureHooks()` (`Hooks.kt`, subscribes every bound `HookSubscriber` before the database is ready)
2. `DatabaseManager.init()` (checks the schema state, runs Flyway and seeds the first admin, a refused database halts the process)
3. `configureCache()` (`HTTP.kt`)
4. the optional first-start setup from a backup or a mirror (`setup.fromBackup`, `setup.fromMirror`)
5. `CustomMigrationService.runMigrations()` and the SQLite foreign key check launched in the background on `ApplicationScope`
6. the seeding of the scheduled task defaults and `ScheduleService`
7. `configureHTTP()`
8. `configureRouting()`
9. `CoreUiContributions.register()`
10. `ImporterResolvers.register(...)`
11. `configureServices()` (`Services.kt`)
12. finally `configureShutdown()`, which stops every started service, cancels `ApplicationScope` and kills child processes when the application stops.

## Dependency injection and service lifecycle

Services are plain classes extending `services/Service.kt` (`startService`/`stopService`, both no-ops by default) registered as Koin singletons in the domain modules that `mainModule` includes. `Services.kt` (`configureServices`) hands the services that run continuous background work to `ServiceLifecycle.start(...)`, in this order:

1. the reverse proxy connection
2. the local and the remote credential provider
3. the plugin manager
4. the importer state
5. the import service
6. storage
7. cover asset packs
8. cover generation
9. the cover auto-trigger
10. Hue

`SearchIndexWorker` is started only on PostgreSQL. `ServiceLifecycle` remembers every started service so `configureShutdown()` can stop them all. Most services are otherwise just called synchronously from RPC/REST handlers.

## Import queue

`JobService` runs every import as a job of the kind `import`, one after the other, and keeps its jobs in memory only. `ImportService` therefore writes each entry to `import_queue` (`ImportQueueTable`, read and written by `ImportQueueStore`) before it enqueues the job, under the id of the job.

- **Removal:** the row is deleted when the job succeeds, fails or is cancelled by a user. It stays when the job ends because the server stops.
- **Restore:** `ImportService.startService()` loads the rows by `position`, leaves out jobs `JobService` already knows and puts the rest in front of entries that were queued since the process started. Songs that reached the library in the meantime are not imported again.
- **Attempts:** `attempts` counts how often an entry started. An entry that was interrupted three times is dropped with a log line, so an entry that brings the server down cannot do so forever.
- **Follow-up work:** what happens after an import is data, an `ImportCompletion` passed to `ImportService.addToQueue(entry, completion)`: `AddToPlaylist` fills playlist slots and `LikeSongs` likes songs with their original date. It runs when the importer is done, also after a failed import, with the songs the library has by then. It can run twice without a second effect. It does not run for an import a user cancelled.
- **Duplicates:** URLs that another queued entry already imports are removed from a new entry. An entry with a completion stays in the queue even without URLs and then only runs its completion.

The `callback` of a queue entry still works for plugins, but it is not stored and is lost on a restart.

## Playlist import

`PlaylistImportService` (`services/import/playlist/`) turns a YouTube Music playlist into a user playlist. Each import is a draft in `playlist_import` with one `playlist_import_track` row per song, read and written by `PlaylistImportStore`. A row keeps the song as YouTube Music describes it, the candidates, the chosen one and the sources that did not answer.

- **Reading and matching:** one job of the kind `playlistImport` reads the playlist (`YoutubeMusicPlaylistService`) and looks up every song (`PlaylistTrackMatcher`), first in the library, then in the signed-in Tidal and Apple Music importers. The result is saved after each song. A draft that is still in `MATCHING` on startup continues with its open songs. An error or a cancelled job ends in `FAILED`, where a retry continues as well.
- **Review:** clear matches are chosen, uncertain ones wait for the user. Candidate ids sent by a client are looked up again. Only the owner can read or change a draft.
- **Submit:** the switch from `REVIEW` to `SUBMITTING` is one conditional update, so a draft is submitted once. The service creates the playlist with the link as `origin` and gives song *i* the time `base + i` as `addedAt`. Playlists are sorted by `addedAt`, so songs that arrive late still get their place. Songs of the library are added at once, the rest is queued per importer in entries of 20 URLs with an `AddToPlaylist` completion.
- **Failure:** when the submit fails, or the server stops in the middle of it, the playlist is deleted and the draft returns to `REVIEW`. Imports that were queued by then still reach the library.
- **Result:** which songs arrived, wait or failed is not stored. It is derived from the library and the import queue.

Drafts older than 30 days are deleted when a new one is created. The pages are in `services/ui/PlaylistImportContributions.kt`.

## Workers and task logs

Recurring jobs are `Worker` subclasses (`services/schedule/Worker.kt`) annotated with `@WorkerTask(key, name)` (`services/schedule/WorkerTask.kt`); keys are mirrored in `common-rpc`'s `data/TaskKeys.kt`. `Worker.run` guards against overlapping runs, logs start/finish, and dynamically shares CPU threads across concurrently active workers (`runParallel`, thread grants scaled by `workers.threadMultiplier`).

- `ScheduledTaskConfigurationService` holds each task's schedule (cron or "after another task") and seeds `DEFAULTS` on startup.
- `ScheduleService` triggers workers on schedule.
- `ScheduledTaskLogService` records each run's progress and result for the admin UI.

New periodic work should always be a `@WorkerTask`, never an ad hoc loop.

## Migrations

The schema starts from one frozen base per database type, `B1_109__Base.sql`, in `server/src/main/resources/db/migrations/postgres/` and `.../sqlite/`. It runs only on an empty database. Every schema change after it is a pair of SQL files, `V1_<n>__Name.sql`, one per database type in the same two folders, applied by Flyway in `DatabaseManager.init()` on every startup. A released migration and the base are never edited. There are no Flyway Kotlin classes.

Before Flyway runs, `MigrationBaseCheck` reads the migration history without writing anything.

- **Accepted:** an empty database, one that holds nothing but an empty history table (a base run that failed and was rolled back), one created from the base and one that already ran the base's schema version with all custom migrations of 0.0.1.
- **Refused** with one clear message and a non-zero exit: tables without a history, a failed migration, a schema older than the base, a migration the server does not contain, or custom migrations that never finished.

A database from before the base has to be started once with the last `0.0.1` image first, see [Updating from 0.0.1](../README.md#updating-from-001).

`V1_120__UniqueSongFilePath` makes `song.filePath` unique. A database that has not applied it yet is first migrated to the version before it, and `SongPathMerge` merges every group of songs that share a path into its oldest row (by `inserted`, then the smallest id) in one transaction:

- **References:** every column of a table object with a foreign key to `song` is moved to the kept song, as long as the table and column exist in the database at that version. A row that would collide with a row of the kept song in the primary key or a unique index of the database is dropped, so the kept song's row wins.
- **Artists:** the links of a duplicate are only moved when the kept song has none.
- **Likes:** where a user liked both, the kept row is favourite if either row was or carries a super like, and gets the earliest `superLikedAt`, the earliest `createdAt` and the latest `updatedAt`.

Flyway then applies the rest. After `DatabaseManager.init()`, `Application` announces each merge through `EntityEventPublisher.merging`, and the moved likes and timecode tags as like and timecode changes of their users.

The same merge runs in two more places:

- **Restore:** `DbManagementService.importData` drops the unique path index inside the import transaction, restores the rows, merges songs that share a path and creates the index again, so a backup made before the index still restores.
- **Folder moves:** `SongService.moveSongs` merges a moved song into the song that already holds its new path, and songs moved onto the same path into the oldest of them, and records the merge like `LibraryMergeService` does.

Data backfills and one-off cleanups that need Kotlin logic are `migrations/custom/` classes annotated `@Migration("3.x")`, extending `CustomMigration`, numbered from `3.33`. `CustomMigrationService.runMigrations()` discovers them, sorts by version, and runs the ones not yet recorded in `CustomMigrationTable`, after Flyway has run. Writing a schema migration is described in [DEVELOPMENT.md](DEVELOPMENT.md#schema-changes).

A backup records the schema version of the database it was made from, as its own `schema.version` entry and as a section of the database dump. A restore compares it before any table is cleared: a backup older than the base, one from a newer server, or one without a version whose custom migrations did not finish is refused and nothing is changed. This holds for the startup restore, `IBackupService.loadBackup` and `IDbManagementService.importData`.

An import replaces the database in one transaction: `DbManagementService.importData` clears and fills every table of the dump inside a single `dbQuery` and restarts the entity change tracking as its last step. A failure at any point, such as a row that violates a constraint, rolls the whole import back, so every table including users and sessions and the tracking are as they were before.

- **Single attempt:** the transaction is attempted once (`maxAttempts = 1`): an SQL error reaches the caller after the first rollback instead of after the three attempts Exposed makes by default, and a transaction the import was called in is not run again either once the import has started.
- **Pre-scan:** the dump is spooled to a temporary file and scanned completely before the transaction opens, so a truncated dump is rejected before anything is touched.
- **One connection:** the import runs on one connection for its whole duration, which on SQLite is the only connection of the pool: nothing called inside it may open a transaction of its own outside the coroutine of the import, and other database users wait until it has finished.

`BackupService.loadBackup` imports the database before it restores images, and it only adds image files that are missing. The image bytes are not part of the ZIP. They are kept once per hash in `BACKUP_DIR/blobs/` and shared by all backups, see [Backups](SERVER_ADMINISTRATION.md#backups).

The database dump leaves out derived search data: the `search_vector` columns (every column of type `TsVectorColumnType`) and the work queue `search_index_queue`. An import ignores both in dumps that contain them. On PostgreSQL the insert triggers queue every restored song, album and artist in the transaction of the import, so the queue entries appear with its commit and vanish with a rollback, and `SearchIndexWorker` computes the vectors again.

## Images

`services/ImageService.kt` stores cover art and generates blurhashes (`io.trbl.blurhash`) and thumbnails (Thumbnailator) on demand, with an optional Redis-backed blob cache (`RedisCacheProvider.Config`, `redis.cacheAnimatedImages` for animated covers) in front of the on-disk store. `core/ContentSniffer.kt` checks magic bytes so a failed fetch (e.g. a 404 page) is never cached or served as an image.

## Search and Redis

Redis is optional (`redis.host`); when configured it backs the RPC/REST response `SimpleCache` (`HTTP.kt`), the image blob cache, and `RedisSearchService`, which builds RediSearch indices (song/artist/... ) for ranked search when `redis.useSearch` is enabled. Without Redis, caching falls back to an in-memory cache and search falls back to database queries.

## Generators

These tasks generate checked-in files from source; never hand-edit their output. `./gradlew generateDocs` runs all of them:

| Output | Generated by |
|---|---|
| [RPC_SERVICES.md](RPC_SERVICES.md), [MODELS.md](MODELS.md), [PERMISSIONS.md](PERMISSIONS.md) | `:common-rpc:kspCommonMainKotlinMetadata` (the `doc-compiler` KSP processor) |
| [REST_API.md](REST_API.md), plus the `register*Rest` functions used by `RestRegistry.kt` | `:server:kspKotlin` (the `rest-compiler` KSP processor) |
| [API_CONSTANTS.md](API_CONSTANTS.md) | `:server:generateApiConstantsDocs` |
| [SERVER_UI_CONTRIBUTIONS.md](SERVER_UI_CONTRIBUTIONS.md), [SERVER_UI_CONTRIBUTIONS.json](SERVER_UI_CONTRIBUTIONS.json) | `:server:generateUiContributionDocs` |
| [ENVIRONMENT_VARIABLES.md](ENVIRONMENT_VARIABLES.md), `example.env` | root `generateEnvDocs` task |

See [DEVELOPMENT.md](DEVELOPMENT.md) for when each one runs and how to regenerate them.

## Plugins

`plugins/PluginManager` loads jars from a `plugins/` directory and initializes each `ISynaraPlugin`, giving it a `PluginContext` to register importers, indexers, scheduled tasks, API-key scopes, server-driven UI, translations, intake handlers and jobs, to subscribe to server events through `hooks` and to store secrets through `credentials` without touching server source. See [PLUGINS.md](PLUGINS.md) for the interface and capability marker interfaces.
