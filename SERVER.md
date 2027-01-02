# Building the production server

The gallery runs on one AWS Lightsail instance: Caddy in front, a Spring Boot fat jar behind it, and
a PostgreSQL the laptop publishes into. Everything it needs to exist is in `bin/server/`.

It used to be a text file of commands to paste — `Lightsail setup.txt`, kept next to the photos on
the external drive. That worked while the answer to "what is on the box?" was "whatever I typed",
but it drifted: the file still installs Tomcat 9 for a WAR that became a fat jar, still calls for
Java 11 where the box runs 17, and never mentions the PGDG apt repository that `pgvector` comes
from — which is the one package a rebuild would silently omit, taking the whole face schema with it.

Three scripts replace it.

| Script | Where it runs | What it does |
|---|---|---|
| `bin/server/create-instance.sh` | laptop | Lightsail instance, static IP, firewall, optionally DNS |
| `bin/server/setup-server.sh` | laptop | ships `provision.sh` to the instance and runs it; then the jar; then the database |
| `bin/server/provision.sh` | server, as root | everything else — packages, Postgres, config, systemd, Caddy, TLS, cron |

All three read one file, `bin/server/server.env`, copied from `server.env.example` and gitignored
because the database password lives in it.

## From nothing to a live site

```bash
cp bin/server/server.env.example bin/server/server.env
$EDITOR bin/server/server.env

bin/server/create-instance.sh                    # prints the static IP
# point DOMAIN and www.DOMAIN at that IP, and wait for it: dig +short jeckels.com

mvn package
bin/server/setup-server.sh --jar target/photoweb-1.0-SNAPSHOT.jar --publish
```

The last line provisions the box, copies the jar, and then runs `bin/publish-db.sh` — the same script
**Tools > Publish Database to Production** runs, described in PUBLISHING.md. Nothing about the first
deploy is special; it is a publish that happens to be the first one.

Each of the three phases can be run alone (`--skip-provision`, `--jar` without `--publish`,
`--publish` without `--jar`), and all of them can be re-run. `provision.sh` compares every file it
manages against what it is about to write and says `unchanged` rather than rewriting it, so re-running
after an edit to `server.env` changes exactly what the edit changed.

## Deploying after that

```bash
bin/deploy.sh              # build the last commit and install it; the live data is left alone
bin/deploy.sh --with-db    # the same, then replace the live database with the laptop's
bin/deploy.sh --rollback   # put back the jar that was running before the last deploy
```

It builds **the last commit**, cloned to a temporary directory, and lists any uncommitted changes it is leaving
out. Use `--with-db` when the code needs a schema change, since the schema only ever arrives inside the dump.

A deploy counts as working when the app, asked over ssh, serves the page that was just built and can answer
`/api/categories`. If not, it shows the end of the log and puts the previous jar back. It doesn't do that after
`--with-db`, because the old code may not fit the new database. Then it checks the public address too, so a problem
with Caddy or DNS is reported as that. The site is down for as long as the app takes to restart.

The jar that was running is kept in the admin user's home as `previous.jar`, and only replaced while the site is up, so
two bad deploys in a row still leave a good one to go back to. There is only the one.

**It refuses a server that `provision.sh` didn't build**, including the one from before Caddy. That server's
`restore.sh` ignores `--jar-only`, and would put whatever `db.backup` was last left there over the live database.

## Keeping it patched

| What | How it gets updates |
|---|---|
| Ubuntu's packages, including Java | security fixes, every day at 10:00 UTC |
| Caddy, Postgres 18.x, pgvector | every new release, in the same run |
| The kernel | the same, then a reboot at `REBOOT_TIME` (11:10 UTC) when one is needed |
| Spring Boot, Tomcat and everything else in the jar | **only by updating `pom.xml` or `frontend/` and deploying** |

Ubuntu's `unattended-upgrades` does the work, and `provision.sh` adds Caddy's and Postgres's repositories to what
it covers. Caddy matters most: it is what faces the internet, and it has its own TLS code, so Ubuntu's OpenSSL
fixes do nothing for it. A new major version of Postgres or Ubuntu never installs itself.

The run is at 10:00 rather than Ubuntu's 06:00 to 07:00 because the old server kept running out of memory at that
time of day. The daily restart at 11:00 is what puts a new Java into use. Livepatch can't replace the reboots,
because it needs snapd.

Re-running `provision.sh` brings every package up to date as well, and says if a reboot is needed. Nothing sends
mail when an update fails, so look now and then:

```bash
ssh -i "$SSH_KEY" ubuntu@jeckels.com \
  'tail -5 /var/log/unattended-upgrades/unattended-upgrades.log; apt list --upgradable; ls /var/run/reboot-required'
```

