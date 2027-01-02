#!/bin/bash
#
# Builds the production server. Runs ON the server, as root; setup-server.sh is what puts it there
# and runs it. See SERVER.md.
#
#   sudo ./provision.sh [path/to/server.env]
#
# Idempotent throughout: every step checks what is already there and reports "unchanged" rather than
# doing it again, so this is the thing to re-run after editing server.env, not a one-shot to be run
# on a virgin box and never again.
#
# It does not install the jar and it does not start the application. spring.jpa.hibernate.ddl-auto is
# "validate", so the app cannot start against the empty database this leaves behind - the first
# publish from the laptop ships the jar and the data together and starts it. See PUBLISHING.md.
#
# Lines beginning ">>> " are stage markers, matching bin/publish-db.sh.

set -euo pipefail

[[ $EUID -eq 0 ]] || { echo "provision.sh must run as root (use sudo)" >&2; exit 1; }

ENV_FILE="${1:-$(dirname "$0")/server.env}"
[[ -r "$ENV_FILE" ]] || { echo "cannot read env file: $ENV_FILE" >&2; exit 1; }
# shellcheck disable=SC1090
source "$ENV_FILE"

# Everything optional gets a default here, so server.env only has to carry what differs. The four
# below have no sensible default and are the whole reason a build can fail before it starts.
: "${DOMAIN:?DOMAIN is not set}"
: "${ACME_EMAIL:?ACME_EMAIL is not set}"
: "${DB_PASSWORD:?DB_PASSWORD is not set}"
: "${AWS_ACCESS_KEY_ID:?AWS_ACCESS_KEY_ID is not set}"
: "${AWS_SECRET_ACCESS_KEY:?AWS_SECRET_ACCESS_KEY is not set}"

ADMIN_USER="${ADMIN_USER:-ubuntu}"
SERVICE_USER="${SERVICE_USER:-photoweb}"
SERVICE_HOME="${SERVICE_HOME:-/opt/photoweb}"
JAR_NAME="${JAR_NAME:-photoweb-1.0-SNAPSHOT.jar}"
JAVA_HEAP="${JAVA_HEAP:-140m}"
JAVA_OPTS="${JAVA_OPTS--XX:MaxMetaspaceSize=128m -XX:ReservedCodeCacheSize=48m -XX:+UseSerialGC -Xss512k -XX:TrimNativeHeapInterval=300000}"
SERVICE_MEMORY_HIGH="${SERVICE_MEMORY_HIGH-420M}"
SERVICE_MEMORY_MAX="${SERVICE_MEMORY_MAX-450M}"
REMOVE_SNAPD="${REMOVE_SNAPD:-true}"
IMAGE_SOURCE="${IMAGE_SOURCE:-s3}"
SITE_BASE_URL="${SITE_BASE_URL:-https://$DOMAIN/}"
DAILY_RESTART_CRON="${DAILY_RESTART_CRON-0 11 * * *}"
PG_VERSION="${PG_VERSION:-18}"
DB_NAME="${DB_NAME:-photo_gallery}"
DB_USER="${DB_USER:-photoweb}"
DB_OWNER_ROLE="${DB_OWNER_ROLE:-labkey}"
PG_PASSWORD_ENCRYPTION="${PG_PASSWORD_ENCRYPTION:-scram-sha-256}"
SWAP_SIZE="${SWAP_SIZE-2G}"
S3_REGION="${S3_REGION:-us-west-2}"
S3_ORIGINALS_BUCKET="${S3_ORIGINALS_BUCKET:?S3_ORIGINALS_BUCKET is not set}"
S3_RESIZED_BUCKET="${S3_RESIZED_BUCKET:?S3_RESIZED_BUCKET is not set}"
S3_PROFILE="${S3_PROFILE:-photoweb}"
ACME_STAGING="${ACME_STAGING:-false}"
ENABLE_UFW="${ENABLE_UFW:-false}"
REBOOT_TIME="${REBOOT_TIME-11:10}"

# As a superuser, a SQL injection in the app could run commands on the server.
[[ "$DB_USER" != postgres ]] || { echo "DB_USER must not be postgres - use photoweb. See SERVER.md." >&2; exit 1; }

