#!/bin/sh
# Dumps both databases, reads each file back, then prunes. Exits 1 if any database failed.
# Run by the CronJob in db-dump.yaml; restore steps are in ../README.md.
set -eu
umask 077
export LC_ALL=C

: "${DUMP_DIR:=/dumps}" "${KEEP_DAILY:=7}" "${KEEP_WEEKLY:=8}" "${MAX_LAG_SECONDS:=3600}"

# prune <dir> <database> <keep>: names sort by date, so the first files are the oldest.
prune() {
  keep=$3
  set -- "$1/$2"-*.dump
  while [ "$#" -gt "$keep" ]; do
    rm -- "$1"
    shift
  done
}

# dump <database> <user> <password>
dump() {
  db=$1
  export PGUSER="$2" PGPASSWORD="$3"
  daily=$DUMP_DIR/daily/$db-$(date -u +%F).dump
  weekly=$DUMP_DIR/weekly/$db-$(date -u +%G-W%V).dump

  # Only matters when PGHOST is a standby: one that stopped replicating still answers, with old data.
  stale=$(psql -XAtq -d "$db" -c "SELECT pg_is_in_recovery() AND coalesce(
    now() - pg_last_xact_replay_timestamp() > make_interval(secs => $MAX_LAG_SECONDS), true)") || return 1
  if [ "$stale" != f ]; then
    echo "$db: $PGHOST is a standby that is over ${MAX_LAG_SECONDS}s behind, not dumping" >&2
    return 1
  fi

  pg_dump -Fc --lock-wait-timeout=60s -f "$daily.tmp" "$db" || return 1
  # Reads the whole file, so a damaged one fails here and never replaces or prunes a good one.
  pg_restore -f /dev/null "$daily.tmp" || return 1
  sync "$daily.tmp" || return 1
  mv "$daily.tmp" "$daily" || return 1
  # A week's first dump is also its weekly one (hard link, no extra space while both exist).
  [ -e "$weekly" ] || ln "$daily" "$weekly" || return 1

  prune "$DUMP_DIR/daily" "$db" "$KEEP_DAILY" || return 1
  prune "$DUMP_DIR/weekly" "$db" "$KEEP_WEEKLY" || return 1
  echo "$db: $(du -h "$daily" | cut -f1) in $daily"
}

mkdir -p "$DUMP_DIR/daily" "$DUMP_DIR/weekly"
rm -f "$DUMP_DIR"/daily/*.tmp

failed=0
dump std_dive_logger "$LOGGER_USER" "$LOGGER_PASSWORD" || failed=1
dump std_dive_gas_tracker "$GAS_TRACKER_USER" "$GAS_TRACKER_PASSWORD" || failed=1
exit "$failed"
