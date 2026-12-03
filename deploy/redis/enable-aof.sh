#!/bin/sh
# Turns AOF on in a running Redis, before the stack first starts it with --appendonly yes. A Redis started with that
# flag and no AOF files ignores dump.rdb and comes up empty, losing the jobs in its streams. Enabled live, Redis
# first writes the AOF from memory, and the next start loads it.
#   deploy/redis/enable-aof.sh <compose project>
# Used by deploy.yml before `up`. Does nothing without a redis container, or once AOF is on.
set -eu

PROJECT="${1:?usage: enable-aof.sh <compose project>}"
ATTEMPTS=120 # one a second

id=$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT" --filter label=com.docker.compose.service=redis)
if [ -z "$id" ]; then
  echo "No redis container in $PROJECT: nothing to keep."
  exit 0
fi

if [ "$(docker inspect -f '{{.State.Running}}' "$id")" != true ]; then
  case "$(docker inspect -f '{{json .Config.Cmd}}' "$id")" in
    *appendonly*) exit 0 ;;
  esac
  echo "::error::redis in $PROJECT is stopped and has no AOF yet: start it (docker start $id), then run this again."
  exit 1
fi

if docker exec "$id" redis-cli CONFIG GET appendonly | grep -qx yes; then
  echo "AOF is already on."
  exit 0
fi

docker exec "$id" redis-cli CONFIG SET appendonly yes
i=0
while [ "$i" -lt "$ATTEMPTS" ]; do
  info=$(docker exec "$id" redis-cli INFO persistence | tr -d '\r')
  if echo "$info" | grep -qx 'aof_rewrite_in_progress:0' &&
    echo "$info" | grep -qx 'aof_rewrite_scheduled:0' &&
    echo "$info" | grep -qx 'aof_last_bgrewrite_status:ok'; then
    echo "AOF written from the running data."
    exit 0
  fi
  i=$((i + 1))
  sleep 1
done
echo "::error::Redis did not finish writing the AOF: do not recreate it. See docker logs $id."
exit 1