DATA_DIR=/var/lib/photoweb
CONF_DIR=/etc/photoweb
PG_CONF_DIR="/etc/postgresql/$PG_VERSION/main"
JAR_PATH="$SERVICE_HOME/$JAR_NAME"

step()  { printf '\n>>> %s\n' "$*"; }
note()  { printf '    %s\n' "$*"; }

# Writes stdin to a file only if the contents differ, so re-running says "unchanged" instead of
# churning mtimes and triggering restarts. Sets FILE_CHANGED rather than returning non-zero, because
# a non-zero return from a bare call would trip `set -e`.
FILE_CHANGED=0
install_file() {  # install_file <path> <mode> <owner:group>   (contents on stdin)
    local path="$1" mode="$2" owner="$3" tmp
    tmp="$(mktemp)"
    cat > "$tmp"
    if [[ -f "$path" ]] && cmp -s "$tmp" "$path"; then
        rm -f "$tmp"; FILE_CHANGED=0; note "unchanged: $path"; return 0
    fi
    install -D -o "${owner%%:*}" -g "${owner##*:}" -m "$mode" "$tmp" "$path"
    rm -f "$tmp"; FILE_CHANGED=1; note "wrote: $path"
}

# psql from /tmp: postgres cannot read root's home and warns about it on every single invocation.
psql_pg() { (cd /tmp && sudo -u postgres psql -v ON_ERROR_STOP=1 "$@"); }

# Doubling the quote is the only escaping a Postgres string literal needs, and passwords with a "#"
# or a quote in them are exactly what breaks a naive -c "... '$PW'".
sql_literal() { printf "'%s'" "${1//\'/\'\'}"; }


########################################################################################################
step "Packages"

export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -y -qq \
    ca-certificates curl gnupg unzip net-tools \
    openjdk-25-jre-headless \
    cron unattended-upgrades
note "java: $(java -version 2>&1 | head -1)"


########################################################################################################
step "snapd"

# The Ubuntu image arrives with lxd, amazon-ssm-agent and aws-cli as snaps, none of which this box
# uses, plus snapd itself - ~35MB resident on a 1GB box, more while it refreshes on a schedule of its
# own. Everything this script installs comes from apt.
# Not "dpkg -s", which also succeeds for a package that is merely held - as snapd is below, once purged.
snapd_installed() { [[ "$(dpkg-query -W -f='${db:Status-Status}' snapd 2>/dev/null)" == installed ]]; }
if [[ "$REMOVE_SNAPD" != true ]]; then
    note "REMOVE_SNAPD is not true - leaving snaps alone"
elif ! snapd_installed; then
    note "unchanged: snapd not installed"
else
    # A snap cannot be removed while another depends on it (core22 under lxd, say), so take what can
    # go each pass until nothing is left. Base snaps and snapd itself fall out last on their own.
    for pass in 1 2 3 4 5; do
        remaining=$(snap list 2>/dev/null | awk 'NR>1 && $1!="snapd" {print $1}')
        [[ -z "$remaining" ]] && break
        for s in $remaining; do
            if snap remove --purge "$s" >/dev/null 2>&1; then note "removed snap: $s"; fi
        done
    done
    remaining=$(snap list 2>/dev/null | awk 'NR>1 && $1!="snapd" {print $1}')
    if [[ -n "$remaining" ]]; then
        note "WARNING: could not remove snaps: $(echo $remaining) - leaving snapd installed"
    else
        apt-get purge -y -qq snapd
        rm -rf /snap /var/snap /var/lib/snapd "/home/$ADMIN_USER/snap" /root/snap
        note "purged snapd"
    fi
fi
# Held so an upgrade or a recommends-pull cannot bring it back. Harmless if it is already gone.
if [[ "$REMOVE_SNAPD" == true ]] && ! snapd_installed; then
    apt-mark hold snapd >/dev/null
fi


########################################################################################################
step "Swap"

if [[ -z "$SWAP_SIZE" ]]; then
    note "SWAP_SIZE empty - skipping"
