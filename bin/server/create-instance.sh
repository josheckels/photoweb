#!/bin/bash
#
# Creates the Lightsail instance the gallery runs on, and nothing else - it stops at a bare Ubuntu box
# with an IP and an open port 22. provision.sh is what turns that into a server. See SERVER.md.
#
#   bin/server/create-instance.sh
#
# Idempotent: an instance, static IP or firewall rule that already exists is left alone, so this is
# also the way to re-check that the firewall and DNS still say what they should.
#
# The AWS profile here is LIGHTSAIL_PROFILE, NOT the photoweb one. photoweb is an IAM user with
# s3:GetObject on two buckets and no other permission at all, which is the point of it.

set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ENV_FILE="${1:-$HERE/server.env}"

[[ -r "$ENV_FILE" ]] || {
    echo "cannot read $ENV_FILE" >&2
    echo "  cp $HERE/server.env.example $HERE/server.env   and fill it in" >&2
    exit 1
}
# shellcheck disable=SC1090
source "$ENV_FILE"

: "${DOMAIN:?DOMAIN is not set in $ENV_FILE}"
LIGHTSAIL_PROFILE="${LIGHTSAIL_PROFILE:-default}"
LIGHTSAIL_REGION="${LIGHTSAIL_REGION:-us-west-2}"
LIGHTSAIL_AZ="${LIGHTSAIL_AZ:-${LIGHTSAIL_REGION}a}"
INSTANCE_NAME="${INSTANCE_NAME:-photoweb}"
STATIC_IP_NAME="${STATIC_IP_NAME:-${INSTANCE_NAME}-ip}"
BLUEPRINT_ID="${BLUEPRINT_ID:-ubuntu_24_04}"
BUNDLE_ID="${BUNDLE_ID:-micro_2_0}"
KEY_PAIR_NAME="${KEY_PAIR_NAME:-}"
MANAGE_DNS="${MANAGE_DNS:-false}"

command -v aws >/dev/null 2>&1 || { echo "the aws CLI is not installed" >&2; exit 1; }

ls_() { aws lightsail --profile "$LIGHTSAIL_PROFILE" --region "$LIGHTSAIL_REGION" "$@"; }
# Lightsail's DNS zones live in us-east-1 whatever region the instance is in. This is not a mistake.
dns_() { aws lightsail --profile "$LIGHTSAIL_PROFILE" --region us-east-1 "$@"; }

step() { printf '\n>>> %s\n' "$*"; }
note() { printf '    %s\n' "$*"; }


########################################################################################################
step "Instance $INSTANCE_NAME"

if ls_ get-instance --instance-name "$INSTANCE_NAME" >/dev/null 2>&1; then
    note "unchanged: already exists"
else
    CREATE=(create-instances
        --instance-names "$INSTANCE_NAME"
        --availability-zone "$LIGHTSAIL_AZ"
        --blueprint-id "$BLUEPRINT_ID"
        --bundle-id "$BUNDLE_ID")
    [[ -n "$KEY_PAIR_NAME" ]] && CREATE+=(--key-pair-name "$KEY_PAIR_NAME")
    ls_ "${CREATE[@]}" >/dev/null
    note "created ($BLUEPRINT_ID, $BUNDLE_ID, $LIGHTSAIL_AZ)"
fi

for attempt in $(seq 1 60); do
    STATE="$(ls_ get-instance --instance-name "$INSTANCE_NAME" --query 'instance.state.name' --output text)"
    [[ "$STATE" == running ]] && break
    [[ $attempt -eq 60 ]] && { echo "instance is still '$STATE' after 5 minutes" >&2; exit 1; }
    note "state: $STATE"
    sleep 5
done
note "state: running"


########################################################################################################
step "Static IP $STATIC_IP_NAME"

# Without one the public IP changes every time the instance is stopped, and the DNS record and the
# certificate quietly stop matching the box.
if ls_ get-static-ip --static-ip-name "$STATIC_IP_NAME" >/dev/null 2>&1; then
    note "unchanged: already allocated"
else
    ls_ allocate-static-ip --static-ip-name "$STATIC_IP_NAME" >/dev/null
    note "allocated"
fi

ATTACHED_TO="$(ls_ get-static-ip --static-ip-name "$STATIC_IP_NAME" --query 'staticIp.attachedTo' --output text)"
if [[ "$ATTACHED_TO" == "$INSTANCE_NAME" ]]; then
    note "unchanged: attached to $INSTANCE_NAME"
else
    ls_ attach-static-ip --static-ip-name "$STATIC_IP_NAME" --instance-name "$INSTANCE_NAME" >/dev/null
    note "attached to $INSTANCE_NAME"
fi

IP="$(ls_ get-static-ip --static-ip-name "$STATIC_IP_NAME" --query 'staticIp.ipAddress' --output text)"
note "address: $IP"


########################################################################################################
step "Firewall"

# put-instance-public-ports REPLACES the whole set, so this is the complete list and anything opened
# by hand in the console is closed again. Deliberate: this file is where the answer lives.
ls_ put-instance-public-ports --instance-name "$INSTANCE_NAME" --port-infos \
    fromPort=22,toPort=22,protocol=TCP \
    fromPort=80,toPort=80,protocol=TCP \
    fromPort=443,toPort=443,protocol=TCP >/dev/null
note "open: 22, 80, 443 (Postgres and the app's 8080 stay private)"


########################################################################################################
step "DNS"

set_a_record() {  # set_a_record <name>
    local name="$1" entry_id
    entry_id="$(dns_ get-domain --domain-name "$DOMAIN" \
        --query "domain.domainEntries[?name=='$name' && type=='A'].id | [0]" --output text 2>/dev/null || echo None)"
    if [[ "$entry_id" == "None" || -z "$entry_id" ]]; then
        dns_ create-domain-entry --domain-name "$DOMAIN" \
            --domain-entry "name=$name,type=A,target=$IP" >/dev/null
        note "created A $name -> $IP"
    else
        dns_ update-domain-entry --domain-name "$DOMAIN" \
            --domain-entry "id=$entry_id,name=$name,type=A,target=$IP" >/dev/null
        note "set A $name -> $IP"
    fi
}

if [[ "$MANAGE_DNS" == "true" ]]; then
    set_a_record "$DOMAIN"
    set_a_record "www.$DOMAIN"
else
    note "MANAGE_DNS is false - point these at the instance wherever the zone is hosted:"
    note "  $DOMAIN.      A  $IP"
    note "  www.$DOMAIN.  A  $IP"
fi


########################################################################################################
step "Created"

note "Both names must resolve to $IP before Caddy can get a certificate, and the site is"
note "unreachable until it has one. Check with:"
note "  dig +short $DOMAIN www.$DOMAIN"
echo
note "Then:  bin/server/setup-server.sh --jar target/${JAR_NAME:-photoweb-1.0-SNAPSHOT.jar} --publish"
