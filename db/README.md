# db/

CNPG Postgres **+ PostGIS** Cluster, one per environment (`db/dev`, `db/prod`),
provisioned by `.github/workflows/db.yml`. CNPG creates the database
`std_dive_logger` owned by role `std_dive_logger`, generates Secret
`std-dive-logger-db-app`, and (via `postInitApplicationSQL`) pre-creates the
`postgis`, `pg_trgm` and `fuzzystrmatch` extensions.

The same Cluster hosts std-dive-gas-tracker's database `std_dive_gas_tracker`,
owned by its own role `std_dive_gas_tracker` (`base/gas-tracker-database.yaml`,
`managed.roles` in `base/cluster.yaml`). `db.yml` creates the role's password
Secret `std-dive-gas-tracker-db-credentials` once and waits for the database.
Back up both databases: a `pg_dump` covers one database only.

## Replaying the legacy DB

Dump the legacy PostGIS DB (public schema only — skips the `tiger` / `topology`
geocoder cruft the image auto-installed; `spatial_ref_sys` data comes free with
the fresh postgis extension):

```bash
ssh strato "sudo docker exec std-dive-logger-std_dive_logger_postgresql_db_dev-1 \
  pg_dump -U std_dive_logger -d std_dive_logger -n public \
  --no-owner --no-privileges --exclude-table-data=spatial_ref_sys" \
  | gzip > ~/db_dumps/std-dive-logger-dev.sql.gz
```

Restore **with `SET ROLE`** so every object is owned by `std_dive_logger`, not
the superuser (otherwise the app gets `permission denied` on its own tables):

```bash
{ echo "SET ROLE std_dive_logger;"; gunzip -c ~/db_dumps/std-dive-logger-dev.sql.gz; } \
  | ssh strato "sudo k3s kubectl -n std-dive-logger-dev exec -i std-dive-logger-db-1 -- \
      psql -U postgres -d std_dive_logger -v ON_ERROR_STOP=0"
```

`CREATE EXTENSION IF NOT EXISTS` lines in the dump no-op (already created by
`postInitApplicationSQL`). Verify:

```bash
ssh strato "sudo k3s kubectl -n std-dive-logger-dev exec std-dive-logger-db-1 -- \
  psql -U postgres -d std_dive_logger -c \
  \"SELECT tableowner, count(*) FROM pg_tables WHERE schemaname='public' GROUP BY 1\""
# -> std_dive_logger | <n>
```

If a restore was already done as the superuser, re-own with the loop in the
migration hand-off (skip linked SERIAL sequences; ALTER TABLE cascades to
indexes/TOAST/owned sequences).

## Nightly dumps (dev)

The CronJob `std-dive-logger-db-dump` (`dev/db-dump.yaml`, script `dev/db-dump.sh`) runs at
01:00 UTC on the Pi. It dumps both databases with `pg_dump -Fc` as their own roles, reads each
file back, and keeps **7 daily and 8 weekly** dumps per database in the PVC
`std-dive-logger-db-dumps` on the Pi's SD card. If a run fails, nothing older is pruned.
homelab-infra's alert `DatabaseDumpMissing` fires when no run has succeeded for 50 h.

- It reads the **primary**, because the standby is stale until it is re-cloned. After that, set
  `PGHOST` to `std-dive-logger-db-dr-r`; the script refuses a standby that is over 1 h behind.
- The dumps are gone if the SD card dies, the Pi is reflashed or the PVC is deleted. There is no
  second copy yet; an upload to an object store would go at the end of `dump()` in the script.
- The dive logs users uploaded (PVC `std-dive-logger-import-files`) are not in the database, so
  they are **not** covered.

Run it now, and look at the result:

```bash
kubectl -n std-dive-logger-dev create job --from=cronjob/std-dive-logger-db-dump db-dump-manual
kubectl -n std-dive-logger-dev wait --for=condition=Complete job/db-dump-manual --timeout=30m
kubectl -n std-dive-logger-dev logs job/db-dump-manual
kubectl -n std-dive-logger-dev delete job db-dump-manual
```

### Restoring

1. Copy a dump off the Pi, through a pod that mounts the PVC read-only:

   ```bash
   kubectl -n std-dive-logger-dev apply -f db/dev/db-dump-reader.yaml
   kubectl -n std-dive-logger-dev wait --for=condition=Ready pod/db-dump-reader --timeout=120s
   kubectl -n std-dive-logger-dev exec db-dump-reader -- ls -lR /dumps
   kubectl -n std-dive-logger-dev exec db-dump-reader -- cat /dumps/daily/<file>.dump > <file>.dump
   kubectl -n std-dive-logger-dev delete pod db-dump-reader
   ```

2. Restore it into a **new** database next to the live one. It runs as `postgres`, because the
   dump creates the extensions; the tables still end up owned by `std_dive_logger`:

   ```bash
   kubectl -n std-dive-logger-dev exec std-dive-logger-db-1 -- \
     createdb -U postgres -O std_dive_logger std_dive_logger_restored
   kubectl -n std-dive-logger-dev exec -i std-dive-logger-db-1 -- \
     pg_restore -U postgres --exit-on-error -d std_dive_logger_restored < <file>.dump
   ```

3. Check the data there. To switch over, scale the app's Deployments to 0, rename the two
   databases (`ALTER DATABASE std_dive_logger RENAME TO std_dive_logger_old`, then the restored
   one to `std_dive_logger`), and scale back up.

For the gas tracker, use `std_dive_gas_tracker` as database and owner. On a new Cluster, run
`db.yml` first: it creates the roles that the dump's tables belong to.