elif swapon --show --noheadings | grep -q .; then
    note "unchanged: swap already active ($(swapon --show=SIZE --noheadings | tr -d ' ' | tr '\n' ' '))"
else
    # 1GB of RAM shared between a JVM and Postgres, with no swap, is how the box gets into a state
    # where the OOM killer picks one of them at random.
    fallocate -l "$SWAP_SIZE" /swapfile
    chmod 600 /swapfile
    mkswap -q /swapfile
    swapon /swapfile
    grep -q '^/swapfile ' /etc/fstab || echo '/swapfile none swap sw 0 0' >> /etc/fstab
    note "created /swapfile ($SWAP_SIZE)"
fi


########################################################################################################
step "Updates"

# After the swapfile, because this is the most memory the box uses at once. --with-new-pkgs because each
# kernel is a new package, which a plain upgrade would hold back.
apt-get upgrade -y -qq --with-new-pkgs \
    -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold
note "installed packages are up to date"

# Ubuntu's own configuration already covers its security fixes, and these origins are added to that list.
# Postgres stays on its major version, which is part of the package name.
# The Dpkg options matter: without them unattended-upgrades skips any package whose new version changes a
# config file edited here, which the Caddyfile always is.
install_file /etc/apt/apt.conf.d/52photoweb 644 root:root <<EOF
// Managed by bin/server/provision.sh. See SERVER.md.
APT::Periodic::Update-Package-Lists "1";
APT::Periodic::Unattended-Upgrade "1";
Unattended-Upgrade::Origins-Pattern {
    "origin=cloudsmith/caddy/stable";
    "origin=apt.postgresql.org,codename=\${distro_codename}-pgdg";
};
Dpkg::Options { "--force-confdef"; "--force-confold"; };
Unattended-Upgrade::Automatic-Reboot "$([[ -n "$REBOOT_TIME" ]] && echo true || echo false)";
${REBOOT_TIME:+Unattended-Upgrade::Automatic-Reboot-Time "$REBOOT_TIME";}
EOF


########################################################################################################
step "PostgreSQL $PG_VERSION and pgvector"

# From PGDG rather than Ubuntu, because Ubuntu 24.04 itself only carries Postgres 16. pgvector is not
# optional: the faces schema stores its embeddings in a vector column, and without it a publish restores
# every table except photo_face and the app fails validation at startup.
if [[ ! -f /etc/apt/sources.list.d/pgdg.list ]]; then
    install -d -m 755 /usr/share/postgresql-common/pgdg
    curl -fsSL https://www.postgresql.org/media/keys/ACCC4CF8.asc \
        -o /usr/share/postgresql-common/pgdg/apt.postgresql.org.asc
    echo "deb [signed-by=/usr/share/postgresql-common/pgdg/apt.postgresql.org.asc] \
https://apt.postgresql.org/pub/repos/apt $(. /etc/os-release && echo "$VERSION_CODENAME")-pgdg main" \
        > /etc/apt/sources.list.d/pgdg.list
    apt-get update -qq
    note "added the PGDG apt repository"
else
    note "unchanged: PGDG apt repository"
fi
apt-get install -y -qq \
    "postgresql-$PG_VERSION" \
    "postgresql-client-$PG_VERSION" \
    "postgresql-$PG_VERSION-pgvector"
systemctl enable --now postgresql

install_file "$PG_CONF_DIR/conf.d/photoweb.conf" 644 postgres:postgres <<EOF
# Managed by bin/server/provision.sh. Overrides postgresql.conf, which includes this directory.
password_encryption = $PG_PASSWORD_ENCRYPTION
EOF
PG_NEEDS_RELOAD=$FILE_CHANGED

# The app connects over TCP to localhost, so it is the host lines that decide its auth method, and
# they have to agree with password_encryption or the password set below will not be usable.
if grep -qE "^host\s+all\s+all\s+127\.0\.0\.1/32\s+$PG_PASSWORD_ENCRYPTION\s*$" "$PG_CONF_DIR/pg_hba.conf"; then
    note "unchanged: pg_hba.conf"
