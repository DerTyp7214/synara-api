# Upgrading PostgreSQL

How to move the Synara database to a new PostgreSQL major version (for example 18 to 19) when it runs in Docker, either with plain `docker`, with the repo's compose files, or as a TrueNAS Custom App.

Minor and patch releases (18.1 to 18.2) are drop-in: pull the image and restart. A major upgrade changes the on-disk format and needs one of the two methods below.

## Symptom: the db container refuses to start

If the `db` image was unpinned (`image: postgres`) and a new major was released, the next pull switched the container to that major. It then exits immediately with:

```
Error: in 18+, these Docker images are configured to store database data in a format which is compatible with pg_ctlcluster ...
    There appears to be PostgreSQL data in:
      /var/lib/postgresql/18/docker
```

Nothing was lost and nothing was modified. The new image found data of another major and stopped before touching it. The fix is to pin the old major again (`image: postgres:18`) and restart.

The compose files in this repo (`docker-compose.yml`, `docker-compose-prod.yml`, `truenas-custom-app.yml`) are pinned to `postgres:19`, so a new install starts on 19. An existing installation whose data is still on 18 must not just take over the new files: keep `image: postgres:18` in the deployed file until it has been upgraded with this guide, or it stops with the error above.

A related log line is harmless:

```
chmod: changing permissions of '/run/postgresql': Operation not permitted
```

The entrypoint runs `chmod ... || :`, and fails it only because the container runs as `user: "1000:1000"` instead of root.

## Data layout

The `db` service mounts one volume (`postgres`) at `/var/lib/postgresql`. Images from 18 on default `PGDATA` to `/var/lib/postgresql/<major>/docker`, so:

| Version | Data directory inside the volume |
|---|---|
| 18 | `/var/lib/postgresql/18/docker` |
| 19 | `/var/lib/postgresql/19/docker` |

Several majors can sit side by side in one volume, which is what makes `pg_upgrade --link` work inside a single mount.

Consequences:

- Switching the image to `postgres:19` on the existing volume does not start and does not touch the data: the entrypoint sees no `PG_VERSION` in `19/docker`, finds one in `18/docker`, and exits with the error above.
- It also means `postgres:19` refuses to initialise a fresh cluster in a volume that still contains `18/docker`. For dump/restore, restore into a new volume (or remove or move the `18` directory only after a verified backup).

## Before you start: back up

Always take a backup first, both methods are destructive if something goes wrong halfway:

```bash
docker compose exec -T db pg_dumpall -U postgres > synara-pg18.sql
```

Also snapshot or copy the volume if you can. On TrueNAS the apps pool is ZFS: take a snapshot of the dataset that holds the app data (find it under Datasets), which gives an instant rollback.

Check that the dump is not empty (`ls -lh synara-pg18.sql`, `grep -c '^CREATE' synara-pg18.sql`).

## Choosing a method

| Method | Use when | Downtime | Risk |
|---|---|---|---|
| A. Dump and restore | Default. Simplest and safest for Synara-sized databases. | Dump and restore time. | Low; the old volume stays untouched. |
| B. `pg_upgrade --link` | Large databases where a restore takes too long. | Short; no data copy. | The old cluster cannot be reused once the new one has started. The backup is mandatory. |

## Method A: dump and restore (docker compose)

1. Stop everything that writes: `docker compose stop api`.
2. Dump: `docker compose exec -T db pg_dumpall -U postgres > synara-pg18.sql`.
3. Stop the database: `docker compose stop db`.
4. In the compose file, change the `db` service to the new major and a new volume:

   ```yaml
   db:
     image: postgres:19
     volumes:
       - postgres19:/var/lib/postgresql
   ...
   volumes:
     postgres19:
   ```

5. Start it: `docker compose up -d db`, and wait until it is healthy (`docker compose ps`).
6. Restore: `docker compose exec -T db psql -U postgres < synara-pg18.sql`. Errors such as `role "postgres" already exists` and `database "synara-api-db" already exists` (the image creates `POSTGRES_DB` on first start) are expected and harmless.
7. Start the API: `docker compose up -d api` and check that it connects.
8. Keep the old `postgres` volume until you have verified the new database, then remove it (`docker volume rm <project>_postgres`).

## Method A: plain docker

The same steps with `docker` directly (container names are examples, use `docker ps`):

```bash
docker stop synara-api
docker exec synara-db pg_dumpall -U postgres > synara-pg18.sql
docker stop synara-db

docker volume create postgres19
docker run -d --name synara-db19 --user 1000:1000 \
  -v postgres19:/var/lib/postgresql \
  -e POSTGRES_DB=synara-api-db -e POSTGRES_HOST_AUTH_METHOD=trust \
  -p 5432:5432 postgres:19 -N 1000
docker exec -i synara-db19 psql -U postgres < synara-pg18.sql
docker start synara-api
```

