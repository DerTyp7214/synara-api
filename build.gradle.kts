import kotlinx.kover.gradle.plugin.dsl.KoverProjectExtension

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.ktor) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlinx.rpc) apply false
    alias(libs.plugins.buildconfig) apply false

    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kover) apply false
}

subprojects {
    group = "dev.dertyp"
    version = "0.0.2"

    plugins.withId("org.jetbrains.kotlinx.kover") {
        extensions.configure<KoverProjectExtension> {
            currentProject {
                instrumentation {
                    disabledForAll = providers.gradleProperty("withoutCoverage").map(String::toBoolean).orElse(false)
                }
            }
        }
    }
}

project(":common-rpc") {
    tasks.matching { it.name == "kspCommonMainKotlinMetadata" }.configureEach {
        outputs.files(
            rootProject.file("docs/RPC_SERVICES.md"),
            rootProject.file("docs/MODELS.md"),
            rootProject.file("docs/PERMISSIONS.md"),
        )
    }
}

tasks.register("generateDocs") {
    group = "documentation"
    description = "Regenerates every generated file under docs/ plus example.env"

    dependsOn(
        ":common-rpc:kspCommonMainKotlinMetadata",
        ":server:kspKotlin",
        ":server:generateApiConstantsDocs",
        ":server:generateUiContributionDocs",
        "generateEnvDocs",
    )
}

