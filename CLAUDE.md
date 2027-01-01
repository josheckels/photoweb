# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Build and Run

```bash
# Build, frontend included
mvn package

# Build only the Java. After a clean, the result has no website in it, so never deploy one
mvn package -DskipFrontend

# Run (dev, uses application.properties)
mvn spring-boot:run

# Run with prod profile
mvn spring-boot:run -Dspring-boot.run.profiles=prod

# Run with admin Swing UI enabled
mvn spring-boot:run -Dspring-boot.run.arguments="--photoweb.admin.enabled=true"
```

The main class is `com.stampysoft.photoGallery.admin.PhotoGalleryApp`. There are no automated tests.

For frontend work, run the server and then `npm run dev` in `frontend/` (after `npm ci`, the first time), which serves
the SPA on port 3000 with live reload and forwards the server's paths to 8080. **A new server endpoint outside `/api` and
`/img` must be added to `SERVER_PATHS` in `frontend/vite.config.mts`**, or development serves the SPA in its place. Stop
Vite before running a full `mvn package`, which reinstalls `node_modules`.

Shared IntelliJ run configurations are in `.run/`: *Dev (server + Vite)* for everyday work, its two halves, and *Build
jar*. That folder is in git and the repo is public, so never put credentials in one.

## Architecture Overview

This is a Spring Boot 4.2.1 photo gallery application with two distinct subsystems:

### Web Server (REST API + SPA)
- REST controllers in `com.stampysoft.photoGallery.controller` serve JSON at `/api/*`
- `SpaController` forwards client-side routes (`/`, `/category/**`, `/categories`, `/photo`) to `index.html`
- The frontend is a React SPA in `frontend/` (Vite, TypeScript). `frontend-maven-plugin` builds it into
  `target/classes/static` during `generate-resources`, with a Node that Maven downloads. The built files aren't committed
- **Vite empties `target/classes/static` on every build**, so static files such as `robots.txt` belong in
  `frontend/public`, never `src/main/resources/static`
- **IntelliJ's own build doesn't run Maven plugins.** After *Rebuild Project*, port 8080 serves no SPA until Maven's
  `generate-resources` has run
- `AbstractController` builds a `Visibility` per request from the HTTP session — it is never settable from a
  request parameter. See `PRIVACY.md`.

### Admin Swing UI (optional)
- Enabled at runtime via `--photoweb.admin.enabled=true`
- `AdminFrame` is a `JFrame` Spring component (`@ConditionalOnProperty`) — the singleton Swing entry point
- `AdminModel` is a static singleton event bus (listeners for category/photo/photographer changes)
- The Swing UI allows browsing, editing, and adding photos; on import, images are resized locally and uploaded to S3
- **Tools > Fix Category Covers…** (`CategoryCoverDialog`) lists the public categories whose cover anonymous visitors
  can't see and offers their public photos instead. The tree draws the same problem in orange, and no cover at all in
  red. `CategoryTree` watches `DatabaseChangeTracker`'s write count to know when to look again, since tagging an
  opted-out person in a photo is enough to hide a cover
- **The tree holds detached `Category` copies and saves them whole**, so change a cover through
  `AdminModel.setDefaultPhoto`, which updates those copies too; otherwise a later save puts the old cover back

### Data Layer
- Core JPA entities: `Photo`, `Category`, `Photographer`, `Comment`
- `Category` is a tree (self-referential `parentCategory`); photos link to categories via `photo_category_link` join table (many-to-many)
- `PhotoOperations` (`@Repository @Service @Transactional`) is the sole data access object — all DB queries go through it using JPQL via `EntityManager`
- `Category` and `Photo` carry `@BatchSize(size = 100)`, and it matters: `Category.parentCategory` and `defaultPhoto` are
  eager `@ManyToOne`s, so without it loading every category was ~1,450 selects. `PeopleService.getAllPeople()` does
  that load, and the admin calls it on the Swing thread whenever a face is named.
- `SequenceSynchronizer` runs on startup to move PostgreSQL sequences up past the ids in use, after manual imports. It
  never moves one back: a reused photo id would collide with the old photo's year-long cached images

### Face Tagging (`com.stampysoft.photoGallery.faces`)
- Detects faces locally with OpenCV (YuNet + SFace), stores 128-dim embeddings in Postgres via
  pgvector, and proposes matches for human review. See `FACES.md` for the design and setup steps.
- **A person is a `Category` under a People parent** — there is deliberately no `Person` entity.
  `PeopleService` is the entry point; the People root is identified by `PeopleCategoryId` in
  `src/config.properties`, never by matching the description.