## Replacing the live server

Build the new box under a temporary name, test it over real HTTPS, then move the live static IP onto it.
Nobody waits for DNS, and moving the IP back is the rollback. Expect a few minutes of downtime at the
switch: the new box can only get a certificate for the real domain once that name reaches it.

The examples use `new.jeckels.com`, `photoweb-2027` and `photoweb-2027-ip` for the new box, and
`OLD_INSTANCE` and `OLD_IP_NAME` for whatever step 1 says the live one is called.

### 1. Find the live server

Use a profile for the AWS account that owns it. `aws login --profile NAME` creates one.

```bash
export AWS_PROFILE=jeckels AWS_REGION=us-west-2
aws lightsail get-instances --query "instances[].[name,publicIpAddress,isStaticIp,sshKeyName,bundleId]" --output table
aws lightsail get-static-ips --query "staticIps[].[name,ipAddress,attachedTo]" --output table
aws lightsail get-bundles --query "bundles[?instanceType=='micro'].[bundleId,isActive,price,supportedPlatforms[0]]" --output table
aws lightsail get-blueprints --query "blueprints[?contains(blueprintId, 'ubuntu')].[blueprintId,version,isActive]" --output table
```

If the address `dig +short jeckels.com` gives isn't in that list, this is the wrong account or region:
stop. Note the live server's instance, static IP and SSH key names.

### 2. Create `server.env`

Copy `server.env.example` to `server.env` and set:

| Setting | Value |
|---|---|
| `DOMAIN` | `new.jeckels.com` |
| `SITE_BASE_URL` | `https://new.jeckels.com/`, or `bin/deploy.sh` would check the live site instead |
| `ACME_EMAIL` | a real address |
| `LIGHTSAIL_PROFILE` | the profile from step 1 |
| `INSTANCE_NAME`, `STATIC_IP_NAME` | new names. Reusing the live ones would build nothing new |
| `BLUEPRINT_ID`, `BUNDLE_ID` | ones step 1 lists, the bundle active and for Linux |
| `KEY_PAIR_NAME` | the live server's SSH key name, so that `SSH_KEY` fits both. Leave it empty for `LightsailDefaultKeyPair` |
| `DB_USER` | `photoweb`. `provision.sh` refuses `postgres` |
| `DB_PASSWORD` | a new password, in single quotes |
| `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY` | the `photoweb-server-reader` key; see [The two IAM users](#the-two-iam-users) |

### 3. Create the box and its temporary name

```bash
bin/server/create-instance.sh
```

The commands from here on use `$SSH_KEY`, so load the settings with `source bin/server/server.env`.

Add `A` records for `new` and `www.new` pointing at the address it prints. Both are needed, because
`provision.sh` always sets up the `www.` name too. Leave `MANAGE_DNS=false`: `www` is a `CNAME` in the
live zone, and the script only knows how to write `A` records. Then, once both resolve:

```bash
dig +short new.jeckels.com www.new.jeckels.com
ssh -i "$SSH_KEY" ubuntu@new.jeckels.com 'cloud-init status --wait'
```

### 4. Provision and deploy

```bash
bin/server/setup-server.sh
bin/deploy.sh --with-db
```

The second builds **the last commit**, so commit first. A failure on an `apt` lock in the first means a new
box is still updating itself. Wait a few minutes and re-run. Both go to `DOMAIN`, so the live site is
untouched; the admin UI still publishes to the live one.

### 5. Test

```bash
curl -I https://new.jeckels.com/            # 200, and no certificate error
curl -I http://new.jeckels.com/             # redirects to https
curl -I https://www.new.jeckels.com/        # redirects to new.jeckels.com
curl -m 5 http://new.jeckels.com:8080/      # must fail
ssh -i "$SSH_KEY" ubuntu@new.jeckels.com \
  'systemctl status photoweb caddy --no-pager | grep -E "Active|Memory"; free -m; sudo journalctl -u photoweb -p err --no-pager'
```

- In a browser: categories, photos, a full-size download, and a share link. The admin UI builds those from
  `SiteBaseURL` in `src/config.properties`, so change the start of one to `https://new.jeckels.com/`.
- Run `sudo reboot` on the box and check that the site comes back by itself.
- Leave it a day and look at the memory again. If `photoweb` settles near `MemoryHigh`, use a bigger bundle.

### 6. Cut over

If the code or data has changed since step 4, run `bin/deploy.sh --with-db` again. Then move the address:

```bash
aws lightsail detach-static-ip --static-ip-name photoweb-2027-ip
aws lightsail detach-static-ip --static-ip-name OLD_IP_NAME
aws lightsail attach-static-ip --static-ip-name OLD_IP_NAME --instance-name photoweb-2027
aws lightsail get-static-ip --static-ip-name OLD_IP_NAME --query staticIp.attachedTo
```

**Only once that prints the new instance's name**, set `DOMAIN=jeckels.com`,
`SITE_BASE_URL=https://jeckels.com/` and `STATIC_IP_NAME=OLD_IP_NAME` in `server.env`. Any earlier, and
`setup-server.sh` would provision the live server instead. Then, forgetting the old box's host key:

```bash
ssh-keygen -R jeckels.com; ssh-keygen -R "$(dig +short jeckels.com)"
bin/server/setup-server.sh                  # switches the domain and gets its certificate
curl -I https://jeckels.com/                # 200, with a Via or Server header naming Caddy
curl -I https://www.jeckels.com/
```

Finish by publishing once from the admin UI, which checks that it reaches the new box.

If step 1 says the live address is *not* static, there is nothing to move. Point the `jeckels.com` `A`
record at the new box's static IP instead, wait for `dig` to agree, and then change `DOMAIN` and
`SITE_BASE_URL` and carry on from `ssh-keygen`.

### 7. Roll back, or clean up

To roll back, detach `OLD_IP_NAME`, attach it to `OLD_INSTANCE`, and run the two `ssh-keygen -R` commands
again. The old box still has everything, including its certificate, for as long as that lasts.

After a week or two: snapshot the old instance and delete it, release the temporary static IP (AWS may
charge for one that isn't attached), and remove the two temporary DNS records.

## Why the database has to come last

`spring.jpa.hibernate.ddl-auto=validate`, and there are no migrations — the schema arrives inside the
dump. So a freshly provisioned box has an empty `photo_gallery` that the application **cannot start
against**: it will fail validation and the unit will sit in a restart loop. `provision.sh` therefore
enables the service without starting it, and `restore.sh` on the server is what starts it once there
is a schema. It then waits up to a few minutes for the app to answer on port 8080, and fails if it doesn't:
"active" in systemd only means that java launched, which is also true of an app about to fail validation.

That is also why `provision.sh` ends by telling you to publish, and why a green run of it does not
mean the site is up.

## What changed from the old notes

**Tomcat is gone.** The application has been a self-contained Spring Boot jar for some time, but the
service account was still `tomcat` with a home of `/opt/tomcat`, and an unused Tomcat 9 was installed
next to it. The account is now `photoweb` with a home of `/opt/photoweb`, and no servlet container is
installed at all.

This means **`bin/server/` builds a new box, not the one currently running.** The live server's
`restore.sh` still copies the jar into `/opt/tomcat`, it still runs nginx and certbot, and it should
be left alone until it is replaced — publishing to it keeps working exactly as before, because
`publish-db.sh` only ever calls `./restore.sh` and does not care what that script does. Converting
the existing box in place is not supported; rebuilding is the intended path. See
[Replacing the live server](#replacing-the-live-server).

**Ubuntu 24.04, Java 25 and Postgres 18.** 24.04 is the newest Ubuntu Lightsail offers as of January 2027;
when 26.04 appears, `BLUEPRINT_ID` is the only thing to change. The live server is on 22.04, Java 17 and Postgres 14, the last of which stopped getting fixes in November 2026. Java is pinned as
`openjdk-25-jre-headless` rather than `default-jre`, which means something different on every release.

The jar is still compiled for Java 17 (`java.version` in `pom.xml`) because a publish ships it to
whichever server is live. Raise it only once nothing runs 17 any more.

The laptop's Postgres can stay on 14: a dump restores into a newer major version, just not an older one.

**The PGDG apt repository, and `pgvector`.** Ubuntu 24.04 itself only carries Postgres 16, so 18 and
`postgresql-18-pgvector` come from PGDG. Without `pgvector`, a publish restores every table except `photo_face` — `pg_restore`
reports the failure and carries on, and the app then fails Hibernate validation on a schema that looks
fine in `psql`.

**A swapfile.** 1GB of RAM shared between a JVM and Postgres, with no swap, is how the OOM killer
gets to choose which of them dies. 2GB by default; set `SWAP_SIZE=` to skip it.

**Swap is not enough on its own.** In December 2026 the kernel OOM-killed the JVM three times in four
days, always between 06:00 and 08:00 UTC, with `-Xmx180m` and the JVM resident at ~390MB. Each time the
box paged for the better part of an hour before the global OOM killer acted, and ssh was as dead as
everything else. So the unit now carries:

- `JAVA_OPTS`, capping the memory `-Xmx` doesn't cover: metaspace, the JIT code cache, thread stacks,
  and (via `MALLOC_ARENA_MAX=2`) glibc's per-thread malloc arenas. `TrimNativeHeapInterval` gives freed
  malloc memory back to the kernel every five minutes.
- `JAVA_HEAP=140m`, down from the 180m above. Only about 35MB of the heap is live data.
- `MemoryHigh`/`MemoryMax` from `SERVICE_MEMORY_HIGH`/`SERVICE_MEMORY_MAX`, so a JVM that outgrows
  its budget is killed by its own cgroup and restarted by `Restart=on-failure` in seconds, instead of
  dragging the whole box into swap. Sized for the 1GB bundle; raise them with the bundle.

Check where it settles with `systemctl status photoweb | grep Memory`. Sitting at `MemoryHigh` means
it is being throttled, and both limits want raising.

**No snapd.** The Ubuntu image ships `lxd`, `amazon-ssm-agent` and `aws-cli` as snaps. Nothing uses
them, and snapd was among the processes failing its watchdog during those incidents. `provision.sh`
removes them, purges snapd and holds it; set `REMOVE_SNAPD=false` to keep them.

**Caddy, instead of nginx and certbot.** Caddy is the proxy and the ACME client in one service. It gets
the certificates, renews them, and redirects http to https without being told to, so the certbot timer,
the deploy hook that reloaded nginx, and the http-only site that existed just to bootstrap the first
certificate are all gone. The whole of its configuration is `/etc/caddy/Caddyfile`, generated by
`provision.sh`. It comes from Caddy's own apt repository, since the version Ubuntu packages is years behind.

Until the first certificate is issued **the site is unreachable**, because Caddy redirects http to an
https it can't serve yet. That is nearly always DNS not yet pointing at the instance. `provision.sh`
waits a minute and says if there is still no certificate, but Caddy keeps retrying by itself, so there
is nothing to re-run. `sudo journalctl -u caddy -f` shows the attempts.

`ACME_STAGING=true` gets an untrusted certificate for testing a rebuild. Set it back to `false` and
re-run to get the real one.

It is expected to use somewhat more memory than nginx did, which is worth a look on a 1GB box:
`systemctl status caddy | grep Memory`.

**`scram-sha-256`.** The old box was set to `md5` and is left that way; there is no reason for a new
one to be. Set `PG_PASSWORD_ENCRYPTION=md5` if you want the old behaviour. Note that the order matters
and `provision.sh` gets it right: the password verifier is stored in whatever scheme is in force when
it is set, so setting the password before the encryption method leaves an md5 hash that no scram
login can use.

**A `labkey` role.** The laptop's dump says `labkey` owns every table, and no such role existed on the
server, so every `ALTER ... OWNER TO` in the restore failed. `pg_restore` ignores them and leaves
everything owned by `postgres`, which works — but it buried any *real* restore failure in several
hundred lines of identical noise. The role is created `NOLOGIN`; nothing ever connects as it.

**The app doesn't connect as `postgres`.** That is a superuser, so a SQL injection bug could have run commands on
the server. The app now connects as `photoweb`, which reaches the tables by being a member of `labkey`. Membership
survives a publish dropping the database, which grants on the tables would not. The `postgres` role has no
password; administer it with `sudo -u postgres psql`.

**Explicit ports.** `put-instance-public-ports` replaces the instance's whole firewall rather than
adding to it, so `create-instance.sh` is the complete list: 22, 80, 443. Postgres and the app's 8080
are not on it and are not reachable from outside. `ufw` is left off, as it is on the current box,
since Lightsail's firewall sits in front of the instance, and the app listens on 127.0.0.1 only; `ENABLE_UFW=true` turns it on as well.

## The two IAM users

This part is unchanged from PROXY.md's setup, and is the one thing the scripts cannot create for you.

The laptop writes to the buckets and the server only reads them, so they get different keys:

| User | Policy | Actions |
|---|---|---|
| `photoweb-admin` | `photoweb-buckets-rw` | `s3:GetObject`, `s3:PutObject`, `s3:DeleteObject` |
| `photoweb-server-reader` | `photoweb-buckets-ro` | `s3:GetObject` |

Both scoped to `arn:aws:s3:::photo.jeckels.com/*` and `arn:aws:s3:::resized.jeckels.com/*`, and
neither gets `ListBucket`: nothing in the code lists, and leaving it out means a stolen key cannot
enumerate the library.

They must be **long-lived IAM user access keys, not SSO or STS**. A presigned URL cannot outlive the
credentials that signed it, and temporary credentials expire well inside the 7-day signature PROXY.md
wants. Lightsail has no instance roles either, so there is nothing ambient to fall back on.

Put the server's key in `server.env` as `AWS_ACCESS_KEY_ID` / `AWS_SECRET_ACCESS_KEY`. Left blank,
`setup-server.sh` falls back to the laptop's `[photoweb]` profile so a rebuild is not blocked on
creating an IAM user — and says loudly that it has just given the server a read-write key.

`provision.sh` writes it to `/etc/photoweb/credentials` as `[photoweb]`, **not** `[profile photoweb]`
— that prefix belongs to `~/.aws/config` alone, and the SDK silently fails to find a profile written
the other way. `~/.aws/credentials` cannot be used here at all: the service account's home is outside
`/home`, so `$HOME` is unreliable, and the unit sets `ProtectHome=true`. Hence the explicit
`-Daws.sharedCredentialsFile`.

## What ends up on the box

| Path | Written by | Contents |
|---|---|---|
| `/opt/photoweb/photoweb-1.0-SNAPSHOT.jar` | `restore.sh` | the application, SPA included |
| `/opt/photoweb/application.properties` | `provision.sh` | Spring config — datasource, session cookies |
| `/etc/photoweb/config.properties` | `provision.sh` | the app's own `Configuration` — S3, `SiteBaseURL` |
| `/etc/photoweb/credentials` | `provision.sh` | the AWS key, `root:photoweb` mode 640 |
| `/etc/systemd/system/photoweb.service` | `provision.sh` | the unit |
| `/etc/caddy/Caddyfile` | `provision.sh` | the site: proxying, TLS, compression, blocked bots |
| `/var/lib/caddy` | Caddy | certificates and the ACME account |
| `/var/log/caddy/access.log` | Caddy | the access log, rolled at 20MB |
| `/etc/cron.d/photoweb` | `provision.sh` | the daily restart |
| `/etc/apt/apt.conf.d/52photoweb` | `provision.sh` | what updates itself, and when to reboot |
| `/etc/systemd/system/apt-daily-upgrade.timer.d/photoweb.conf` | `provision.sh` | when the updates run |
| `/home/ubuntu/restore.sh` | `provision.sh` | what a publish runs; see PUBLISHING.md |

Two files that are *not* copies of anything on the laptop, deliberately:

`/etc/photoweb/config.properties` is generated, not copied from `src/config.properties`. The laptop's
paths point at an external drive, and its face and import keys are admin-only. It also must **not**
contain `photoweb.image.source` — that is a Spring property read from `application.properties`, while
this file is read by the app's own `Configuration` class, and putting it here does nothing except
earn a warning at startup.

`/opt/photoweb/application.properties` is why the Spring `prod` profile is not active on the server.
Spring Boot reads `./application.properties` from the working directory, which the unit sets to
`/opt/photoweb`, so this file is the whole of the app's Spring configuration and
`application-prod.properties` inside the jar is never read. That is also why the unit passes
`--photoweb.image.source=s3` on the command line rather than relying on the profile.

Argument order in `ExecStart` is not interchangeable: `-DconfigPath` and
`-Daws.sharedCredentialsFile` go **before** `-jar` because they are JVM system properties, and
`--photoweb.image.source` goes **after** the jar because it is a Spring application argument.

## Verifying

```bash
ssh -i "$SSH_KEY" ubuntu@jeckels.com 'systemctl status photoweb --no-pager'
ssh -i "$SSH_KEY" ubuntu@jeckels.com 'sudo journalctl -u photoweb -n 100 --no-pager'
```

Startup should log:

```
[ImageController] ... photoweb.image.source=s3 - serving images by presigned redirect to S3
```

and on the first image request:

```
[S3ImagePresigner] ... enabled (auth=profile 'photoweb', region=us-west-2)
```

`disabled` there means `config.properties` isn't being found. A 500 naming `S3Profile` means the
credentials file or the profile name is wrong.

```bash
curl -i  http://localhost:8080/img/r/34473-1400x933.jpg    # on the box: expect 302
curl -iL https://jeckels.com/img/r/34473-1400x933.jpg      # expect 302 then 200
```

A failed static initialiser poisons the class for the life of the JVM, so later requests report
`NoClassDefFoundError` with no cause. **Only the first occurrence after a restart names the real
problem.**

`provision.sh` removes the snap-packaged `aws` CLI along with snapd, and it could not run as the
service account anyway ("home directories outside of /home needs configuration"). If you want CLI
checks on the box, install AWS's own build:

```bash
curl "https://awscli.amazonaws.com/awscli-exe-linux-x86_64.zip" -o awscliv2.zip
unzip awscliv2.zip && sudo ./aws/install
```