Adjust the environment to match your original `docker run` (the compose files use `POSTGRES_PASSWORD` in `docker-compose.yml` and `POSTGRES_HOST_AUTH_METHOD: trust` in the other two).

## Method B: `pg_upgrade --link` (in place)

Uses the community image [`tianon/postgres-upgrade`](https://github.com/tianon/docker-postgres-upgrade), which contains both the old and the new binaries. Its README describes it as a proof of concept, so treat it accordingly and keep the backup. Tags are `OLD-to-NEW`; `18-to-19` exists.

With the volume mounted as a whole (as in this repo), run it against the volume:

```bash
docker run --rm \
  --mount 'type=volume,src=<volume>,dst=/var/lib/postgresql' \
  --env 'PGDATAOLD=/var/lib/postgresql/18/docker' \
  --env 'PGDATANEW=/var/lib/postgresql/19/docker' \
  tianon/postgres-upgrade:18-to-19 \
  --link
```

`<volume>` is the full volume name. Compose prefixes it with the project name (for example `<project>_postgres`), so look it up with `docker volume ls`, `docker compose config` or `docker inspect <db container>`; do not guess. The upstream README uses a bind mount (`type=bind,src=/mnt/.../postgresql`) instead, use that form if your data lives in a host directory.

Run it while the `db` and `api` containers are stopped. Then:

1. Check ownership. The upgrade container runs as root, the server runs as `1000:1000`:

   ```bash
   docker run --rm -v <volume>:/v alpine ls -ln /v /v/19
   ```

   If `19` is not owned by `1000:1000`, fix it: `docker run --rm -v <volume>:/v alpine chown -R 1000:1000 /v/19`.
2. Change the image to `postgres:19` (the default `PGDATA` is already `/var/lib/postgresql/19/docker`) and start the db. Check the logs.
3. Run the statistics rebuild that `pg_upgrade` recommends: `docker compose exec db vacuumdb -U postgres --all --analyze-in-stages`.
4. Start the API and verify it.
5. Once everything is verified, remove the old data: `docker run --rm -v <volume>:/v alpine rm -rf /v/18`.

Notes:

- With `--link` the data files are shared between the old and new cluster. After the new cluster has started, the old one must not be started again; rollback means restoring the backup or snapshot.
- Custom changes to `postgresql.conf` or `pg_hba.conf` are not carried over automatically. Synara passes its only setting as a command argument (`-N 1000`), so by default there is nothing to migrate.

## TrueNAS Custom App

The app is installed from `truenas-custom-app.yml` as a Custom App via YAML. TrueNAS 24.10 and later run apps on Docker, so the commands above apply. Run them in the TrueNAS shell (System, Shell) as root.

1. Take a ZFS snapshot of the dataset that holds the app volumes (Datasets).
2. Find the real names: `docker ps -a` and `docker volume ls`. They are typically prefixed `ix-<appname>_` (for example `ix-<appname>_postgres`); verify before using them.
3. Method A: leave the app running, stop only the API (`docker stop <api container>`), dump with `docker exec <db container> pg_dumpall -U postgres > /root/synara-pg18.sql`, then stop the whole app (Apps, the app, Stop). Method B: stop the app and run the `docker run ... tianon/postgres-upgrade:18-to-19 --link` command from above against the `postgres` volume.
4. Apps, the app, Edit: change the db service to `image: postgres:19`. For method A also change the volume name (`source: postgres` to a new name such as `postgres19`, and the entry under `volumes:`). Save.
5. Method A: start the app, then restore with `docker exec -i <db container> psql -U postgres < /root/synara-pg18.sql`. Method B: start the app, check ownership of `19` and run `vacuumdb` as described above.

Note the TrueNAS file publishes the database on host port 6432 and the API connects there (`DB_URL` uses `127.0.0.1:6432`).

## Rollback

- Method A: change the db service back to `image: postgres:18` and the old volume. The old volume was never modified.
- Method B: restore the backup or ZFS snapshot taken before the upgrade, and set the image back to `postgres:18`. The old cluster cannot be reused once the new one has been started.

## Pinning

Keep the major pinned (`postgres:19` in this repo). Minor and patch updates inside a major are drop-in, so pulling a newer `19.x` is safe. Never use `latest` or an unpinned `postgres`. Bump the major only through this guide.

The test container in `server/src/test/kotlin/dev/dertyp/TestDatabase.kt` uses `postgres:15-alpine` independently of the deployment version.