else
    sed -i -E \
        "s|^(host\s+all\s+all\s+(127\.0\.0\.1/32|::1/128)\s+)\S+\s*$|\1$PG_PASSWORD_ENCRYPTION|" \
        "$PG_CONF_DIR/pg_hba.conf"
    note "set host auth for 127.0.0.1 and ::1 to $PG_PASSWORD_ENCRYPTION"
    PG_NEEDS_RELOAD=1
fi

[[ $PG_NEEDS_RELOAD -eq 1 ]] && systemctl restart postgresql

# systemctl returns before the cluster is accepting connections, and everything below this line
# connects.
for attempt in $(seq 1 30); do
    pg_isready -q && break
    [[ $attempt -eq 30 ]] && { echo "postgres is not accepting connections" >&2; exit 1; }
    sleep 1
done

if psql_pg -Atq -c "select 1 from pg_roles where rolname = $(sql_literal "$DB_USER")" | grep -q 1; then
    note "unchanged: role $DB_USER"
else
    psql_pg -q -c "CREATE ROLE \"$DB_USER\""
    note "created role $DB_USER, which the app connects as"
fi
# Set after the encryption method, not before: the stored verifier is written in whatever scheme was
# in force at the time, so doing this the other way round leaves an md5 hash no scram login can use.
psql_pg -q -c "ALTER ROLE \"$DB_USER\" WITH LOGIN NOSUPERUSER PASSWORD $(sql_literal "$DB_PASSWORD")"
note "set the password for role $DB_USER"
# Nothing logs in as postgres with a password: root gets there through sudo and the local socket.
psql_pg -q -c "ALTER ROLE postgres PASSWORD NULL"

if [[ "$DB_OWNER_ROLE" != "$DB_USER" ]]; then
    # The laptop's dump says this role owns every table. Without it here, pg_restore reports an error
    # per object, ignores them all, and leaves everything owned by postgres - which works, but buries
    # any real failure in several hundred lines of noise. NOLOGIN: nothing ever connects as it.
    if psql_pg -Atq -c "select 1 from pg_roles where rolname = $(sql_literal "$DB_OWNER_ROLE")" | grep -q 1; then
        note "unchanged: role $DB_OWNER_ROLE"
    else
        psql_pg -q -c "CREATE ROLE \"$DB_OWNER_ROLE\" NOLOGIN"
        note "created role $DB_OWNER_ROLE (NOLOGIN, owns the restored objects)"
    fi
    # How the app reaches the tables. Membership outlives the database being dropped by every publish,
    # which grants on the tables themselves would not.
    psql_pg -q -c "SET client_min_messages = warning" -c "GRANT \"$DB_OWNER_ROLE\" TO \"$DB_USER\""
    note "$DB_USER is a member of $DB_OWNER_ROLE"
fi

if psql_pg -Atq -c "select 1 from pg_database where datname = $(sql_literal "$DB_NAME")" | grep -q 1; then
    note "unchanged: database $DB_NAME"
else
    (cd /tmp && sudo -u postgres createdb "$DB_NAME")
    note "created database $DB_NAME (empty - the first publish fills it)"
fi
psql_pg -q -d "$DB_NAME" -c "CREATE EXTENSION IF NOT EXISTS vector"


########################################################################################################
step "Service account and directories"

if id "$SERVICE_USER" &>/dev/null; then
    note "unchanged: user $SERVICE_USER"
else
    # -s /bin/false: nothing ever logs in as it. Its home is where the jar lives, not /home, which is
    # why the unit's ProtectHome=true is harmless and why ~/.aws/credentials would not work.
    useradd -m -U -d "$SERVICE_HOME" -s /bin/false "$SERVICE_USER"
    note "created user $SERVICE_USER with home $SERVICE_HOME"
fi
install -d -o "$SERVICE_USER" -g "$SERVICE_USER" -m 750 "$SERVICE_HOME"

# Unused while IMAGE_SOURCE=s3, but ResolutionUtil reads both keys unconditionally and would rather
# find a directory than an exception.
install -d -o "$SERVICE_USER" -g "$SERVICE_USER" -m 755 "$DATA_DIR" "$DATA_DIR/photos" "$DATA_DIR/resized"


