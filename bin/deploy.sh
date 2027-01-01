#!/bin/bash
#
# Builds the site and puts it on the production server. See SERVER.md.
#
#   bin/deploy.sh              build the committed code and install it; the live data is left alone
#   bin/deploy.sh --with-db    the same, then replace the live database with the laptop's
#   bin/deploy.sh --rollback   put back the jar that was running before the last deploy
#
# What gets deployed is the last commit, cloned to a temporary directory and built there. So a deploy is always
# something that can be found again in git, and it can't disturb target/, a running Vite, or work in progress.
#
# If the new jar doesn't start, or starts and doesn't answer properly, the previous one is put back. Not after
# --with-db, though: the old code may not fit the new database.
#
# Only for a server built by bin/server/. It reads the same bin/server/server.env.

set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HERE/.." && pwd)"

ENV_FILE="$HERE/server/server.env"
WITH_DB=no
ROLLBACK=no

usage() {
    sed -n '3,15p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
    echo
    echo "  --env FILE    default bin/server/server.env"
    exit "${1:-0}"
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --env)      [[ $# -ge 2 ]] || usage 1 >&2; ENV_FILE="$2"; shift 2 ;;
        --with-db)  WITH_DB=yes; shift ;;
        --rollback) ROLLBACK=yes; shift ;;
        -h|--help)  usage 0 ;;
        *)          echo "unknown argument: $1" >&2; usage 1 >&2 ;;
    esac
done
[[ "$WITH_DB" == no || "$ROLLBACK" == no ]] || { echo "--rollback can't be combined with --with-db" >&2; exit 1; }

[[ -r "$ENV_FILE" ]] || {
    echo "cannot read $ENV_FILE" >&2
    echo "  cp $HERE/server/server.env.example $HERE/server/server.env   and fill it in" >&2
    exit 1
}
# shellcheck disable=SC1090
source "$ENV_FILE"

: "${DOMAIN:?DOMAIN is not set in $ENV_FILE}"
: "${SSH_KEY:?SSH_KEY is not set in $ENV_FILE}"
ADMIN_USER="${ADMIN_USER:-ubuntu}"
SERVICE_HOME="${SERVICE_HOME:-/opt/photoweb}"
JAR_NAME="${JAR_NAME:-photoweb-1.0-SNAPSHOT.jar}"
SITE_BASE_URL="${SITE_BASE_URL:-https://$DOMAIN/}"
TARGET="$ADMIN_USER@${SSH_HOST:-$DOMAIN}"
PREVIOUS_JAR=previous.jar

[[ -r "$SSH_KEY" ]] || { echo "cannot read SSH_KEY: $SSH_KEY" >&2; exit 1; }

step() { printf '\n>>> %s\n' "$*"; }
note() { printf '    %s\n' "$*"; }
fail() { printf '\n%s\n' "$*" >&2; exit 1; }

WORK="$(mktemp -d -t photoweb-deploy)"
trap 'rm -rf "$WORK"' EXIT

# A script rather than an array of options, because rsync splits its ssh command on spaces and the key's path has one.
REMOTE="$WORK/ssh"
{
    echo '#!/bin/bash'
    printf 'exec ssh -i %q -o BatchMode=yes -o StrictHostKeyChecking=accept-new -o ConnectTimeout=15 "$@"\n' "$SSH_KEY"
} > "$REMOTE"
chmod 700 "$REMOTE"
remote() { "$REMOTE" "$TARGET" "$@"; }

LOG_HINT="The log is at:
  ssh -i '$SSH_KEY' $TARGET 'sudo journalctl -u photoweb -n 100 --no-pager'"

find_maven() {
    if command -v mvn >/dev/null; then command -v mvn; return; fi
    # IntelliJ bundles one. The folder is named differently from one version to the next.
    local candidate found=""
    for candidate in "$HOME"/Applications/IntelliJ*.app/Contents/plugins/maven*/lib/maven3/bin/mvn \
                     /Applications/IntelliJ*.app/Contents/plugins/maven*/lib/maven3/bin/mvn; do
        [[ -x "$candidate" ]] && found="$candidate"
    done
    [[ -n "$found" ]] && echo "$found"
}

# Asks the app itself, over ssh, so that this is about the jar and not about DNS, Caddy or certificates. restore.sh has
# already waited for the home page; this checks that it is the right build, and that it can read the database.
app_answers() {  # app_answers [bundle expected in the home page]
    remote "curl -fsS --max-time 20 http://127.0.0.1:8080/" > "$WORK/index.html" || return 1
    if [[ -n "${1:-}" ]] && ! grep -qF "$1" "$WORK/index.html"; then
        echo "the home page doesn't load $1" >&2
        return 1
    fi
    remote "curl -fsS --max-time 60 -o /dev/null http://127.0.0.1:8080/api/categories"
}

restore_previous_jar() {
    remote "test -f ./$PREVIOUS_JAR" || { echo "there is no previous jar on the server" >&2; return 1; }
    # Under the name restore.sh installs, so that a later database publish doesn't bring the bad one back.
    remote "cp ./$PREVIOUS_JAR ./$JAR_NAME && ./restore.sh --jar-only" && app_answers
}