- `FaceOperations` is the data access object (mirrors `PhotoOperations`). Similarity searches are
  native SQL using pgvector's `<=>`; `hibernate-vector` only maps the `embedding` column. **Any filtered
  `ORDER BY embedding <=> … LIMIT` silently returns too few rows** unless `useIterativeIndexScan()` is called
  first, because HNSW filters after picking ~40 neighbours. Scoring against people avoids the index entirely.
- `FaceMatcher` implements seeding, propagation and clustering. **Nothing auto-confirms** —
  everything it writes is `confirmed = false` until a human accepts it in the People tab
  (`PeoplePanel`, the third tab of `PhotoAdminScreen`'s `_categoryTabbedPane`) or on the photo
  preview's face overlay, where *Accept N face matches* takes a photo's worth at a time via
  `PeopleService.assignProposedFaces()`. The overlay works from the keyboard as well as the mouse:
  **F2** moves onto the preview, the arrow keys step between faces, **Enter** opens the same menu
  as a right-click and **Escape** goes back. Holding **Option** over the preview shows a loupe cut from the
  full-size original (loaded lazily, one photo at a time, falling back to the resized copy); the scroll wheel sets
  its magnification. Right-click → *Copy Image* copies the resized copy, without face outlines. **Don't use
  `DataFlavor.imageFlavor` for it**: on macOS the JDK writes TIFF bytes under the pasteboard's PNG type, which
  Google Docs and browsers reject. `PngSelection` puts real PNG bytes on the native `PNG` type instead.
- **Dragging a box on the preview tags somebody detection missed** (right-click → *Tag person here…* does the same).
  `DrawnBoxLookup` looks again inside it, in the original, and nothing is saved until a name is chosen. Only a face
  that scores as high as a scan requires keeps its embedding; an unclear face or none is stored with **a null
  `photo_face.embedding`**, which is what keeps the back of a head out of matching. So any new query comparing
  embeddings needs `embedding IS NOT NULL` — nulls sort first under `ORDER BY similarity DESC`. These draw dashed,
  are deleted rather than ignored, and survive even a full re-scan.
- The admin scan ends with `FaceProposalReviewDialog` instead of a "found N new photos" message: a
  flat checklist of the *people* the import proposed, with their match counts. It never accepts —
  unchecking somebody throws away their whole batch, which is the judgement an import can
  make without looking at photos, and whoever is left is then rematched against the import's unmatched
  faces at a lower bar (`FaceMatcher.rematchAttendees`). Import matching favours recent faces and skips
  ambiguous ones, so it's only right for new photos; the full pass does neither. Accepting stays with the
  per-photo overlay.
- **Tags are only ever added, never removed.** A photo tagged with someone whose face wasn't
  detected is a detection miss, not a wrong tag; that shows up as the "Tagged, no face" column.
- **`photo_face.ignored` means "nobody at all"** — a poster, a stranger in the background, a bad
  detection. Distinct from a rejection, which is only about one person: an ignored face is out of
  seeding, propagation, clustering and the unmatched pool entirely, and survives a re-scan. It
  still draws on the photo overlay in grey so it can be taken back.
- Schema is created by hand: run `src/main/resources/sql/faces-schema.sql`. All face config is
  optional, and the People tab reports what's missing rather than failing.
- `FaceEncoder` wraps the OpenCV models and is admin-only in practice; the models aren't
  thread-safe, so each worker thread constructs its own, and `Mat`s are closed explicitly because
  they're native memory.

### Photo Storage & Resizing
- `ResolutionUtil` reads `PhotosDirectory` and `ResizedDirectory` from `src/config.properties`
- `Photo.ensureAllResized()` generates multiple JPEG sizes (70px, 210px, 420px, 700px, 900px, 1100px, 1400px, 2100px) on demand
- `S3Uploader` uploads originals and resized images to S3 buckets in a background thread (configured in `src/config.properties`)
- **`S3Uploader` sets `Cache-Control` at upload, and it is load-bearing.** Without it browsers fall back to
  heuristic freshness and revalidate every thumbnail against S3 about daily; Safari can lose an image on that
  revalidation and render a broken placeholder that sticks for days. Resized objects get a year and `immutable`
  because their keys are content-addressed by id and size; **originals get a day and no `immutable`**, because
  `PhotoAdderThread` overwrites them in place so a corrected re-export wins. The header lives with the object, so
  anything uploaded before this needs the backfill in `PROXY.md`.
- `PhotoDeleter` is the one way photos are deleted (right-click in the admin photo list, or the Delete button). It
  goes database first, then local files, then S3, because an orphaned file is only clutter while an orphaned row is a
  broken photo. Note that `category.default_photo_id` has no cascade rule, so `PhotoOperations.deletePhotos()` clears
  it first; and the scan re-imports from `ExportedPhotosDirectory`, so the dialog offers to delete the source too.

### Publishing to Production (`DatabasePublisher`, `QuitHandler`, `DatabaseChangeTracker`)
- The local database is copied over the production one by `bin/publish-db.sh` — dump, verify, scp, `restore.sh`.
  The work lives in the script, not in Java, so the admin UI and a terminal run the same thing. See `PUBLISHING.md`.
- Offered from **Tools > Publish Database to Production…** and again when quitting. All publish config is optional;
  without `PublishHost`/`PublishKeyFile` the menu item is disabled with the reason as its tooltip.
- **`DatabaseChangeTracker` counts mutating statements, as a Hibernate `StatementInspector`** — not by hooking the
  places that write. Writes come from the admin UI, the face tools, scans, public comments and
  `Photo.ensureAllResized` on the read path; missing one means quitting with no prompt and leaving production
  stale. A publish records the write count from when the *dump* was taken, not when the restore finished.
- **The inspector is registered in `HibernateConfig`, not via `HibernatePropertiesCustomizer`.** `HibernateConfig`
  declares its own `LocalContainerEntityManagerFactoryBean`, so Spring Boot's JPA auto-configuration backs off and
  takes every customizer bean with it — registering it that way is silently ignored. Anything else that needs to
  configure Hibernate has the same problem. `DatabaseChangeTracker.verifyInstalled()` logs an error at startup if
  the inspector isn't installed, since the failure otherwise looks identical to "nothing has changed".
- **Quitting waits for the S3 queue first.** `S3Uploader`'s executor is a daemon thread, so anything queued at exit
  is dropped — publishing then would put rows on the live site for photos whose JPEGs never left the laptop.
  `S3Uploader.awaitIdle()` is what both the quit path and the publish wait on.
- `QuitHandler` catches ⌘Q via `Desktop.setQuitHandler` as well as the window close button; on macOS the
  application menu exits without ever sending `windowClosing`.
- `AdminStatusBar` is the strip along the bottom: S3 progress, publish stage, and whether there are unpublished
  changes. `AdminStatusBar.getStatusBar()` is null when the admin UI hasn't been built.

### Building the Server (`bin/server/`)
- The production box is built by three scripts, not by pasting from a text file. `create-instance.sh`
  (Lightsail instance, static IP, firewall, DNS), `setup-server.sh` (laptop-side driver), and
  `provision.sh` (runs on the server as root and does everything else). All read `bin/server/server.env`,
  which is gitignored because the database password is in it. See `SERVER.md`.
- **`provision.sh` is idempotent and re-running it is the intended way to change the server.** Every
  managed file is compared before being written, so a run after editing `server.env` changes only what
  the edit changed.
- **It deliberately does not start the app.** `ddl-auto=validate` with no migrations means the schema
  arrives inside the published dump, so a freshly provisioned box has an empty database the app cannot
  start against. `restore.sh` starts it, once there is a schema. A green `provision.sh` does not mean
  the site is up.
- **`bin/server/` builds a *new* box, not the one currently running.** The service account is now
  `photoweb` under `/opt/photoweb`; the live server still runs as `tomcat` under `/opt/tomcat` and its
  `restore.sh` still says so. Publishing to the live box is unaffected — `publish-db.sh` only calls
  `./restore.sh` and doesn't care what it does. There is no in-place migration; rebuilding is the path.
- **`bin/deploy.sh` is how code gets to that box**: it builds the last commit in a temporary directory, installs it with
  `restore.sh --jar-only`, and puts the previous jar back if the app doesn't answer. `--with-db` publishes the database
  too, `--rollback` goes back by hand. It refuses the old server, whose `restore.sh` would restore a stale database.
- **The server updates itself daily**, Caddy and Postgres included, and reboots at `REBOOT_TIME` when it has to. The
  libraries in the jar are the exception: those need a deploy. See *Keeping it patched* in `SERVER.md`.
- **The app connects to Postgres as `photoweb`, not a superuser.** It reaches the tables through membership of
  `labkey`, the role that owns everything in the dump, so a table owned by any other role is unreadable in production.
- `restore.sh` is **generated by `provision.sh`**, so that is where to edit it. It takes `--jar-only`
  for a code deploy that leaves the data alone.
- The server's Spring config is `/opt/photoweb/application.properties`, picked up from the unit's
  working directory — so the `prod` profile is **not** active and `application-prod.properties` in the
  jar is never read. `/etc/photoweb/config.properties` is generated, never copied from
  `src/config.properties`.
- `postgresql-N-pgvector` comes from the PGDG apt repo, which `provision.sh` adds. Without it a publish
  restores everything except `photo_face`, `pg_restore` carries on, and the app fails Hibernate
  validation against a schema that looks fine in `psql`.

### Privacy (`Visibility`, `ShareTokens`, `UnlockController`)
- `Visibility` is the whole rule for who may see a photo or category, and there is deliberately only one copy of
  it. Controllers get one per request from `AbstractController.visibility()`; the admin runs as `Visibility.OWNER`.
  See `PRIVACY.md` for the model and the setup steps.
- **Person categories are private**, which is what keeps People tags off the public site. New categories inherit
  the parent's private flag, so anything created under People is private from the start.
- **`category.public_opt_out`** on a person hides every photo tagged with them from anonymous visitors. It hides
  photos, never the category.
- **`category.share_token`** is an event's share link (`/unlock?t=…`). It lifts the opt-out hiding on the photos
  in that category's subtree and no others — never a private photo or category. The exemption is keyed on photo
  id, so an unlocked photo stays visible wherever else it's filed; that's deliberate, and PRIVACY.md says why.
  **`t` may be repeated** (`/unlock?t=x1&t=x2`) to hand somebody several events at once: all the valid tokens
  are stashed, the redirect follows the first token naming a category the visitor can open (else `/`), and
  unrecognised ones are dropped without failing the rest. Select several categories in the admin tree and
  right-click for *Copy combined share link*, which builds one.
- **A token on a person's category is an *unhide link***, not a share link: it lifts the opt-out hiding on that
  person's photos in every event rather than one, for direct family. It's safe because `canSee(Category)` reads
  neither id set, so no token can make a category visible — the holder sees the photos, never the name or the
  tag. `getPhotoIdsInSubtrees` expands a public category to its whole subtree but a **private one to itself
  alone**, which is what bounds it. Being private, it supplies no redirect destination; pair it with an event's
  token. The admin offers it as *Create/Copy unhide link* on person categories.
- **Unlock state is a year-long `pw_unlock` cookie holding the raw tokens** (`ShareTokenCookie`), not the session
  — which is why regenerating a share link revokes at once, in every browser. `visibility()` re-resolves them
  against the database every request, so the cookie is a credential store rather than something the server
  trusts, and it re-issues the cookie whenever a token still resolves so the expiry rolls. `?forget=1` clears it.
  Every request pays the opt-out scan, anonymous visitors included; only token holders pay the lookups on top.
- **The owner's all-access token** is the `owner.token` row in `app_setting`, minted by right-clicking the
  category tree root. No token means nobody can reach private mode; there is no config fallback.
- Entities default to `Visibility.NONE`, which shows nothing. A serialization path that forgets to set a real
  visibility renders empty rather than unfiltered; if JSON comes back suspiciously bare, that's the cause.
- Hiding covers the image bytes too: the S3 buckets are private, and `ImageController` applies `Visibility` to
  `/img/**` before redirecting to a presigned URL. A URL already handed out works for up to 7 days. See `PROXY.md`.

## Configuration

| File | Purpose |
|---|---|
| `src/main/resources/application.properties` | Dev defaults (local PostgreSQL at `jdbc:postgresql://localhost/photo_gallery`) |
| `src/main/resources/application-prod.properties` | Production overrides — **not read on the server**, which has its own `/opt/photoweb/application.properties`. See `SERVER.md`. |
| `src/config.properties` | Legacy config: `PhotosDirectory`, `ResizedDirectory`, `PhotosURL`, `ResizedURL`, S3 settings (`S3Region`, `S3OriginalsBucket`, `S3ResizedBucket`, `S3KeyPrefix`), face tagging (`PeopleCategoryId`, `FaceModelsDirectory`, `PeopleExclusions`), publishing (`PublishHost`, `PublishKeyFile`, and the optional `Publish*` overrides in `PUBLISHING.md`), `SiteBaseURL` |
| `src/main/resources/sql/*.sql` | Hand-run DDL and diagnostic queries (there are no migrations). `createTables.sql` is the whole schema, for a new database |
| `bin/server/server.env` | Everything the production server build needs. Gitignored; copy from `server.env.example`. See `SERVER.md`. |

S3 uploads are disabled automatically if S3 config keys are missing from `src/config.properties`.

## JSON Serialization

`Photo` and `Category` use `@JsonFilter` (`photoFilter` / `categoryFilter`) with explicit `@JsonGetter`/`@JsonSerialize` annotations — **only annotated getters are serialized**. Each controller instantiates its own `ObjectMapper` with a `SimpleFilterProvider` to customize which fields are included per endpoint.

`/api/categories` is the exception: it serializes `Category.toSummaryMap()`, not entities, and a cover photo goes out
as `Photo.toCoverMap()` — an id and the one resolution the SPA draws at 750px — rather than the whole photo. The
SPA fetches it on every page load, so its size is the site's main cost under crawler traffic (880KB → 266KB). If
the SPA ever draws covers at another size, change `Category.COVER_MAX_DIMENSION` with it.