########################################################################################################
step "Configuration"

install -d -o root -g "$SERVICE_USER" -m 750 "$CONF_DIR"

# Read by the app's own Configuration class via -DconfigPath. Deliberately NOT a copy of the
# laptop's src/config.properties: that one's paths point at an external drive and its face and import
# keys are admin-only. photoweb.image.source does not belong here either - it is a Spring property,
# and the app warns at startup if it finds it in this file.
install_file "$CONF_DIR/config.properties" 640 root:"$SERVICE_USER" <<EOF
# Managed by bin/server/provision.sh. See SERVER.md.

# Unused while photoweb.image.source=s3, but read unconditionally.
PhotosDirectory=$DATA_DIR/photos
ResizedDirectory=$DATA_DIR/resized

S3Region=$S3_REGION
S3OriginalsBucket=$S3_ORIGINALS_BUCKET
S3ResizedBucket=$S3_RESIZED_BUCKET
S3Profile=$S3_PROFILE

SiteBaseURL=$SITE_BASE_URL
EOF
# All three of these files are read once, at startup, so any of them changing means a restart - a
# rotated AWS key that only lands in credentials still needs one.
APP_CONFIG_CHANGED=$FILE_CHANGED

# Bare [profile-name], NOT [profile profile-name] - that prefix belongs to ~/.aws/config alone, and
# the SDK silently fails to find a profile written the other way. Never quote the values; the quotes
# become part of them. No region here: that comes from config.properties above.
install_file "$CONF_DIR/credentials" 640 root:"$SERVICE_USER" <<EOF
[$S3_PROFILE]
aws_access_key_id = $AWS_ACCESS_KEY_ID
aws_secret_access_key = $AWS_SECRET_ACCESS_KEY
EOF
APP_CONFIG_CHANGED=$(( APP_CONFIG_CHANGED | FILE_CHANGED ))

# Spring Boot picks up ./application.properties from the working directory, which the unit sets to
# SERVICE_HOME. The "prod" profile is NOT active on the server, so application-prod.properties in the
# jar is never read and this file is the whole of the app's Spring configuration.
install_file "$SERVICE_HOME/application.properties" 640 "$SERVICE_USER":"$SERVICE_USER" <<EOF
# Managed by bin/server/provision.sh. See SERVER.md.

# Loopback only: Caddy is the one thing that should reach the app directly.
server.address=127.0.0.1
server.port=8080
spring.application.name=photo-gallery

spring.datasource.url=jdbc:postgresql://localhost/$DB_NAME
spring.datasource.username=$DB_USER
spring.datasource.password=$DB_PASSWORD
spring.datasource.driver-class-name=org.postgresql.Driver

spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect
spring.jpa.hibernate.ddl-auto=validate
spring.jpa.show-sql=false
spring.jpa.properties.hibernate.format_sql=true

spring.datasource.hikari.maximum-pool-size=10
spring.datasource.hikari.minimum-idle=5
spring.datasource.hikari.idle-timeout=300000

spring.jpa.properties.hibernate.current_session_context_class=org.springframework.orm.hibernate5.SpringSessionContext

server.servlet.session.tracking-modes=cookie
server.servlet.session.cookie.http-only=true
server.servlet.session.cookie.secure=false
EOF
APP_CONFIG_CHANGED=$(( APP_CONFIG_CHANGED | FILE_CHANGED ))


########################################################################################################
step "systemd unit"

# Argument order matters and is not interchangeable:
#   -DconfigPath=...                before -jar, because it is a JVM system property
#   -Daws.sharedCredentialsFile=... before -jar, same reason
#   --photoweb.image.source=...     after the jar, because it is a Spring application argument
#
# sharedCredentialsFile is spelled out because ~/.aws/credentials cannot work here: the service
# account's home is outside /home so $HOME is unreliable, and ProtectHome=true hides it anyway.
install_file /etc/systemd/system/photoweb.service 644 root:root <<EOF
# Managed by bin/server/provision.sh. See SERVER.md.
[Unit]
Description=PhotoWeb Spring Boot Application
After=network.target postgresql.service
Wants=network.target