tasks.register("generateEnvDocs") {
    group = "documentation"
    description = "Generates example.env and docs/ENVIRONMENT_VARIABLES.md from application.yaml files"

    val yamlFiles = listOf(
        file("server/src/main/resources/application.yaml"),
        file("proxy/src/main/resources/application.yaml"),
        file("credential-server/src/main/resources/application.yaml")
    )
    val dockerfile = file("Dockerfile.nobuild")
    val envFile = file("example.env")
    val docsFile = file("docs/ENVIRONMENT_VARIABLES.md")

    inputs.files(yamlFiles, dockerfile)
    outputs.files(envFile, docsFile)

    doLast {
        val varInfo = mapOf(
            "PORT" to mapOf("desc" to "The port the server listens on.", "cat" to "General & Authentication"),
            "CLIENT_ID" to mapOf(
                "desc" to "Initial admin username (only on first run).",
                "cat" to "General & Authentication"
            ),
            "CLIENT_SECRET" to mapOf(
                "desc" to "Initial admin password (only on first run).",
                "cat" to "General & Authentication"
            ),
            "JWT_ISSUER" to mapOf("desc" to "The issuer claim for JWT tokens.", "cat" to "General & Authentication"),
            "JWT_AUDIENCE" to mapOf(
                "desc" to "The audience claim for JWT tokens.",
                "cat" to "General & Authentication"
            ),
            "JWT_REALM" to mapOf("desc" to "The realm for JWT authentication.", "cat" to "General & Authentication"),
            "JWT_SECRET" to mapOf("desc" to "Secret key for signing tokens.", "cat" to "General & Authentication"),
            "TRUSTED_PROXIES" to mapOf(
                "desc" to "Comma separated IP addresses or CIDR ranges of the reverse proxies in front of this server, for example `127.0.0.1,172.18.0.0/16`. Only for connections from these the client address is taken from the `X-Forwarded-For` header. The Synara proxy reads the same variable for reverse proxies in front of it.",
                "cat" to "General & Authentication"
            ),
            "PASSWORD_LOGIN" to mapOf(
                "desc" to "Who may sign in with username and password: `everyone`, `admins` or `off`. Other values than `everyone` need a complete OpenID Connect configuration and are ignored without one. With `off`, app versions without OpenID Connect sign-in cannot sign in and other servers cannot mirror from this one.",
                "cat" to "Single Sign-On"
            ),
            "OIDC_ISSUER" to mapOf(
                "desc" to "Issuer URL of the OpenID Connect provider, exactly as the provider states it. Must be `https`, or `http` on a loopback address. OIDC_ISSUER, OIDC_CLIENT_ID and OIDC_PUBLIC_URL together turn the sign-in on.",
                "cat" to "Single Sign-On"
            ),
            "OIDC_CLIENT_ID" to mapOf(
                "desc" to "Client id of this server at the OpenID Connect provider.",
                "cat" to "Single Sign-On"
            ),
            "OIDC_CLIENT_SECRET" to mapOf(
                "desc" to "Client secret belonging to OIDC_CLIENT_ID. Empty for a public client that uses PKCE only.",
                "cat" to "Single Sign-On"
            ),
            "OIDC_PUBLIC_URL" to mapOf(
                "desc" to "Address the browser of a user reaches this server at, for example `https://music.example.com`, or `https://proxy.example.com/<PROXY_ID>` behind the Synara proxy. Register `<OIDC_PUBLIC_URL>/oidc/callback` as redirect URI at the provider.",
                "cat" to "Single Sign-On"
            ),
            "OIDC_WEB_URLS" to mapOf(
                "desc" to "Comma separated further addresses the web admin of this server is opened at. The sign-in may return to `/admin` below OIDC_PUBLIC_URL and below each of these, but never at the address of this server on the Synara proxy.",
                "cat" to "Single Sign-On"
            ),
            "OIDC_SCOPES" to mapOf(
                "desc" to "Space separated scopes to request from the provider. Must contain `openid`.",
                "cat" to "Single Sign-On"
            ),
            "OIDC_LABEL" to mapOf(
                "desc" to "Name of the sign-in. Clients show it on the button `Sign in with …`, for example the name of the provider.",
                "cat" to "Single Sign-On"
            ),
            "OIDC_CREATE_ACCOUNTS" to mapOf(
                "desc" to "Whether an unknown identity gets a new Synara account at its first sign-in. When false, an identity must be linked to an account first.",
                "cat" to "Single Sign-On"
            ),
            "OIDC_GROUPS_CLAIM" to mapOf(
                "desc" to "Name of the claim that lists the groups of a user.",
                "cat" to "Single Sign-On"
            ),
            "OIDC_ADMIN_GROUPS" to mapOf(
                "desc" to "Comma separated provider groups whose members are admins. When set, every sign-in through the provider grants or revokes admin rights accordingly. The last remaining admin is never demoted. Empty leaves admin rights to Synara.",
                "cat" to "Single Sign-On"
            ),
            "OIDC_CAPABILITY_GROUPS" to mapOf(
                "desc" to "Provider groups per capability, for example `EDIT=music-editors,staff;DELETE=staff`. Every sign-in through the provider grants or revokes the named capabilities accordingly, all others stay managed in Synara. Capabilities are IMPORT, EDIT, DELETE and PODCAST_EDIT.",
                "cat" to "Single Sign-On"
            ),
            "CREDENTIALS_ENCRYPTION_KEY" to mapOf(
                "desc" to "Key that encrypts credentials stored through the admin settings, for example the Podcast Index and AcoustID keys. Generate one with `openssl rand -base64 32`. When unset, a random key is generated once into CREDENTIALS_KEY_FILE. Keep this value, or the key file, to read stored credentials after restoring a backup on another host.",
                "cat" to "General & Authentication"
            ),
            "CREDENTIALS_KEY_FILE" to mapOf(
                "desc" to "Key file used when CREDENTIALS_ENCRYPTION_KEY is unset. Defaults to `~/.config/synara/credentials.key` and is created on first start.",
                "cat" to "General & Authentication"
            ),
            "DB_DRIVER" to mapOf("desc" to "JDBC driver class name.", "cat" to "Database Configuration"),
            "DB_URL" to mapOf("desc" to "JDBC connection URL.", "cat" to "Database Configuration"),
            "DB_USER" to mapOf("desc" to "Database username.", "cat" to "Database Configuration"),
            "DB_PASSWORD" to mapOf("desc" to "Database password.", "cat" to "Database Configuration"),
            "BACKUP_DIR" to mapOf(
                "desc" to "Directory for backups. The server keeps the 10 newest. Defaults to `~/.config/backups` when empty.",
                "cat" to "Database Configuration"
            ),
            "SETUP_FROM_BACKUP" to mapOf(
                "desc" to "Path to a backup file to restore on first start (only if the database is empty). Copy the whole backup directory, the covers are stored next to the backups. The server stops after the restore, so run it with a restart policy.",
                "cat" to "Database Configuration"
            ),
            "SETUP_FROM_MIRROR_URL" to mapOf(
                "desc" to "URL of another Synara server to copy on first start (only if the database is empty). A server behind the Synara proxy can't be used here. The server stops after the copy, so run it with a restart policy.",
                "cat" to "Database Configuration"
            ),
            "SETUP_FROM_MIRROR_USERNAME" to mapOf(
                "desc" to "Admin username on the server in SETUP_FROM_MIRROR_URL.",
                "cat" to "Database Configuration"
            ),
            "SETUP_FROM_MIRROR_PASSWORD" to mapOf(
                "desc" to "Password for SETUP_FROM_MIRROR_USERNAME.",
                "cat" to "Database Configuration"
            ),
            "REDIS_HOST" to mapOf("desc" to "Redis server hostname.", "cat" to "Redis Configuration"),
            "REDIS_PORT" to mapOf("desc" to "Redis server port.", "cat" to "Redis Configuration"),
            "REDIS_USE_SEARCH" to mapOf(
                "desc" to "Whether to use RediSearch for ranked searching.",
                "cat" to "Redis Configuration"
            ),
            "REDIS_INDEX_PREFIX" to mapOf("desc" to "Prefix for Redis Search indices.", "cat" to "Redis Configuration"),
            "REDIS_CACHE_ANIMATED_IMAGES" to mapOf(
                "desc" to "Whether to cache animated cover bytes in Redis.",
                "cat" to "Redis Configuration"
            ),
            "IMAGE_CACHE_URL" to mapOf(
                "desc" to "URL of an image cache that gives covers a public link for Discord Rich Presence. Empty turns it off. See `docs/IMAGE_CACHE.md`.",
                "cat" to "External Services"
            ),
            "IMAGE_CACHE_TOKEN" to mapOf(
                "desc" to "Token for uploading covers to the image cache. Can also be set in the admin credential settings.",
                "cat" to "External Services"
            ),
            "TRANSCRIBER_URL" to mapOf("desc" to "Transcriber service URL.", "cat" to "External Services"),
            "LYRICS_PROVIDERS" to mapOf(
                "desc" to "Comma separated online lyrics providers to ask, in order of preference. Known ids are betterlyrics, unison, lyricsplus, kugou, lrclib and youtubemusic. Empty asks no online provider and only reads lyrics files next to the songs.",
                "cat" to "External Services"
            ),
            "AUDIO_EMBED_URL" to mapOf(
                "desc" to "URL of the audio embedding service (audio-embed, Effnet-Discogs). Empty disables per-song audio embeddings.",
                "cat" to "Recommendations"
            ),
            "RECSYS_DATA_DIR" to mapOf(
                "desc" to "Shared directory used to exchange training data with the recommendation (recsys) service. Empty disables recommendation training.",
                "cat" to "Recommendations"
            ),
            "LINKRESOLVER_API_KEY" to mapOf(
                "desc" to "API key for the link resolver, which finds songs and albums on other streaming platforms. Empty turns these lookups off. Can also be set in the admin credential settings.",
                "cat" to "External Services"
            ),
            "LINKRESOLVER_URL" to mapOf(
                "desc" to "Address of the link resolver. Set it to use a self-hosted one. Empty uses https://linkresolver.synara.audio.",
                "cat" to "External Services"
            ),
            "SPOTIFY_CLIENT_ID" to mapOf("desc" to "Spotify API Client ID.", "cat" to "External Services"),
            "SPOTIFY_CLIENT_SECRET" to mapOf("desc" to "Spotify API Client Secret.", "cat" to "External Services"),
            "TIDAL_CLIENT_ID" to mapOf("desc" to "Tidal API Client ID.", "cat" to "External Services"),
            "TIDAL_CLIENT_SECRET" to mapOf("desc" to "Tidal API Client Secret.", "cat" to "External Services"),
            "APPLE_MUSIC_TEAM_ID" to mapOf("desc" to "Apple Music Team ID.", "cat" to "External Services"),
            "APPLE_MUSIC_KEY_ID" to mapOf("desc" to "Apple Music Key ID.", "cat" to "External Services"),
            "APPLE_MUSIC_P8_PATH" to mapOf(
                "desc" to "Path to the Apple Music .p8 private key file.",
                "cat" to "External Services"
            ),
            "APPLE_MUSIC_STOREFRONT" to mapOf(
                "desc" to "Apple Music storefront (country code) used for catalog requests.",
                "cat" to "External Services"
            ),
            "AUDIO_TRACKS_PATH" to mapOf("desc" to "Base path for audio tracks.", "cat" to "Storage & Paths"),
            "AUDIO_ALBUMS_PATH" to mapOf("desc" to "Base path for albums.", "cat" to "Storage & Paths"),
            "AUDIO_PLAYLISTS_PATH" to mapOf("desc" to "Base path for playlists.", "cat" to "Storage & Paths"),
            "AUDIO_TRANSCODE_PATH" to mapOf("desc" to "Path for transcoded files.", "cat" to "Storage & Paths"),
            "AUDIO_AUTO_TRANSCODE_QUALITIES" to mapOf(
                "desc" to "Bitrates for auto-transcoding (Opus).",
                "cat" to "Storage & Paths"
            ),
            "AUDIO_AUTO_TRANSCODE_QUALITIES_AAC" to mapOf(
                "desc" to "Bitrates for auto-transcoding (AAC).",
                "cat" to "Storage & Paths"
            ),
            "AUDIO_CUSTOM_PATH" to mapOf("desc" to "Path for custom uploaded audio.", "cat" to "Storage & Paths"),
            "AUDIO_LOSSLESS_FORMAT" to mapOf(
                "desc" to "Lossless container for audio the server produces (custom uploads, downloader imports): FLAC, WAV, AIFF or ALAC (Apple Lossless in an m4a file).",
                "cat" to "Storage & Paths"
            ),
            "PODCASTS_LIBRARY_PATH" to mapOf(
                "desc" to "Root folder of local podcast shows: one sub-folder per show, audio files inside become episodes.",
                "cat" to "Storage & Paths"
            ),
            "PODCASTS_IMPORTS_PATH" to mapOf(
                "desc" to "Folder where episodes of IMPORT-mode feed subscriptions are stored (<showId>/<episodeId>.<ext>).",
                "cat" to "Storage & Paths"
            ),
            "DATA_IMAGES_PATH" to mapOf("desc" to "Path for cached images/covers.", "cat" to "Storage & Paths"),
            "DATA_ANIMATED_IMAGES_PATH" to mapOf(
                "desc" to "Path for cached animated covers.",
                "cat" to "Storage & Paths"
            ),
            "DATA_QUIZZES_PATH" to mapOf(
                "desc" to "Path for the encrypted bundles of friend quizzes.",
                "cat" to "Storage & Paths"
            ),
            "DATA_COVER_ASSETS_PATH" to mapOf(
                "desc" to "Path containing cover asset packs (one directory with pack.json per pack).",
                "cat" to "Storage & Paths"
            ),
            "COVER_NSFW_PACKS_ENABLED" to mapOf(
                "desc" to "Whether NSFW cover asset packs may be used when a request opts in.",
                "cat" to "Covers"
            ),
            "COVER_AUTO_GENERATE" to mapOf(
                "desc" to "Whether covers are generated automatically for playlists and collections without one.",
                "cat" to "Covers"
            ),
            "COVER_AUTO_DEBOUNCE_SECONDS" to mapOf(
                "desc" to "Seconds to wait after the last content change before regenerating a cover.",
                "cat" to "Covers"
            ),
            "AUDIO_TRACKS_SECONDARY_PATH" to mapOf(
                "desc" to "Optional secondary audio path.",
                "cat" to "Storage & Paths"
            ),
            "YTDLP_CONFIG_PATH" to mapOf("desc" to "Path to yt-dlp.conf for yt-dlp.", "cat" to "Storage & Paths"),
            "TIDDL_AUTH" to mapOf(
                "desc" to "Optional Tidal client for tiddl in the form client_id;client_secret, the same value tiddl reads. When set, the credential server page sends it for tiddl sessions whenever the client id and secret fields are blank.",
                "cat" to "External Services"
            ),
            "GAMDL_APPLE_AUTH_PATH" to mapOf(
                "desc" to "Path to the Apple Account file of the gamdl importer (default ~/.gamdl/apple-auth.json). Sign in from the importer settings. gamdl rewrites the file on every run, so its folder must be writable.",
                "cat" to "External Services"
            ),
            "GAMDL_WVD_PATH" to mapOf(
                "desc" to "Optional path to a Widevine .wvd device that gamdl uses as fallback CDM.",
                "cat" to "External Services"
            ),
            "PODCAST_INDEX_API_KEY" to mapOf(
                "desc" to "Podcast Index (podcastindex.org) API key used to search podcast directories. Can also be stored through the admin settings card, which takes precedence.",
                "cat" to "External Services"
            ),
            "PODCAST_INDEX_API_SECRET" to mapOf(
                "desc" to "Podcast Index API secret belonging to PODCAST_INDEX_API_KEY.",
                "cat" to "External Services"
            ),
            "ACOUSTID_API_KEY" to mapOf(
                "desc" to "An AcoustID client API key used to identify songs without a MusicBrainz id by audio fingerprint. The Docker images set a default Synara key. Without a key, fingerprint matching is skipped. Overridable in the admin settings.",
                "cat" to "External Services"
            ),
            "PROXY_HOSTNAME" to mapOf(
                "desc" to "Hostname of the Synara proxy this server connects to. Empty means no proxy.",
                "cat" to "Proxy Configuration"
            ),
            "PROXY_CONTROL_PORT" to mapOf(
                "desc" to "Port of the Synara proxy. Behind an HTTPS reverse proxy, use its HTTPS port.",
                "cat" to "Proxy Configuration"
            ),
            "PROXY_SSL" to mapOf(
                "desc" to "Set to true when the Synara proxy is behind an HTTPS reverse proxy.",
                "cat" to "Proxy Configuration"
            ),
            "PROXY_NAME" to mapOf(
                "desc" to "Name of this server in the proxy's server list.",
                "cat" to "Proxy Configuration"
            ),
            "PROXY_ID" to mapOf(
                "desc" to "Id of this server on the Synara proxy, part of its address there (`<proxy>/<PROXY_ID>/`). Must be unique on the proxy, `proxy` and `instances` are reserved. When empty, a random id is used that changes with every restart.",
                "cat" to "Proxy Configuration"
            ),
            "PROXY_KEY" to mapOf(
                "desc" to "Shared key between the proxy and the servers it tunnels. The proxy refuses every server tunnel while its own PROXY_KEY is empty, and a server needs the same value to connect.",
                "cat" to "Proxy Configuration"
            ),
            "CREDENTIAL_SERVER_PORT" to mapOf(
                "desc" to "HTTP port of the credential server.",
                "cat" to "Credential Server"
            ),
            "CREDENTIAL_SERVER_ADMIN_KEY" to mapOf(
                "desc" to "Admin key of the credential server. The credential server requires it as X-Admin-Key for its admin routes and answers 503 while it is unset. A Synara server uses the same variable to manage a connected credential server.",
                "cat" to "Credential Server"
            ),
            "CREDENTIAL_SERVER_MASTER_KEY" to mapOf(
                "desc" to "Master key that encrypts the stored credentials and signing keys of the credential server. When empty, a key file is generated instead.",
                "cat" to "Credential Server"
            ),
            "CREDENTIAL_SERVER_KEY_FILE" to mapOf(
                "desc" to "Path of the generated master key file, used when no master key is set.",
                "cat" to "Credential Server"
            ),
            "CREDENTIAL_SERVER_ISSUER" to mapOf(
                "desc" to "Issuer claim of the tokens signed by the credential server.",
                "cat" to "Credential Server"
            ),
            "CREDENTIAL_SERVER_TOKEN_TTL_SECONDS" to mapOf(
                "desc" to "Lifetime of the access tokens issued by the credential server in seconds.",
                "cat" to "Credential Server"
            ),
            "CREDENTIAL_SERVER_DB_DRIVER" to mapOf(
                "desc" to "JDBC driver of the credential server database. Use org.postgresql.Driver for PostgreSQL.",
                "cat" to "Credential Server"
            ),
            "CREDENTIAL_SERVER_DB_URL" to mapOf(
                "desc" to "JDBC URL of the credential server database.",
                "cat" to "Credential Server"
            ),
            "CREDENTIAL_SERVER_DB_USER" to mapOf(
                "desc" to "Database user of the credential server (PostgreSQL only).",
                "cat" to "Credential Server"
            ),
            "CREDENTIAL_SERVER_DB_PASSWORD" to mapOf(
                "desc" to "Database password of the credential server (PostgreSQL only).",
                "cat" to "Credential Server"
            ),
            "CREDENTIAL_SERVER_URL" to mapOf(
                "desc" to "Base URL of a credential server this Synara server fetches third-party credentials from. Can also be set on the credential server settings page.",
                "cat" to "Credential Server"
            ),
            "CREDENTIAL_SERVER_CLIENT_ID" to mapOf(
                "desc" to "Client id this Synara server uses to authenticate at the credential server.",
                "cat" to "Credential Server"
            ),
            "CREDENTIAL_SERVER_CLIENT_SECRET" to mapOf(
                "desc" to "Client secret belonging to CREDENTIAL_SERVER_CLIENT_ID.",
                "cat" to "Credential Server"
            ),
            "YOUTUBE_API_KEY" to mapOf(
                "desc" to "Youtube API key for YouTube Data API v3 (Downloader).",
                "cat" to "Other"
            ),
            "WORKER_THREAD_MULTIPLIER" to mapOf(
                "desc" to "Multiplier for background worker threads. Scales the number of parallel tasks relative to CPU cores.",
                "cat" to "Other"
            ),
            "ENTITY_CHANGE_RETENTION_DAYS" to mapOf(
                "desc" to "How long (in days) recorded library changes are kept for clients that ask what changed since their last pull. A client that was away longer reads everything again.",
                "cat" to "Other"
            ),
            "VERSION_GROUP_REBUILD_QUIET_SECONDS" to mapOf(
                "desc" to "Seconds without a further album change before the versions of an album are grouped again. A value below 1 counts as 1.",
                "cat" to "Other"
            ),
            "VERSION_GROUP_REBUILD_MAX_WAIT_SECONDS" to mapOf(
                "desc" to "Longest time in seconds that album changes wait until the versions of an album are grouped again, even while further changes keep arriving. A value below VERSION_GROUP_REBUILD_QUIET_SECONDS counts as that value.",
                "cat" to "Other"
            ),
            "METRICS_ENABLED" to mapOf(
                "desc" to "Whether to collect RPC call usage metrics (invocation counts per call, per user, over time).",
                "cat" to "Metrics"
            ),
            "METRICS_FLUSH_INTERVAL_SECONDS" to mapOf(
                "desc" to "How often (in seconds) buffered in-memory call counts are flushed to the database.",
                "cat" to "Metrics"
            ),
            "METRICS_EVENT_LOG_RETENTION_HOURS" to mapOf(
                "desc" to "How long (in hours) individual call events are retained in the capped event log before pruning. Lifetime totals are never pruned.",
                "cat" to "Metrics"
            )
        )

        val varsFound = mutableMapOf<String, String?>()
        val pattern = Regex("\\$\\{([^}:]+)(:([^}]*))?}")

        yamlFiles.forEach { file ->
            if (file.exists()) {
                pattern.findAll(file.readText()).forEach { match ->
                    val varName = match.groupValues[1]
                    val hasColon = match.groupValues[2].startsWith(":")
                    val defaultVal = if (hasColon) match.groupValues[3] else null
                    if (!varsFound.containsKey(varName)) {
                        varsFound[varName] = defaultVal
                    }
                }
            }
        }

        val dockerDefaults = mutableMapOf<String, String>()
        if (dockerfile.exists()) {
            val dockerPattern = Regex("ENV\\s+([A-Z0-9_]+)=\"([^\"]+)\"")
            dockerPattern.findAll(dockerfile.readText()).forEach { match ->
                dockerDefaults[match.groupValues[1]] = match.groupValues[2]
            }
        }

        val categories = mutableMapOf<String, MutableList<Triple<String, String?, String>>>()
        varsFound.forEach { (varName, defaultVal) ->
            val info = varInfo[varName] ?: mapOf("desc" to "", "cat" to "Other")
            val cat = info["cat"] ?: "Other"
            categories.getOrPut(cat) { mutableListOf() }.add(Triple(varName, defaultVal, info["desc"] ?: ""))
        }

        // Generate .env
        val envContent = StringBuilder()
        categories.keys.sorted().forEach { cat ->
            envContent.append("# --- $cat ---\n")
            categories[cat]?.sortedBy { it.first }?.forEach { (varName, defaultVal, desc) ->
                if (desc.isNotEmpty()) envContent.append("# $desc\n")
                val displayVal = defaultVal ?: ""
                val value = if (displayVal.contains(" ") || displayVal.contains(":")) "\"$displayVal\"" else displayVal
                envContent.append("$varName=$value\n")
            }
            envContent.append("\n")
        }
        envFile.writeText(envContent.toString().trim() + "\n")

        // Generate Markdown
        val docContent = StringBuilder()
        docContent.append("# Environment Variables Documentation\n\n")
        docContent.append("This document describes the environment variables used by the Synara API and Proxy, based on the `application.yaml` configuration.\n\n")
        docContent.append("## Getting Started\n\n")
        docContent.append("You can define these variables in a `.env` file in the root of the project. An example file is provided in [`example.env`](../example.env).\n\n")
        docContent.append("Most variables have sensible defaults and are **optional**. Only variables without a default value in `application.yaml` (no `:` suffix) are strictly required to be provided by the environment.\n\n")
        docContent.append("### Default Precedence\n\n")
        docContent.append("1. **Environment Variables**: Any variable set in your environment (or `.env` file) takes highest precedence.\n")
        docContent.append("2. **Docker Defaults**: If running via Docker, variables set in the `Dockerfile` override standalone defaults.\n")
        docContent.append("3. **Standalone Defaults**: The default values defined in `application.yaml` are used if no other value is provided.\n\n")

        categories.keys.sorted().forEach { cat ->
            docContent.append("## $cat\n\n")
            docContent.append("| Variable | Description | Required | Default (Standalone) | Default (Docker) |\n")
            docContent.append("|:---|:---|:---:|:---|:---|\n")
            categories[cat]?.sortedBy { it.first }?.forEach { (varName, defaultVal, desc) ->
                val required = if (defaultVal == null) "Yes" else "No"
                val defaultDisplay = if (defaultVal.isNullOrEmpty()) "-" else "`$defaultVal`"
                val dockerDisplay = dockerDefaults[varName]?.let { "`$it`" } ?: "-"
                docContent.append("| `$varName` | $desc | $required | $defaultDisplay | $dockerDisplay |\n")
            }
            docContent.append("\n")
        }
        docsFile.writeText(docContent.toString())

        println("Successfully generated example.env and docs/ENVIRONMENT_VARIABLES.md")
    }
}

tasks.register<Exec>("installGitHooks") {
    group = "help"
    description = "Configures git to use the hooks in the .githooks directory"
    commandLine("git", "config", "core.hooksPath", ".githooks")
    doLast {
        println("Git hooks path updated to .githooks")
    }
}
