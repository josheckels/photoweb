#!/bin/bash
#
# Copies the local photo_gallery database over the production one. See PUBLISHING.md.
#
# The admin UI runs this (Tools > Publish Database to Production), but it is a plain script with no dependency on
# the app so that it can also be run from a terminal when the app isn't up, and debugged there when it fails.
#
# Everything comes from the environment; the admin UI fills these in from src/config.properties. Lines beginning
# ">>> " are the stage markers the UI shows in the progress dialog - everything else is passed through as log text.

set -euo pipefail

# A Mac app started from the Dock or from IntelliJ gets launchd's PATH - /usr/bin:/bin:/usr/sbin:/sbin - not the
# login shell's, so docker isn't on it even though it works in Terminal. Add the places Docker Desktop and Homebrew
# install to, after whatever PATH there already is so a terminal run still prefers the user's own.
PATH="$PATH:/usr/local/bin:/opt/homebrew/bin:$HOME/.docker/bin:/Applications/Docker.app/Contents/Resources/bin"
export PATH
if ! command -v docker >/dev/null; then
    echo "docker was not found on PATH ($PATH). Is Docker Desktop installed?" >&2
    exit 127
fi

: "${PUBLISH_HOST:?PUBLISH_HOST is not set (e.g. ubuntu@jeckels.com)}"
: "${PUBLISH_KEY:?PUBLISH_KEY is not set (path to the ssh private key)}"

PUBLISH_CONTAINER="${PUBLISH_CONTAINER:-release}"
PUBLISH_DB_USER="${PUBLISH_DB_USER:-labkey}"
PUBLISH_DB_NAME="${PUBLISH_DB_NAME:-photo_gallery}"
PUBLISH_REMOTE_FILE="${PUBLISH_REMOTE_FILE:-/home/ubuntu/db.backup}"
PUBLISH_REMOTE_RESTORE="${PUBLISH_REMOTE_RESTORE:-./restore.sh}"

# BatchMode makes ssh and scp fail instead of prompting. Without it a key that needs a passphrase, or a host that
# isn't in known_hosts yet, blocks forever on a prompt nobody can see - the UI has no terminal to answer it on.
SSH_OPTS=(-i "$PUBLISH_KEY" -o BatchMode=yes)

DUMP="$(mktemp -t photoweb-db)"
trap 'rm -f "$DUMP"' EXIT

echo ">>> Dumping $PUBLISH_DB_NAME from container $PUBLISH_CONTAINER"
# To stdout rather than to a path inside the container: it keeps the dump out of PGDATA and means this script
# doesn't have to know where the container's data directory is mounted on this machine.
docker exec -u postgres "$PUBLISH_CONTAINER" /usr/bin/pg_dump -F c -U "$PUBLISH_DB_USER" "$PUBLISH_DB_NAME" > "$DUMP"

# A dump that failed halfway still leaves a file behind, and shipping it would restore a truncated database over a
# good one. "-f /dev/null" converts the whole archive to SQL and throws it away, so every data block is read and a
# short file fails here; it needs no database connection and takes well under a second on a 30MB dump. Not
# "pg_restore -l", which only reads the table of contents out of the header and passes a dump truncated to 2% of
# its length. Run inside the container because the Mac has no libpq tools of its own.
echo ">>> Verifying dump ($(wc -c < "$DUMP" | tr -d ' ') bytes)"
docker exec -i "$PUBLISH_CONTAINER" /usr/bin/pg_restore -f /dev/null < "$DUMP"

echo ">>> Copying to $PUBLISH_HOST"
scp "${SSH_OPTS[@]}" "$DUMP" "$PUBLISH_HOST:$PUBLISH_REMOTE_FILE"

echo ">>> Restoring on $PUBLISH_HOST"
ssh "${SSH_OPTS[@]}" "$PUBLISH_HOST" "$PUBLISH_REMOTE_RESTORE"

echo ">>> Published"