[Service]
Type=simple
User=$SERVICE_USER
Group=$SERVICE_USER
WorkingDirectory=$SERVICE_HOME
ExecStart=/usr/bin/java -Xmx$JAVA_HEAP $JAVA_OPTS -Daws.sharedCredentialsFile=$CONF_DIR/credentials -DconfigPath=$CONF_DIR/config.properties -jar $JAR_PATH --photoweb.image.source=$IMAGE_SOURCE
SuccessExitStatus=143
TimeoutStopSec=10
Restart=on-failure
RestartSec=5

# glibc hands threads separate malloc arenas, up to 8 per core, and the fragmentation across them is
# resident memory that no JVM flag bounds. MemoryHigh/MemoryMax come from SERVICE_MEMORY_* in
# server.env and are left out entirely when those are empty.
Environment=MALLOC_ARENA_MAX=2
${SERVICE_MEMORY_HIGH:+MemoryHigh=$SERVICE_MEMORY_HIGH}
${SERVICE_MEMORY_MAX:+MemoryMax=$SERVICE_MEMORY_MAX}

NoNewPrivileges=true
PrivateTmp=true
ProtectSystem=strict
ReadWritePaths=$SERVICE_HOME $DATA_DIR
ProtectHome=true

StandardOutput=journal
StandardError=journal
SyslogIdentifier=photoweb

[Install]
WantedBy=multi-user.target
EOF
UNIT_CHANGED=$FILE_CHANGED

[[ $UNIT_CHANGED -eq 1 ]] && systemctl daemon-reload
systemctl enable -q photoweb.service

if [[ ! -f "$JAR_PATH" ]]; then
    note "no jar at $JAR_PATH yet - enabled but not started; the first publish will start it"
elif [[ $UNIT_CHANGED -eq 1 || $APP_CONFIG_CHANGED -eq 1 ]]; then
    systemctl restart photoweb.service
    note "restarted photoweb"
fi


########################################################################################################
step "restore.sh"

# What bin/publish-db.sh runs over ssh at the end of a publish, and the only thing that installs a
# new jar. Owned by the admin user because that is who publish-db.sh logs in as.
install_file "/home/$ADMIN_USER/restore.sh" 755 "$ADMIN_USER":"$ADMIN_USER" <<EOF
#!/bin/bash
#
# Managed by bin/server/provision.sh - edit it there. Run over ssh by bin/publish-db.sh, which has
# already left db.backup (and usually a new jar) in this directory. See PUBLISHING.md.
#
#   ./restore.sh              install the jar if there is one, then replace the database
#   ./restore.sh --jar-only   install the jar and leave the database alone
#
# No "set -e": pg_restore's exit status covers errors it was told to ignore, and the ownership and
# ACL statements in a dump taken on the laptop routinely produce a few. The checks at the end are
# what decides whether the publish worked.

set -uo pipefail
cd "\$(dirname "\$0")"

JAR_ONLY=no
[ "\${1:-}" = "--jar-only" ] && JAR_ONLY=yes

sudo systemctl stop photoweb

if [ -f "./$JAR_NAME" ]; then
    sudo install -o $SERVICE_USER -g $SERVICE_USER -m 755 "./$JAR_NAME" "$JAR_PATH"
    echo "installed \$(ls -l "./$JAR_NAME" | awk '{print \$5}') bytes to $JAR_PATH"
fi

if [ -f ./db.backup ] && [ "\$JAR_ONLY" = no ]; then
    sudo install -o postgres -g postgres -m 600 ./db.backup ~postgres/db.backup
    sudo -u postgres dropdb --if-exists $DB_NAME
    sudo -u postgres createdb $DB_NAME
    sudo -u postgres pg_restore -c -C -d $DB_NAME ~postgres/db.backup
    sudo rm -f ~postgres/db.backup
fi

sudo systemctl start photoweb

