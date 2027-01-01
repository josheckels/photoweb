#!/bin/bash
#
# Builds the production server from the laptop. See SERVER.md.
#
#   bin/server/setup-server.sh --jar target/photoweb-1.0-SNAPSHOT.jar --publish
#
# Three things, any of which can be run on its own:
#   provision   ship provision.sh and server.env to the instance and run it there as root
#   jar         copy the built jar into the admin user's home
#   publish     run bin/publish-db.sh, which dumps the laptop's database, ships it, and runs
#               restore.sh on the server - which installs the jar, replaces the database, and starts
#               the app. This is also how the app starts for the first time: ddl-auto is "validate",
#               so it cannot come up until there is a schema for it to validate against.
#
# Safe to re-run. provision.sh is idempotent, and a second publish is just another publish.

set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"

ENV_FILE="$HERE/server.env"
JAR=""
DO_PROVISION=yes
DO_PUBLISH=no

usage() {
    sed -n '3,20p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
    cat <<'EOF'

  --env FILE        default bin/server/server.env
  --jar PATH        copy this jar to the server (usually target/photoweb-1.0-SNAPSHOT.jar)
  --publish         run bin/publish-db.sh afterwards
  --skip-provision  don't re-run provision.sh
EOF
    exit "${1:-0}"
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --env)            ENV_FILE="$2"; shift 2 ;;
        --jar)            JAR="$2"; shift 2 ;;
        --publish)        DO_PUBLISH=yes; shift ;;
        --skip-provision) DO_PROVISION=no; shift ;;
        -h|--help)        usage 0 ;;
        *)                echo "unknown argument: $1" >&2; usage 1 ;;
    esac
done

[[ -r "$ENV_FILE" ]] || {
    echo "cannot read $ENV_FILE" >&2
    echo "  cp $HERE/server.env.example $HERE/server.env   and fill it in" >&2
    exit 1
}
# shellcheck disable=SC1090
source "$ENV_FILE"

: "${DOMAIN:?DOMAIN is not set in $ENV_FILE}"
: "${SSH_KEY:?SSH_KEY is not set in $ENV_FILE}"
ADMIN_USER="${ADMIN_USER:-ubuntu}"
S3_PROFILE="${S3_PROFILE:-photoweb}"
JAR_NAME="${JAR_NAME:-photoweb-1.0-SNAPSHOT.jar}"
SSH_HOST="${SSH_HOST:-$DOMAIN}"
TARGET="$ADMIN_USER@$SSH_HOST"

[[ -r "$SSH_KEY" ]] || { echo "cannot read SSH_KEY: $SSH_KEY" >&2; exit 1; }

# accept-new rather than BatchMode's refusal to answer anything: a freshly created instance is not in
# known_hosts and never will be until something says yes. This runs in a terminal, unlike
# publish-db.sh, so first contact is a decision that can be taken here.
SSH_OPTS=(-i "$SSH_KEY" -o BatchMode=yes -o StrictHostKeyChecking=accept-new -o ConnectTimeout=15)

step() { printf '\n>>> %s\n' "$*"; }
note() { printf '    %s\n' "$*"; }


########################################################################################################
step "Reaching $TARGET"

for attempt in $(seq 1 30); do
    if ssh "${SSH_OPTS[@]}" "$TARGET" true 2>/dev/null; then
        note "connected"
        break
    fi
    [[ $attempt -eq 30 ]] && {
        echo "cannot ssh to $TARGET after 5 minutes." >&2
        echo "  - does $DOMAIN resolve to the instance? (dig +short $DOMAIN)" >&2
        echo "  - is port 22 open in the Lightsail firewall?" >&2
        echo "  - is $SSH_KEY the right key for its key pair?" >&2
        exit 1
    }
    note "waiting for sshd ($attempt/30)"
    sleep 10
done