check_public_site() {
    step "Checking $SITE_BASE_URL"
    curl -fsS --max-time 30 "$SITE_BASE_URL" > "$WORK/public.html" ||
        fail "The app is running on the server, but $SITE_BASE_URL doesn't answer. Look at Caddy and DNS:
  ssh -i '$SSH_KEY' $TARGET 'sudo journalctl -u caddy -n 50 --no-pager'"
    cmp -s "$WORK/index.html" "$WORK/public.html" ||
        fail "The app is running on the server, but $SITE_BASE_URL serves a different page. Does $DOMAIN point at it?"
    note "serving this build"
}


########################################################################################################
step "Checking $TARGET"

remote true || fail "cannot ssh to $TARGET"

# The old server's restore.sh ignores --jar-only, and would restore whatever db.backup was last left there over the
# live database. So this has to be certain, not merely likely.
remote "grep -q 'Managed by bin/server/provision.sh' ./restore.sh && grep -q -e '--jar-only' ./restore.sh" ||
    fail "$TARGET was not built by bin/server/provision.sh, so this can't deploy to it. See SERVER.md."
note "built by provision.sh"

if [[ "$ROLLBACK" == yes ]]; then
    step "Putting back the previous jar"
    restore_previous_jar || fail "The rollback failed. $LOG_HINT"
    check_public_site
    step "Rolled back"
    exit 0
fi

# Until the first publish there is no schema, and the app can't start without one.
if [[ "$WITH_DB" == no ]] && ! remote "sudo test -f '$SERVICE_HOME/$JAR_NAME'"; then
    fail "Nothing has been deployed to $TARGET yet, so it has no database either. Use --with-db the first time."
fi


########################################################################################################
COMMIT="$(git -C "$REPO" rev-parse --short HEAD)"
step "Building $COMMIT: $(git -C "$REPO" log -1 --format=%s)"

UNCOMMITTED="$(git -C "$REPO" status --short --untracked-files=no)"
if [[ -n "$UNCOMMITTED" ]]; then
    note "NOT included, because these changes aren't committed:"
    sed 's/^/      /' <<< "$UNCOMMITTED"
fi

MVN="$(find_maven || true)"
[[ -n "$MVN" ]] || fail "no mvn on PATH, and no IntelliJ to borrow one from"

# A clone rather than an export, because the frontend build asks git which commit it is.
git clone -q "$REPO" "$WORK/src"
"$MVN" -B -q -f "$WORK/src/pom.xml" package > "$WORK/build.log" 2>&1 || {
    tail -40 "$WORK/build.log" >&2
    fail "The build failed. Nothing was deployed."
}
JAR="$WORK/src/target/photoweb-1.0-SNAPSHOT.jar"

# A jar without the website in it builds and starts perfectly well.
unzip -p "$JAR" BOOT-INF/classes/static/index.html > "$WORK/built.html" 2>/dev/null || true
BUNDLE="$(grep -oE 'assets/index-[^"]+\.js' "$WORK/built.html" || true)"
[[ -n "$BUNDLE" ]] || fail "The jar has no website in it. Nothing was deployed."
note "$(du -h "$JAR" | cut -f1 | tr -d ' ') with $BUNDLE"


########################################################################################################
step "Copying the jar"

# Only from a server that is up, or a failed deploy followed by another would leave two bad jars and no good one.
if remote "systemctl is-active --quiet photoweb && curl -fs -o /dev/null --max-time 20 http://127.0.0.1:8080/"; then
    remote "sudo cat '$SERVICE_HOME/$JAR_NAME' > ./$PREVIOUS_JAR.tmp && mv ./$PREVIOUS_JAR.tmp ./$PREVIOUS_JAR" ||
        fail "Could not keep a copy of the running jar. Nothing was deployed."
    note "kept the running one as $PREVIOUS_JAR"
fi

# Most of the jar is libraries that rarely change, and rsync sends only what did. It also swaps the finished file into
# place, so an interrupted copy can't be installed by the next publish.
rsync -e "$REMOTE" "$JAR" "$TARGET:$JAR_NAME" || fail "The copy failed. Nothing was deployed."
note "copied"


########################################################################################################
if [[ "$WITH_DB" == yes ]]; then
    # restore.sh installs the jar on its way to restoring the database. The same script as the admin UI's
    # Tools > Publish Database to Production; see PUBLISHING.md.
    if ! { PUBLISH_HOST="$TARGET" PUBLISH_KEY="$SSH_KEY" PUBLISH_REMOTE_FILE="/home/$ADMIN_USER/db.backup" \
               "$HERE/publish-db.sh" && app_answers "$BUNDLE"; }; then
        fail "The deploy failed. The database may have been replaced, so the old jar was not put back. $LOG_HINT"
    fi
else
    step "Installing"
    if ! { remote "./restore.sh --jar-only" && app_answers "$BUNDLE"; }; then
        step "That didn't work. The end of the log:"
        remote "sudo journalctl -u photoweb -n 40 --no-pager" || true
        step "Putting back the previous jar"
        restore_previous_jar || fail "The deploy failed, and so did going back. THE SITE IS PROBABLY DOWN. $LOG_HINT"
        fail "$COMMIT was not deployed. The previous version is running again."
    fi
fi

check_public_site
step "Deployed $COMMIT"
