# Synara Listen Backup

The listen-backup receiver is a small standalone service that stores a copy of a Synara server's listening history (server-side scrobbles) in its own database. The Synara server pushes listens to it incrementally through the `Listen Backup` background task, so a lost or corrupted main database does not take the listening stats with it.

Only listens recorded by the server itself (`source = LOCAL`) are backed up; ListenBrainz-imported listens can always be re-imported from ListenBrainz.

## How it works

1. Every listen row on the server carries an `updatedAt` timestamp that is bumped on insert and on every later change (for example when an unmatched listen is linked to a song).
2. The `Listen Backup` task selects all local listens with `updatedAt` newer than the stored cursor, sends them in batches to the receiver, and advances the cursor after each acknowledged batch.
3. The receiver upserts by listen id, so re-sending the same rows is harmless and changed rows overwrite their previous copy.
4. `resetCursor` on the server forces a complete re-push on the next run.

## Running the receiver

### Using Gradle

```bash
./gradlew :listen-backup:run
```

The receiver listens on port `8082` by default and stores listens in `listens.db` (SQLite) in the working directory.

### Using Docker

```bash
docker build -t synara-listen-backup -f Dockerfile.listen-backup .
docker run -p 8082:8082 -e BACKUP_KEY=change-me -v ./listen-backup-data:/data synara-listen-backup
```

Pre-built images: `ghcr.io/dertyp7214/synara-listen-backup:latest-dev`. A ready-made `docker-compose.listen-backup.yml` is included:

```bash
BACKUP_KEY=change-me docker compose -f docker-compose.listen-backup.yml up -d
```

### Environment variables

| Variable      | Default                       | Description                                                       |
|---------------|-------------------------------|-------------------------------------------------------------------|
| `PORT`        | `8082`                        | HTTP port.                                                        |
| `BACKUP_KEY`  | *(empty)*                     | Shared secret; requests must send it as `X-Backup-Key`. Empty disables the check (not recommended). |
| `DB_DRIVER`   | `org.sqlite.JDBC`             | JDBC driver. Use `org.postgresql.Driver` for PostgreSQL.          |
| `DB_URL`      | `jdbc:sqlite:listens.db`      | JDBC URL (`jdbc:sqlite:/data/listens.db` in the Docker image).    |
| `DB_USER`     | *(empty)*                     | Database user (PostgreSQL only).                                  |
| `DB_PASSWORD` | *(empty)*                     | Database password (PostgreSQL only).                              |

## HTTP API

| Method | Path                  | Auth | Description                                                          |
|--------|-----------------------|------|----------------------------------------------------------------------|
| `GET`  | `/health`             | no   | `{ ok, listenCount }`                                                |
| `GET`  | `/status?serverId=`   | yes  | `{ serverId, listenCount, lastReceivedAt, maxUpdatedAt }` for a server (or all servers when omitted). |
| `POST` | `/listens`            | yes  | Body `{ serverId, listens: [...] }`; upserts every listen by id and returns `{ received }`. |
| `GET`  | `/listens?serverId=&afterUpdatedAt=&afterId=&limit=` | yes | One page of a server's listens, ordered by `(updatedAt, id)`, as `{ listens, hasMore }`. `serverId` is required. `limit` defaults to 1000 and is capped at 10000. Pass the `updatedAt` and `id` of the last listen of a page as `afterUpdatedAt`/`afterId` to get the next one. |
| `GET`  | `/servers`            | yes  | Every server id the receiver holds listens for, as `[{ serverId, listenCount, lastReceivedAt, maxUpdatedAt }]`, most recently active first. |

The wire models live in the `common-listen-backup` module (`dev.dertyp.listenbackup`).

## Configuring the Synara server

Backup settings are managed by admins through `IListenBackupService` (RPC and REST):

- `updateConfig(ListenBackupConfig(enabled, url, key, batchSize))` — store the receiver URL and key. Passing `key = null` keeps the previously stored key.
- `testConnection(config?)` — probe the receiver and report how many listens it already holds for this server.
- `syncNow()` — run a push immediately.
- `resetCursor()` — re-push everything on the next run.
- `getState()` / `observeState()` — configuration (without the key), server id, last sync time, last error and the number of pending listens.
- `listRemoteServers()` — the server ids the receiver holds listens for, with this server's own id marked.
- `restore(sourceServerId?, unknownUserTarget?, adoptServerId)` — pull listens from the receiver back into this server (see below).

The `Listen Backup` scheduled task runs every hour at minute 30 by default and does nothing until the backup is enabled and a URL is configured. Its schedule can be changed like any other task through `IScheduledTaskConfigurationService`.

## Restoring listens

After a server loss the listens on the receiver can be pulled back into a Synara server with `restore` (admin only, RPC and REST `POST /listenBackup/restore`). It only needs a receiver URL (and key), the backup does not have to be enabled.

- **Source id**: without `sourceServerId` the server restores the listens stored under its own server id. A fresh installation has a new random id, so pass the id of the old server instead. `listRemoteServers()` shows every id the receiver knows, with its listen count and last upload time.
- **What is inserted**: the receiver is read page by page (`batchSize` listens per request). A listen whose id already exists on the server is left untouched. New listens keep their original id, `listenedAt`, `msPlayed`, MusicBrainz ids, ISRCs and names, and are stored as local listens.
- **Unknown users**: a listen whose user does not exist on this server is skipped and counted in `skippedUnknownUser`. Pass `unknownUserTarget` (an existing user id) to assign those listens to that user instead (counted in `reassigned`).
- **Missing songs**: when the listen's song no longer exists, the listen is restored without a song (counted in `withoutSong`) and keeps its metadata, so it shows up as unmatched and can be linked later.
- **Adopting the id**: with `adoptServerId = true` and a source id other than its own, the server switches its backup id to the source id and resets its push cursor, so its next sync pushes all of its local listens under that id.
- **Re-push**: restored listens get a fresh `updatedAt`, so the next sync pushes them again. Under the same or an adopted id this is a harmless upsert of the same ids. Under a different id it copies them to the new id.

A restore and a sync never run at the same time. The result reports `fetched`, `inserted`, `alreadyPresent`, `reassigned`, `skippedUnknownUser`, `withoutSong` and whether the id was `adopted`.