########################################################################################################
if [[ "$DO_PROVISION" == yes ]]; then
    step "Provisioning"

    # The server's copy of the environment gets the AWS keys appended, because server.env usually
    # leaves them blank. Later assignments win when the file is sourced, so this overrides cleanly.
    if [[ -z "${AWS_ACCESS_KEY_ID:-}" ]]; then
        if command -v aws >/dev/null 2>&1; then
            AWS_ACCESS_KEY_ID="$(aws configure get aws_access_key_id --profile "$S3_PROFILE" 2>/dev/null || true)"
            AWS_SECRET_ACCESS_KEY="$(aws configure get aws_secret_access_key --profile "$S3_PROFILE" 2>/dev/null || true)"
        else
            # No aws CLI: read the ini directly. Stops at the next [section].
            CREDS="${AWS_SHARED_CREDENTIALS_FILE:-$HOME/.aws/credentials}"
            AWS_ACCESS_KEY_ID="$(awk -F= -v p="[$S3_PROFILE]" '
                $0==p{f=1;next} /^\[/{f=0} f&&$1~/^ *aws_access_key_id *$/{gsub(/ /,"",$2);print $2;exit}' "$CREDS" 2>/dev/null || true)"
            AWS_SECRET_ACCESS_KEY="$(awk -F= -v p="[$S3_PROFILE]" '
                $0==p{f=1;next} /^\[/{f=0} f&&$1~/^ *aws_secret_access_key *$/{gsub(/ /,"",$2);print $2;exit}' "$CREDS" 2>/dev/null || true)"
        fi
        [[ -n "$AWS_ACCESS_KEY_ID" ]] || {
            echo "no AWS key: set AWS_ACCESS_KEY_ID/AWS_SECRET_ACCESS_KEY in $ENV_FILE," >&2
            echo "or configure a [$S3_PROFILE] profile in ~/.aws/credentials." >&2
            exit 1
        }
        note "took the key from the laptop's [$S3_PROFILE] profile: ${AWS_ACCESS_KEY_ID:0:8}…"
        note "NOTE that this is the laptop's read-WRITE key. The server only ever reads; give it the"
        note "photoweb-server-reader key in $ENV_FILE for a real build. See SERVER.md."
    fi

    STAGE="$(mktemp -d)"
    trap 'rm -rf "$STAGE"' EXIT
    cp "$HERE/provision.sh" "$STAGE/"
    {
        cat "$ENV_FILE"
        echo
        echo "# Appended by setup-server.sh:"
        printf 'AWS_ACCESS_KEY_ID=%q\n'     "$AWS_ACCESS_KEY_ID"
        printf 'AWS_SECRET_ACCESS_KEY=%q\n' "$AWS_SECRET_ACCESS_KEY"
    } > "$STAGE/server.env"
    chmod 600 "$STAGE/server.env"

    # mode 700 on the directory, and deleted at the end: server.env carries the database password and
    # the AWS secret, and /tmp is world-readable.
    ssh "${SSH_OPTS[@]}" "$TARGET" 'rm -rf /tmp/photoweb-setup && mkdir -m 700 /tmp/photoweb-setup'
    scp "${SSH_OPTS[@]}" -q "$STAGE/provision.sh" "$STAGE/server.env" "$TARGET:/tmp/photoweb-setup/"
    ssh "${SSH_OPTS[@]}" "$TARGET" \
        'sudo bash /tmp/photoweb-setup/provision.sh /tmp/photoweb-setup/server.env; rc=$?; rm -rf /tmp/photoweb-setup; exit $rc'
fi


########################################################################################################
if [[ -n "$JAR" ]]; then
    step "Copying $(basename "$JAR")"
    [[ -f "$JAR" ]] || { echo "no such jar: $JAR   (mvn package first)" >&2; exit 1; }
    # Named for what restore.sh expects to find, not for what it is called locally.
    scp "${SSH_OPTS[@]}" "$JAR" "$TARGET:/home/$ADMIN_USER/$JAR_NAME"

    if [[ "$DO_PUBLISH" == no ]]; then
        # A publish would install it as part of restoring the database; on its own it needs the
        # jar-only path, which leaves the data alone.
        step "Installing the jar"
        ssh "${SSH_OPTS[@]}" "$TARGET" "./restore.sh --jar-only"
    fi
fi


########################################################################################################
if [[ "$DO_PUBLISH" == yes ]]; then
    step "Publishing the database"
    # The same script the admin UI's Tools > Publish Database to Production runs. See PUBLISHING.md.
    PUBLISH_HOST="$TARGET" PUBLISH_KEY="$SSH_KEY" \
        "$REPO/bin/publish-db.sh"
fi


########################################################################################################
step "Done"
note "site       https://$DOMAIN/"
note "status     ssh -i '$SSH_KEY' $TARGET 'systemctl status photoweb --no-pager'"
note "log        ssh -i '$SSH_KEY' $TARGET 'sudo journalctl -u photoweb -n 100 --no-pager'"