# The restore replaced the database the app validates its mappings against, so "did it come back up"
# is the only check worth making, and publish-db.sh needs a non-zero exit to report a failed publish.
# "Up" means answering http, which it only does once startup has finished: the unit is Type=simple, so
# systemd calls it active the moment java launches. Any other state means java has already exited.
for i in \$(seq 1 90); do
    curl -fs -o /dev/null --max-time 5 http://127.0.0.1:8080/ && { echo "photoweb is running"; exit 0; }
    systemctl is-active --quiet photoweb || { echo "photoweb exited during startup" >&2; break; }
    sleep 2
done
echo "photoweb did not come back up - sudo journalctl -u photoweb -n 100 --no-pager" >&2
exit 1
EOF


########################################################################################################
step "Caddy and TLS"

# Caddy is both the proxy and the ACME client: it gets the certificates, renews them and redirects
# http to https by itself, so there is no certbot, timer or reload hook. From Caddy's own repository,
# because the version Ubuntu packages is years behind.
if [[ ! -f /etc/apt/sources.list.d/caddy-stable.list ]]; then
    curl -fsSL https://dl.cloudsmith.io/public/caddy/stable/gpg.key \
        | gpg --batch --yes --dearmor -o /usr/share/keyrings/caddy-stable-archive-keyring.gpg
    chmod 644 /usr/share/keyrings/caddy-stable-archive-keyring.gpg
    # Written last, and only once complete: its existence is what marks this step as done.
    CADDY_LIST="$(mktemp)"
    curl -fsSL https://dl.cloudsmith.io/public/caddy/stable/debian.deb.txt -o "$CADDY_LIST"
    install -m 644 "$CADDY_LIST" /etc/apt/sources.list.d/caddy-stable.list
    rm -f "$CADDY_LIST"
    apt-get update -qq
    note "added the Caddy apt repository"
else
    note "unchanged: Caddy apt repository"
fi
# confold: the Caddyfile is a dpkg conffile that this script rewrites, and an upgrade that changed the
# packaged one would otherwise stop to ask which to keep.
apt-get install -y -qq -o Dpkg::Options::=--force-confold caddy
note "caddy: $(caddy version)"

ACME_CA_LINE=""
[[ "$ACME_STAGING" == "true" ]] && ACME_CA_LINE="acme_ca https://acme-staging-v02.api.letsencrypt.org/directory"

install_file /etc/caddy/Caddyfile 644 root:root <<EOF
# Managed by bin/server/provision.sh. See SERVER.md.
{
	email $ACME_EMAIL
	$ACME_CA_LINE
	# No h3: it needs UDP 443, which the Lightsail firewall does not open, and the bytes that would
	# benefit come from S3 anyway.
	servers {
		protocols h1 h2
	}
}

# www. is a redirect, not a second copy of the site: one canonical origin keeps the pw_unlock cookie
# and the session cookie from being issued against two different hosts.
www.$DOMAIN {
	redir https://$DOMAIN{uri} permanent
}

$DOMAIN {
	log {
		output file /var/log/caddy/access.log {
			roll_size 20MiB
			roll_keep 5
		}
	}

	# Covers JSON by default, which matters: uncompressed, /api/categories is hundreds of KB on every
	# page load.
	encode zstd gzip

	# Crawlers refused before they reach the app. ExaSearchBot rendered the whole SPA at ~10 requests a
	# second, spread across a /24 so that no per-IP limit would ever trip; robots.txt (in the jar) asks
	# it to stop, and this makes it stop now. To add one: (?i)(ExaSearchBot|OtherBot)
	@bots header_regexp User-Agent (?i)ExaSearchBot
	abort @bots

	# Everything, including /img/**, which is how the permission check gets applied to image bytes.
	# There is nothing static to serve here: the SPA is inside the jar. See PROXY.md.
	reverse_proxy 127.0.0.1:8080
}
EOF

# Validated as caddy, not root: validating opens the log file, and one created by root is one the
# service then cannot write to.
install -d -o caddy -g caddy -m 755 /var/log/caddy
sudo -u caddy -H caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile
systemctl enable -q caddy
systemctl reload-or-restart caddy

