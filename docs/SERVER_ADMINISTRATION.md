# Server Administration

This page covers the parts of running a Synara server that are not about a single API call: backups and restores, setting a new server up from a backup or from another server, running behind a reverse proxy, the single sign-on through an OpenID Connect provider, the task monitor, the mDNS announcement on the local network, and the external services the server talks to on its own. Every environment variable mentioned here is listed in [ENVIRONMENT_VARIABLES.md](ENVIRONMENT_VARIABLES.md). The image cache has its own page, [IMAGE_CACHE.md](IMAGE_CACHE.md).

## Backups

A system backup is a ZIP file with a dump of the whole database and an index of the cover images. It is written by `BackupService` (`services/BackupService.kt`).

### When a backup runs

The `Database Backup` task (key `database-backup`, `services/schedule/DatabaseBackupWorker.kt`) has the default schedule `0 2 * * *`: every day at 02:00. Cron triggers are evaluated in the JVM's default time zone (`ZoneId.systemDefault()` in `CronTrigger`, `plugin-api/src/main/kotlin/dev/dertyp/plugins/Triggers.kt`). The Docker images and compose files set no `TZ`, so in a container the time is that of the container's default zone.

- **Run one now:** `IBackupService.createBackup()` starts the task in the background and returns `null` at once. `IScheduledTaskConfigurationService.triggerTask("database-backup")` does the same. Progress and the result (file name, size, number of images) appear in the task logs (`IScheduledTaskLogService`).
- **Change the schedule or turn it off:** `IScheduledTaskConfigurationService.updateConfiguration` with a `TaskConfiguration` for `database-backup`. The trigger can be a cron expression (UNIX style), an interval, "after another task" or manual only, and `enabled = false` switches the task off. Defaults are written on startup only for tasks that have no configuration yet, so a changed schedule survives restarts.

### Where backups go and what they contain

Backups are written to `BACKUP_DIR`. Without it a standalone server uses `~/.config/backups`. The Docker images set `/backups`, which the compose files mount as a volume.

A backup is named `backup-<yyyy-MM-dd_HH-mm-ss>.zip` in the server's local time, with `-2`, `-3` and so on appended when several are made within one second. It contains:

| Entry | Content |
|---|---|
| `schema.version` | The schema version of the database, checked before a restore. |
| `server.info` | A small JSON document with the server build that made the backup: `version`, `commitHash` and `buildTime`. Backups made before this entry existed do not have it. |
| `database.cbor.zst` | A dump of every table, including users, sessions, settings and the encrypted stored credentials. Derived search data is left out (see [ARCHITECTURE.md](ARCHITECTURE.md#migrations)). |
| `files.tree.cbor.zst` | An inventory of the audio folders: file names, sizes, the audio MD5 of FLAC, WAV and AIFF files, and the song's MusicBrainz id. It lists the audio files. It does not contain them. |
| `images.index.cbor.zst` | The path and content hash of every image file under `DATA_IMAGES_PATH`. |

The image bytes are not inside the ZIP. Each image is copied once into `BACKUP_DIR/blobs/`, named after its hash, and every backup that lists it shares that copy. A backup is therefore only complete together with the `blobs` folder next to it.

Audio files are not backed up. Keep your own copy of the music folders. Keep `CREDENTIALS_ENCRYPTION_KEY` (or the key file) with the backups as well, otherwise credentials stored through the admin settings cannot be read after a restore on another host.

### Retention

The server keeps the 10 newest backups. The limit is fixed in code (`maxBackups` in `BackupService`) and has no setting. After every backup and after every deletion through `IBackupService.deleteBackup`, the oldest `.zip` files in `BACKUP_DIR` beyond ten are deleted, ordered by modification time and then by the time stamp in the name. Image blobs that none of the remaining backups references are deleted with them. Every `.zip` file directly in `BACKUP_DIR` counts as a backup, so keep other archives elsewhere.

### Restoring

`IBackupService.listBackups()` lists the backups in `BACKUP_DIR`, and `IBackupService.loadBackup(fileName)` restores one of them. All backup calls are admin only. Each listed [BackupInfo](MODELS.md#devdertypservicesbackupinfo) carries `serverVersion`, `commitHash` and `buildTime` from the backup's `server.info` entry. Only that small entry is read, not the database dump. For a backup without the entry the three fields are null, and it lists and restores like any other.

A restore logs the server version, commit and build time from `server.info` before it imports anything, when the backup has the entry. The server build is not checked: which backups are refused depends only on `schema.version`.

A restore first replaces the database in one transaction and then copies the images from `BACKUP_DIR/blobs` back into `DATA_IMAGES_PATH`, adding only image files that are missing. The rules for which backups are refused (too old, from a newer server) are in the [README](../README.md#updating-from-001) and in [ARCHITECTURE.md](ARCHITECTURE.md#migrations). A refused backup changes nothing.

`loadBackup` runs inside the call and returns once the restore has finished (`BackupService.loadBackup`, `DbManagementService.importData`). The server keeps running: it does not exit, restart or reload anything afterwards. While the import runs, other database work waits for it on SQLite (see [ARCHITECTURE.md](ARCHITECTURE.md#migrations)). After it:

- Every session and API key is the one stored in the backup, because those tables are restored too.
- The change tracking starts again at the time of the restore (`EntityChangeRecorder.restartTracking`). `IEntityChangeService.getWindow` then reports that time as `availableSince`, so a client that keeps library data reads it again in full.
- Responses cached through `@Cached` are not cleared and are served until their cache duration runs out.
- Audio files are not touched. Songs whose files are missing on disk stay in the restored database with their old paths.

### Setting up a new server from a backup

`SETUP_FROM_BACKUP` is the path of a backup file on the server's file system, not a name inside `BACKUP_DIR`. It is checked on every startup (`Application.kt`) and only used when the database counts as empty: it has no songs and at most one user (the admin created from `CLIENT_ID` and `CLIENT_SECRET`).

- **Success:** the backup is restored and the process exits with status 0. As with `loadBackup`, the server build recorded in `server.info` is logged first when the backup has that entry. The compose files use `restart: unless-stopped`, which starts the server again. On that start the database is no longer empty and the variable is ignored.
- **Refused backup:** the reason is logged and the process exits with status 1 without changing anything.
- **File not found:** an error is logged and the server starts normally with its empty database.

The images of the restored backup are read from `blobs/` under the new server's own `BACKUP_DIR`. To move a server, copy the whole backup directory (the ZIP and the `blobs` folder), mount it as `BACKUP_DIR` and point `SETUP_FROM_BACKUP` at the ZIP inside it. Copy the music folders to the same paths the old server used, because the restored songs keep their file paths.

When both `SETUP_FROM_BACKUP` and `SETUP_FROM_MIRROR_URL` are set, only the backup is used.

### Playlist backups per user

Separate from the system backup, the `User Playlist Backup` task (key `user-playlist-backup`, also `0 2 * * *`) writes one JSON file per user with that user's playlists and their cover images to `BACKUP_DIR/user-playlists/` and keeps the 10 newest per user. Users list, restore and inspect their own files through `IUserPlaylistBackupService`.

## Mirroring from another server

Mirroring copies a library from one Synara server to another: songs with their audio files, albums, artists and their aliases, images, lyrics, playlists and, on request, users and likes. It is a one-off pull started by an admin on the receiving server. Nothing runs on a schedule and nothing is kept in sync afterwards. Running it again copies what is new and skips audio files that are already complete on disk.

The receiving server connects to the source server over kRPC (`RemoteMirrorService`) and logs in with an admin account of the source server, because the source side (`IMirrorService`) is admin only. Only one mirror runs at a time.

### The mirror page

`GET /admin/mirror` on the receiving server serves the mirror page (`routing/Mirror.kt`, script `static/mirror.js`). The page uses the sign-in of the [web admin](#web-admin): without an admin session it opens `/admin?next=%2Fadmin%2Fmirror`, which returns to the mirror page after the sign-in. It then calls the admin-only routes under `/admin/mirror/` on the same server. The page loads Tailwind from `cdn.jsdelivr.net`, so the browser needs internet access.

1. **Source server:** host, port, whether to use HTTPS/WSS, and an admin username and password of the source server.
2. **Connect & Preview** reads the source's song, album, artist and image counts, its users, playlists and user playlists.
3. **Selection (optional):** pick playlists, user playlists and users whose liked songs to copy. With a selection, only those songs and the albums, artists and images they need are copied. Without one, the whole library is copied.
4. **Quality:** `Source` copies the original files. The Opus options (510, 320, 256 or 128 kbit/s) let the source transcode, and the copies are stored as `.ogg`.
5. **Import mode** and **Target Local User**, described below.
6. **Start Synchronization.** Progress is streamed over Server-Sent Events from `/admin/mirror/progress`, which the page also opens again after a reload. **Stop** cancels the run.

The same operations are available to admin clients as `IRemoteMirrorService` over RPC and REST.

### Mirror and import mode

- **Mirror mode** (the default) keeps the ids of the source server. Images, artists, albums, songs and playlists are written under their original ids, so a second run finds the rows of the first one again.
- **Import mode** merges into an existing library. Everything gets new ids, and existing items are reused: images with the same content hash, artists with the same name, albums through the same lookup imports use (`AlbumService.getOrBulkCreateWithResult`), songs with the same title, album, track and disc number, explicit flag and tags, and playlists with the same name (for user playlists, only those of the target user), to which only the missing songs are added. Songs whose album could not be matched are skipped in this mode.

**Target Local User** assigns the copied user playlists to a user of the receiving server. Liked songs are only copied when a target user and at least one source user under "liked songs" are selected, and they become likes of the target user.

Audio files are stored under the receiving server's folders: a file from the source's custom-audio or tracks folders keeps its relative path below the matching local folder, anything else is stored as `<tracks>/<songId>.<ext>`.

### Source servers behind the Synara proxy

The source server can be one that is only reachable through the standalone [Synara proxy](ARCHITECTURE.md#reverse-proxy). Everything the mirror reads from the source goes over the kRPC websocket, which the proxy relays.

On the mirror page, tick **Use Proxy**, enter the proxy's host and port as the source host and port, and pick the source server from the instance list. The list comes from the proxy's public `GET /instances`. The receiving server then connects to `ws(s)://<proxyHost>:<port>/<instanceId>`.

The mirror page and its `/admin/mirror/` routes are served by the receiving server itself. They are hand-written routes, which the proxy's allowlist refuses with `404`, so open the page at the receiving server's own address, not through a proxy URL.

### Setting up a new server by mirroring

`SETUP_FROM_MIRROR_URL`, `SETUP_FROM_MIRROR_USERNAME` and `SETUP_FROM_MIRROR_PASSWORD` run a mirror at startup, under the same "empty database" condition as `SETUP_FROM_BACKUP` (no songs, at most one user). All three have to be set.

The startup mirror runs in import mode, copies the whole library and also copies all user accounts of the source server with their password hashes, so the old logins keep working. It uses the source quality. When it has finished, successfully or not, the process exits with status 0 and is started again by the restart policy.

Only the scheme, host and port of `SETUP_FROM_MIRROR_URL` are used. Without a scheme `http://` is assumed, and without a port the server uses `8080`, also for `https://` URLs. A path is ignored, so a source behind the Synara proxy cannot be used here. Use the mirror page for that.

## Web admin

`GET /admin` serves the web admin, a page for administrators to run the server from a browser. It shows the same server pages as the apps: the server settings, credentials, shared listens, Philips Hue, the importer and whatever plugins add. The server describes these pages (see [Server-Driven UI](SERVER_DRIVEN_UI.md)), so a new one appears here without a change to the web admin.

- **Sign-in.** The page asks `/auth/loginOptions` and shows the password form, the button of the [single sign-on](#single-sign-on-openid-connect), or both. With `PASSWORD_LOGIN` set to `admins` or `off` the button comes first, and with `off` there is no form. The password form posts to `/authenticate`. The page keeps the tokens in the `synara-auth` and `synara-refresh` cookies and renews them through `/refresh-token`. Only admin accounts get past the login. Other accounts see an error and are signed out again.
- **Navigation.** The sidebar lists the task monitor and the entries of the `admin.dashboard`, `settings` and `library` slots. A group without entries is hidden. An open page is part of the address (`/admin#/page/<id>?<params>`), so reload, back and bookmarks work.
- **Live pages.** A page follows changes on the server while it is open, for example the import queue and the import log. What you typed into a form stays when the page updates. The connections are closed while the browser tab is in the background.
- **Personal settings.** Entries of the `settings` slot belong to the account you signed in with, as in the apps.
- **Language.** Texts from the server follow the browser's language. The web admin's own texts are English.
- **What only the apps can do.** Opening an album, artist, playlist, song or user and the external search. The page shows a message when an entry leads there. The barcode scanner is not shown.
- **Links.** Only `http` and `https` links are opened. When the server answers an action with a link, for example the login page of a streaming service, the page shows a dialog with that link.

The page is a hand-written route (`routing/AdminPages.kt`). Its files are in `static/admin/`:

| File | Content |
|---|---|
| `shell.js`, `admin.css` | Header, navigation, addresses, dialogs, messages and the shared styles |
| `session.js` | Sign-in, tokens and requests |
| `signin.js` | Helpers of the sign-in: PKCE, the answer of the single sign-on and the page to return to |
| `sse.js` | Event streams with reconnect |
| `ui-host.js` | Server pages and slots, live updates and actions |
| `ui-renderer.js`, `ui.css` | The components and forms |
| `icons.js` | The icons |

There is no build step. The page uses Preact with htm from one file in the repository, `static/vendor/preact-htm.js`: the unmodified `preact/standalone.module.js` of the npm package `htm` 3.1.1 (htm under the Apache License 2.0, the bundled Preact 10 under the MIT License). The page itself needs no internet access. Server pages can show pictures from other hosts, such as covers in a playlist import.

Like the mirror page, `/admin`, `/admin/tasks` and `/admin/upload` are refused by the [Synara proxy](ARCHITECTURE.md#reverse-proxy), so open them at the server's own address.

### Task monitor

`GET /admin/tasks` opens the task monitor, the "Tasks" entry of the web admin (script `static/admin-tasks.js`, styles `static/admin-tasks.css`). It has its own address, but the sign-in, header and navigation are those of the web admin. It shows what the scheduler is doing: the tasks running now with their progress and last log lines, when every task runs next, which tasks run after which (`afterTask` chains), the one-off runs queued after a library index, the event tasks, and the last ten runs of each task.

- **Live data.** The page loads `GET /scheduledTaskConfiguration/taskOverview` and then follows `GET /scheduledTaskConfiguration/observeTaskOverview` (Server-Sent Events). The header shows when the last update arrived. A dropped stream is opened again on its own.
- **List and Tree.** The list can be sorted by any column, filtered by trigger type, status and search text, and grouped by trigger type or time of day. The tree shows the `afterTask` chains under their first task, the post-index runs under a "Library indexed" block and everything else as standalone tasks. View, filters and the selected task are kept in the URL, so a reload shows the same view.
- **Actions.** Run now (`triggerTask`), Cancel for a running task (`cancelTask`, the run is stored as failed with "Cancelled by an administrator"), Enable or Disable, and Edit trigger (cron, interval in seconds, after another task, or manual), all through `PUT /scheduledTaskConfiguration/configuration`. An invalid trigger is refused by the server, and the page shows its message. Queued tasks without a key can't be started, cancelled or edited.
- **Times** are shown in the browser's time zone. Cron expressions run in the server's time zone. A next run marked with "≈" is an estimate for a task that runs after another one: the next run of the task it waits for plus that task's last successful duration.

### Upload music

`GET /admin/upload` opens the bulk upload, the "Upload music" entry of the web admin (script `static/admin-upload.js` with the modules in `static/admin-upload/`, styles `static/admin-upload.css`). The script is loaded only when the page is opened.

- **Adding files.** Files, folders and zip archives can be dropped anywhere on the page or chosen with the file and folder pickers. FLAC, WAV, AIFF, ALAC/M4A, MP3, Ogg and Opus are taken; lossy files are marked, because the server converts them to its lossless storage format. Zip archives are unpacked in the browser (stored and deflate entries, ZIP64; encrypted entries are skipped); a stored entry is a slice of the archive, a deflated one is unpacked into a Blob. Images named like `cover`, `folder` or `front` become the album cover.
- **Reading the details.** The page reads the tags itself (FLAC and Ogg Vorbis comments, ID3v2.2 to 2.4 and ID3v1, MP4 atoms, RIFF INFO, AIFF), the embedded cover and the length, and falls back to the path: `Artist - Album (Year)/CD2/01 - Title.flac`, `1-03 Title`, `Disc 2` folders. Files are grouped into albums by MusicBrainz release id, then by album and album artist tags, then by folder.
- **MusicBrainz.** Every album is looked up through the server (`/musicBrainz/release/{id}`, `/musicBrainz/releaseByBarcode`, `/musicBrainz/release`, then the other editions with `/musicBrainz/releasesByReleaseGroup/{id}`). The candidates show track count, date, country, format and barcode. Using a release maps its tracks to the files by disc and track number, title and length (within 3 s), fills in titles, artists, numbers, ISRCs, MusicBrainz ids, date and barcode, and shows how sure each match is; a match can be changed per file. A release can also be searched by name or by its MusicBrainz link. The cover is not fetched from the Cover Art Archive, as the server has no route that hands out its images; the embedded, folder or dropped cover is kept.
- **Library checks.** `/album/search` and `/album/byMusicBrainzId/{mbId}` show an album that is already in the library; "Add to this album" copies its name, album artists, barcode and MusicBrainz id onto the files. `/song/byOriginalTracks` (by ISRC) and `/song/byMusicBrainzId/{musicBrainzId}` mark files that are already in the library.
- **Editing.** Album fields apply to all tracks of the album. Track cells are edited in place (Enter and the arrow keys move between cells, Escape restores the value). Rows are selected with click, Shift-click, Ctrl-click or the select-all box; the bar at the bottom sets a field on all selected tracks, fills down, numbers them, applies title case, moves "feat." artists from the title into the artists, moves tracks into another or a new album, or removes them. Albums can be merged or removed, and a cover is replaced by dropping an image on it. Undo (button or Ctrl+Z) reverts the last change.
- **Checks.** A missing title or artist, a malformed number or date and an unreadable file are errors and block the upload. Missing album names, duplicate track numbers, files already in the library and uncertain matches are warnings; the upload asks once before it goes ahead.
- **Upload.** Two files at a time, each as `multipart/form-data` to `POST /customAudio/upload` with the parts `metadata` (the edited details as CustomMetadata JSON), `cover` (only when the cover was replaced or comes from the folder or archive) and `file` (the File or Blob itself, not read into memory). After the bytes are sent the file shows "Processing on the server" until the server has converted, tagged and indexed it. The answer is the id of the stored file, so the page then looks for the song whose path contains that id (`/song/byMusicBrainzId/{musicBrainzId}`, `/song/byOriginalTracks`, `/song/search`) and links the song and its album; if it is not found, it links the album search. Uploads can be cancelled while they are waiting or sending, failed ones retried. The page warns before it is closed while files are still waiting.

## Behind a reverse proxy

A reverse proxy such as nginx, Caddy or Traefik in front of Synara connects to the server itself, so the server sees the address of the reverse proxy and not that of the user. All users then share one address in the session list, for the throttling of failed logins and for the limits of the single sign-on, and one user can lock out everybody. Tell the server which peers are reverse proxies:

```bash
TRUSTED_PROXIES=127.0.0.1,172.18.0.0/16
```

- The value is a comma separated list of IPv4 and IPv6 addresses or CIDR ranges. Host names are not possible. An entry that cannot be read is logged and ignored.
- For a connection from one of these addresses the server takes the client from the header `X-Forwarded-For`: the last entry that is not in the list itself. The reverse proxy has to append the address of its peer to that header, in nginx with `proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;`.
- From every other address the header is ignored, because anybody can send it. So list only the reverse proxies and never the network of your users, who could then claim any address.
- In a container the reverse proxy often has an address of the container network. While the list is empty, the server logs one warning with the address it saw when a request from a local address carries `X-Forwarded-For`.

The standalone [Synara proxy](ARCHITECTURE.md#reverse-proxy) reads the same variable for a reverse proxy in front of it. The two settings are separate: set it on the Synara proxy for connections that arrive there, and on the server for connections that reach the server directly. The server gets the client address from the Synara proxy without any setting and never uses `X-Forwarded-For` for it.

## Single sign-on (OpenID Connect)

Users can sign in through an OpenID Connect provider next to their password. The provider only checks who the user is. Synara keeps its own accounts and sessions. Without this configuration nothing changes. How clients use it is described in [AUTHENTICATION.md](AUTHENTICATION.md#single-sign-on), and every variable is listed in [ENVIRONMENT_VARIABLES.md](ENVIRONMENT_VARIABLES.md).

### Setting it up

1. **Decide the public address.** `OIDC_PUBLIC_URL` is the address the browser of a user reaches this server at, for example `https://music.example.com`.
2. **Register a client at the provider** for the authorization code flow, with the redirect URI `<OIDC_PUBLIC_URL>/oidc/callback`.
3. **Set the variables.** The first three turn the sign-in on.

   ```bash
   OIDC_ISSUER=https://id.example.com
   OIDC_CLIENT_ID=synara
   OIDC_PUBLIC_URL=https://music.example.com
   OIDC_CLIENT_SECRET=…
   OIDC_LABEL=Example ID
   ```

   If a reverse proxy terminates HTTPS in front of the server, also set [`TRUSTED_PROXIES`](#behind-a-reverse-proxy). Otherwise all users share one address, and with it the limit of 300 started sign-ins in 10 minutes.

4. **Restart the server.** A configuration that is incomplete or invalid leaves the single sign-on off. The server still starts and logs each problem as `OpenID Connect sign-in is off: …`.
5. **Connect your admin account.** Sign in to the [web admin](#web-admin) with your password, open **Single sign-on** under the settings entries, choose **Connect**, open the link, sign in at the provider and confirm on the page that follows. An app with server-driven UI offers the same entry in its settings.
6. **Test it.** Log out and use the button `Sign in with <label>`. In an app the browser also asks **Sign in to Synara?** before it returns to the app. Users should only agree when they started the sign-in themselves.
7. **Only now, if you want, restrict the password login** with [`PASSWORD_LOGIN`](#turning-off-the-password-login).

The issuer and every address must use `https`. `http` is accepted only for a loopback address (`localhost`, `127.x.x.x` or `[::1]`), so a provider reached over `http` under a container name is refused.

### What the provider has to offer

- A discovery document at `<OIDC_ISSUER>/.well-known/openid-configuration` whose `issuer` is exactly `OIDC_ISSUER`, including a trailing slash if the provider states one. The server does not follow redirects, and its Java runtime has to trust the certificate.
- The authorization code flow with PKCE (`S256`). With `OIDC_CLIENT_SECRET` the server authenticates at the token endpoint with `client_secret_basic`, or with `client_secret_post` when the provider only offers that. Without a secret, register a public client.
- ID tokens signed with `RS256`, `RS384`, `RS512`, `ES256`, `ES384` or `ES512`. `HS*` and unsigned tokens are refused.
- The scopes in `OIDC_SCOPES` (default `openid profile email`). Creating accounts needs the claim `preferred_username`, and `name` becomes the display name. For [group mapping](#mapping-provider-groups) the provider has to send the groups claim, in the ID token or from the userinfo endpoint. Some providers only do so when a further scope is requested, which you add to `OIDC_SCOPES`.

The server contacts the provider at the first sign-in, not at startup, so a provider that is down never stops the server from starting.

### Several web addresses

The web admin can only finish a sign-in at `/admin` below `OIDC_PUBLIC_URL` or below one of the addresses in `OIDC_WEB_URLS`. List every further address you open it at:

```bash
OIDC_WEB_URLS=https://music.lan.example.com,https://music.example.org
```

The redirect URI at the provider stays the one below `OIDC_PUBLIC_URL`, so the browser must be able to reach that address too. A web admin opened at a plain `http` address of your network cannot use the single sign-on.

### Behind the Synara proxy

A server that is reached through the standalone [Synara proxy](ARCHITECTURE.md#reverse-proxy) uses its instance address:

```bash
PROXY_ID=home
OIDC_PUBLIC_URL=https://proxy.example.com/home
```

- Set `PROXY_ID`. Without it the server gets a new random id at every start, and the address registered at the provider stops working.
- The proxy needs to be served over HTTPS, see [Proxy configuration](ARCHITECTURE.md#proxy-configuration).
- The callback passes through the proxy, so apps can sign in and connect accounts that way.
- The proxy does not serve the web admin, so `/admin` below the instance address is refused as a return address, also when it is listed in `OIDC_WEB_URLS`. To use the single sign-on in the web admin, add the server's own address to `OIDC_WEB_URLS`.
- If a reverse proxy serves HTTPS in front of the Synara proxy, set `TRUSTED_PROXIES` on the Synara proxy, see [Behind a reverse proxy](#behind-a-reverse-proxy).

**Instances on one Synara proxy have to trust each other.** They share one web origin, because they differ only in the path, and one `PROXY_KEY`. A browser does not separate them, so a page served by one instance can reach what a browser stores for the others, and whoever has the key can register an instance under any free id. Put servers whose operators do not trust each other behind separate Synara proxies with their own host names and keys.

### Connecting and disconnecting accounts

An identity is recognised by the issuer and its subject, never by user name or email address. An account holds one identity, and an identity belongs to one account.

- **Users** connect and disconnect under **Single sign-on** in their settings. Disconnecting is refused when the user could not sign in afterwards, because the account has no password or `PASSWORD_LOGIN` does not allow them to use it.
- **Admins** see all connected identities under **Single sign-on (admin)** on the admin dashboard and can remove any of them. The confirmation says when the user can then no longer sign in.

An API key cannot do any of this, whatever its permissions are, because a connected identity would outlive the key. Removing a connection does not end sessions that exist. Backups contain the connections. [Mirroring](#mirroring-from-another-server) does not copy them.

### Creating accounts at the first sign-in

By default only connected identities can sign in, and everybody else gets the error `not_linked`. With `OIDC_CREATE_ACCOUNTS=true` the server creates an account for an unknown identity. The user name is the `preferred_username` of the provider and the display name its `name`. The account is no admin and has no capabilities, apart from [mapped groups](#mapping-provider-groups).

Everybody the provider lets sign in to this client gets an account, so limit that at the provider.

The user name is stored in its normalized Unicode form (NFKC), so for example full-width letters become normal ones. A name with control characters, invisible characters or unusual spaces is refused with `username_missing`, because it could pass for the name of somebody else.

When the user name already exists, in any spelling of upper and lower case, the sign-in is refused with `username_taken`. The owner of that account signs in with the password and connects the identity.

A created account has no password, and there is no function to set one. It can only sign in through the provider. If its connection is removed, it cannot sign in anymore.

### Mapping provider groups

```bash
OIDC_ADMIN_GROUPS=synara-admins
OIDC_CAPABILITY_GROUPS='EDIT=music-editors,staff;DELETE=staff;IMPORT=music-editors'
OIDC_GROUPS_CLAIM=groups
```

Admins are the members of any group in `OIDC_ADMIN_GROUPS` (separated by commas). `OIDC_CAPABILITY_GROUPS` lists `CAPABILITY=group,group` entries separated by semicolons. The capabilities are `IMPORT`, `EDIT`, `DELETE` and `PODCAST_EDIT`, and [PERMISSIONS.md](PERMISSIONS.md) lists what they open. Group names are compared exactly, including upper and lower case. A group name that contains a comma cannot be configured, and neither can one with a semicolon in `OIDC_CAPABILITY_GROUPS`.

- The mapping is applied at every sign-in through the provider, in both directions: the right is granted to members and revoked from everyone else. It is not applied when a session is refreshed, at a password login or when an identity is connected.
- Only mapped rights are touched. Without `OIDC_ADMIN_GROUPS`, admin rights stay managed in Synara, and so does every capability without an entry.
- A provider that sends no groups claim counts as "in no group", so mapped rights are revoked. The server logs a warning.
- The last remaining admin is never demoted.

### Turning off the password login

`PASSWORD_LOGIN` is `everyone` (default), `admins` or `off`. With `admins` only admins may use their password, with `off` nobody. It applies only while the OpenID Connect configuration is complete. Otherwise the server ignores it, logs an error and accepts passwords from everyone.

Before you change it, make sure that every user who needs to sign in has a connected identity, or that the server creates accounts. Note what stops working:

- Apps that do not offer the single sign-on cannot sign in anymore.
- Another server cannot [mirror](#mirroring-from-another-server) from this one with an account that may not use its password, because mirroring signs in by password. With `off` it cannot mirror at all, including `SETUP_FROM_MIRROR_URL`.

Sessions that exist stay valid. API keys, device sessions and the Subsonic API are not affected.

### Getting back in

If nobody can sign in, for example because the provider is down, set `PASSWORD_LOGIN=everyone` and restart. Accounts with a password work again.

If no admin with a known password is left, also set `CLIENT_ID` to a user name that does not exist yet and `CLIENT_SECRET` to its password. The server creates that admin at startup. Changing only `CLIENT_SECRET` does not reset the password of an existing account.

### Access revoked at the provider

Synara asks the provider only during a sign-in. Disabling a user or removing them from a group at the provider does not end existing Synara sessions and does not change rights until that user signs in through the provider again. A user ends their own sessions in the session list, see [Sessions and logging out](AUTHENTICATION.md#sessions-and-logging-out). API keys of the account keep working as well.

### Changing the issuer

Connections are stored under the issuer. After `OIDC_ISSUER` changes, the old ones no longer match, and every user has to connect again with the password. Accounts that were created at a sign-in have no password and cannot do that. With `OIDC_CREATE_ACCOUNTS=true` their next sign-in is refused with `username_taken`. Set `PASSWORD_LOGIN=everyone` before such a change.

### Troubleshooting

The user sees only a short error. The reason is in the server log.

| Log message | What to check |
|---|---|
| `OpenID Connect sign-in is off: …` | The variable named in the message. |
| `The discovery document names the issuer "…" and not "…" from OIDC_ISSUER` | Set `OIDC_ISSUER` to the first value exactly. |
| `The … of the OpenID Connect provider cannot be reached: …` | Whether the server can reach the provider from where it runs, and whether it trusts its certificate. |
| `The … of the OpenID Connect provider answered <status> (…)` | The value in brackets is the error of the provider. At the token endpoint, check client id, secret and redirect URI. |
| `The provider supports neither client_secret_basic nor client_secret_post at its token endpoint` | The client authentication method at the provider. |
| `The ID token of the OpenID Connect provider was refused: …` | The reason follows. For an exception about expiry or time, check the clocks of both hosts (60 seconds of difference are allowed). Also check the signing algorithm and the client id. |
| `The callback names another issuer than OIDC_ISSUER` | `OIDC_ISSUER`. |
| `The OpenID Connect provider ended the sign-in with the error "…"` | The error is from the provider, for example a scope it does not allow for this client. |
| `The provider sent no "…" claim for "…", the mapped rights are treated as if the user was in no group` | `OIDC_GROUPS_CLAIM`, `OIDC_SCOPES` and the claims the provider sends for this client. |
| `"…" is in no admin group, but stays admin as the last remaining one` | `OIDC_ADMIN_GROUPS` and the groups of that user. |

A browser that shows `This sign-in is no longer valid` came back after more than 10 minutes, used the same return twice, or the server was restarted in between. A sign-in refused because of the redirect address means that the web admin was opened at an address missing from `OIDC_PUBLIC_URL` and `OIDC_WEB_URLS`, or at the instance address on the Synara proxy.

`This confirmation is no longer valid` means that the page that asks for confirmation was open for more than 5 minutes or was used before.

`Too many sign-in attempts` for users who hardly ever sign in means that all of them share one address, see [Behind a reverse proxy](#behind-a-reverse-proxy).

## Discovery on the local network (mDNS)

On startup the server announces itself over mDNS (`plugins/JmDNSPlugin.kt`, installed in `Application.kt`):

| Field | Value |
|---|---|
| Service type | `_synara-api._tcp.local.` |
| Instance name | `synara-api` |
| Port | the HTTP port (`PORT`, default `8080`) |
| TXT properties | none |

The announcement is bound to the address `InetAddress.getLocalHost()` resolves to on the server's host or container, with that host name. There is no setting to turn it off or to change the name. When the registration fails, the error is logged and the server starts normally. The same mDNS instance is used to look for Philips Hue bridges.

In Docker, discovery only works when the server container uses host networking (`network_mode: host`). Multicast does not leave a Docker bridge network, so on a bridge network the announcement stays inside it, and the Hue bridge search over mDNS cannot see the LAN either. `docker-compose.yml`, `docker-compose-prod.yml` and `truenas-custom-app.yml` use `network_mode: host`. `docker-compose.server.yml` puts the server on the bridge network `proxy` with a published port, so it is not discoverable over mDNS.

## External services

### Link resolver

The link resolver (`services/metadata/LinkResolverService.kt`) turns a link, an ISRC or a UPC into links to the same song or album on other streaming platforms. The key comes from `LINKRESOLVER_API_KEY`, the credential settings page, or a credential server (`linkresolver.api`). Without a key, all of the following is skipped.

- **Provider links:** the `Provider Enrichment Worker` task (it runs after `Recent Release Worker`) resolves the ISRC of a song or the UPC of an album first and then the platform links it already has, and stores every link it finds with the song or album.
- **Release tracking:** recent and upcoming releases of library artists, found through MusicBrainz and the Apple Music catalogue, get links on the other platforms.
- **Import by code:** an import request that is an ISRC or a UPC is resolved to a link that one of the enabled importers can handle.
- **Clients:** `ILinkResolverService.resolvePlatformLinks` (REST `GET /linkResolver/resolvePlatformLinks`) resolves links for a client without changing the library.

Only links whose host the resolver supports are sent to it. The server reads that list from `GET /supported` on startup and again once its copy is older than 24 hours, and until then uses a built-in list (Spotify, Tidal, Apple Music, Deezer and Shazam).

#### Address and self-hosting

`LINKRESOLVER_URL` sets the address of the link resolver. It defaults to `https://linkresolver.synara.audio`, and an empty value uses that default as well. The link resolver can be self-hosted, so a server can point this at its own instance, for example `http://linkresolver.lan:8080`. A trailing slash is ignored, and without a scheme `http://` is assumed. The address may contain a path. With `https://example.com/linkresolver` the server calls `https://example.com/linkresolver/supported` and `https://example.com/linkresolver/resolve`. The address is read once on startup, so a change needs a restart. The key setting stays the same, and a self-hosted link resolver gets whatever key is set for it.

A link resolver host has to answer two requests. Both are `GET` requests with the key in the `X-API-Key` header. The answers are JSON with `Content-Type: application/json`. Fields the server does not know are ignored.

- **`GET <address>/supported`** returns the link hosts the resolver accepts, as `{"urlHosts": ["open.spotify.com", "*.music.apple.com"]}`. An entry is either an exact host or `*.` followed by a domain, which matches the domain itself and every subdomain. The server removes a leading `www.` from a link's host before it compares. The fields `isrc` and `upc` may be present but are not used. When the answer is not a 2xx status, cannot be read, or has an empty `urlHosts`, the server keeps the list it had.
- **`GET <address>/resolve`** takes exactly one of the query parameters `url`, `isrc` or `upc` and returns `{"links": {"spotify": "https://open.spotify.com/track/…", "tidal": "https://tidal.com/track/…"}}`. The server uses the link values and ignores the names. Any status outside 2xx, an answer it cannot read, or an empty `links` object counts as no result.

When the server has several of these for one song or album, it asks with the ISRC first, then with the UPC, and then with each supported link in turn, and stops at the first answer that has links. ISRC and UPC requests are sent whether or not the resolver announced them in `/supported`.

Without a key the server sends no request to the link resolver, not even `/supported`, whatever `LINKRESOLVER_URL` says. A request that fails is logged and counts as no result. Requests to the link resolver's host are spaced at least 10 ms apart. The server also slows down when an answer carries `X-RateLimit-Limit`, `X-RateLimit-Remaining` and `X-RateLimit-Reset-In` (seconds). `updateRateLimit` in `core/HttpClient.kt` lists the other spellings it accepts. On a `429` it waits, for `Retry-After` when the answer has it, and tries again, up to three attempts in all.

### TheAudioDB

TheAudioDB (`services/metadata/TheAudioDBService.kt`, `https://www.theaudiodb.com/api/v1/json`) fills in metadata the library is missing:

- **Artists:** biography, genres and styles, and an artist image, for artists without an image or without a biography.
- **Albums:** genres and styles, and a cover for albums without one.
- **Songs:** genres for songs that have none.

Items with a MusicBrainz id are looked up by that id. Artists without one are searched by name. An item that was checked is checked again after 30 days at the earliest. The lookups run in the nightly task chain `MusicBrainz Worker` (00:00), `Genre Metadata Worker`, `Artist Image Worker` and `Fetch Metadata (TheAudioDB)`. TheAudioDB is also the first source the artist image task asks.

There is no environment variable for the TheAudioDB key. A key stored on the credential settings page, or `theaudiodb.api` from a credential server, is used. Without one, a server without a credential server uses TheAudioDB's public key `123`.

### Philips Hue

Philips Hue support (`services/hue/`, `IHueService`) lets each user's lights follow that user's playback. Bridges, pairings and light settings belong to the user who created them. Another user pairs the same bridge separately.

- **Pairing:** the server finds bridges over mDNS (`_hue._tcp.local.`) and through `https://discovery.meethue.com/`, and pairs with a bridge at a private LAN IPv4 address once its link button is pressed within 30 seconds. The server talks to the bridge directly, so it has to be able to reach the bridge on the local network.
- **Trigger:** the lights react to the now-playing state a client reports with `IScrobbleService.nowPlaying` or `reportPlayback`. A user's lights only change while that user's client reports playback.
- **Colours:** on every new song the colours come from the song's cover (its palette and primary colour, the album cover when the song has none), and the brightness from the link's intensity and the song's energy and loudness from audio analysis.
- **Targets:** lights, rooms, zones and at most one entertainment area per bridge link. An entertainment area is streamed over the Hue Entertainment API at up to 25 frames per second.
- **Motion:** `OFF` sets the colours once per song. `SLOW` rotates the palette with long crossfades. `TEMPO` and `BASS` rotate it once per bar of the song's tempo and let brightness follow the loudness or the bass energy.
- **Transitions:** a fixed duration (400 ms by default) or one derived from the song's tempo, sent early by a latency offset (150 ms by default, up to 1000 ms).
- **When playback stops:** 3 seconds after the now-playing state is cleared the lights are left as they are, turned off, or set to chosen Hue scenes, depending on the link's stop mode.

`IHueService.status()` returns the time of the last command, the last error and the colours currently applied. The settings page is the `core.hue` contribution, open to every user ([SERVER_UI_CONTRIBUTIONS.md](SERVER_UI_CONTRIBUTIONS.md)).