# Caddy gets certificates in the background, so ask it over TLS. Any HTTP status will do: on a new box
# it is a 502, because the app is not running yet. Staging certificates are untrusted, hence -k there;
# with no certificate at all the handshake fails either way.
CURL_TLS=(curl -s -o /dev/null --max-time 5)
[[ "$ACME_STAGING" == "true" ]] && CURL_TLS+=(-k)
has_cert() { "${CURL_TLS[@]}" --resolve "$1:443:127.0.0.1" "https://$1/"; }

CERT_STATUS="NOT ISSUED - the site is unreachable until it is"
for attempt in $(seq 1 30); do
    if has_cert "$DOMAIN" && has_cert "www.$DOMAIN"; then
        CERT_STATUS="issued for $DOMAIN and www.$DOMAIN (Caddy renews it)"
        [[ "$ACME_STAGING" == "true" ]] && CERT_STATUS="STAGING, untrusted by browsers - set ACME_STAGING=false"
        break
    fi
    sleep 2
done
note "certificate: $CERT_STATUS"
if [[ "$CERT_STATUS" == NOT* ]]; then
    note "Almost always DNS: $DOMAIN and www.$DOMAIN must both resolve to this instance, with ports 80"
    note "and 443 open in the Lightsail firewall. Caddy keeps retrying by itself, so there is no need to"
    note "re-run this script. To watch it:  sudo journalctl -u caddy -f"
fi


########################################################################################################
step "cron"

if [[ -n "$DAILY_RESTART_CRON" ]]; then
    # /etc/cron.d rather than a user crontab so this file is managed like every other one here.
    # Certificate renewal is NOT here: Caddy does its own.
    install_file /etc/cron.d/photoweb 644 root:root <<EOF
# Managed by bin/server/provision.sh.
#
# Presigned S3 URLs are memoised in the JVM and re-signed on restart, so every restart costs
# returning visitors one round of image downloads. Do it when nobody is looking. See PROXY.md.
$DAILY_RESTART_CRON root /usr/bin/systemctl restart photoweb.service
EOF
else
    rm -f /etc/cron.d/photoweb
    note "DAILY_RESTART_CRON empty - no restart cron"
fi


########################################################################################################
step "Update schedule"

# Ubuntu's default is some time from 06:00 to 07:00, when the old server kept running out of memory. This is
# also shortly before the daily restart and REBOOT_TIME, which put the updates into effect.
# Near the end of this script because restarting the timer after 10:00 starts a run at once, and that would hold
# the apt lock this script needs.
install_file /etc/systemd/system/apt-daily-upgrade.timer.d/photoweb.conf 644 root:root <<EOF
# Managed by bin/server/provision.sh. See SERVER.md.
[Timer]
OnCalendar=
OnCalendar=*-*-* 10:00 UTC
RandomizedDelaySec=0
EOF
if [[ $FILE_CHANGED -eq 1 ]]; then
    systemctl daemon-reload
    systemctl restart apt-daily-upgrade.timer
fi
systemctl enable -q --now apt-daily.timer apt-daily-upgrade.timer


########################################################################################################
step "Firewall"

if [[ "$ENABLE_UFW" == "true" ]]; then
    ufw allow OpenSSH          # first, and before enabling, or this ssh session is the last one
    ufw allow 80,443/tcp
    ufw --force enable
    ufw status
else
    note "ufw left alone (Lightsail's own firewall is in front of the instance)"
fi


########################################################################################################
step "Provisioned"

note "postgres     $(psql_pg -Atqc 'select version()' | cut -d, -f1)"
note "database     $DB_NAME, $(psql_pg -Atqc "select count(*) from information_schema.tables where table_schema='public'" -d "$DB_NAME") tables"
note "certificate  $CERT_STATUS"
note "jar          $([[ -f "$JAR_PATH" ]] && echo "$JAR_PATH" || echo 'not installed yet')"
note "photoweb     $(systemctl is-active photoweb.service || true)"
[[ -f /var/run/reboot-required ]] && note "REBOOT NEEDED to finish installing updates:  sudo reboot"
echo
if [[ ! -f "$JAR_PATH" ]]; then
    note "Next: publish from the laptop, which ships the jar and the database and starts the app:"
    note "  bin/server/setup-server.sh --skip-provision --jar target/$JAR_NAME --publish"
fi
