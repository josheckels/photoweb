# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Build and Run

```bash
# Build
mvn package

# Run (dev, uses application.properties)
mvn spring-boot:run

# Run with prod profile
mvn spring-boot:run -Dspring-boot.run.profiles=prod

# Run with admin Swing UI enabled
mvn spring-boot:run -Dspring-boot.run.arguments="--photoweb.admin.enabled=true"
```

The main class is `com.stampysoft.photoGallery.admin.PhotoGalleryApp`. There are no automated tests.

## Architecture Overview

This is a Spring Boot 3.4.4 photo gallery application with two distinct subsystems:

### Web Server (REST API + SPA)
- REST controllers in `com.stampysoft.photoGallery.controller` serve JSON at `/api/*`
- `SpaController` forwards client-side routes (`/`, `/category/**`, `/categories`, `/photo`) to `index.html`
- The frontend is a **pre-built React SPA** in `src/main/resources/static/assets/` — the frontend source is not in this repo
- `AbstractController` builds a `Visibility` per request from the HTTP session — it is never settable from a
  request parameter. See `PRIVACY.md`.

### Admin Swing UI (optional)
- Enabled at runtime via `--photoweb.admin.enabled=true`
- `AdminFrame` is a `JFrame` Spring component (`@ConditionalOnProperty`) — the singleton Swing entry point
- `AdminModel` is a static singleton event bus (listeners for category/photo/photographer changes)
- The Swing UI allows browsing, editing, and adding photos; on import, images are resized locally and uploaded to S3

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
- Hiding is at the API only. Resized filenames are deterministic and the buckets are public, so a hidden photo is
  unlisted, not unreachable.

## Configuration

| File | Purpose |
|---|---|
| `src/main/resources/application.properties` | Dev defaults (local PostgreSQL at `jdbc:postgresql://localhost/photo_gallery`) |
| `src/main/resources/application-prod.properties` | Production overrides |
| `src/config.properties` | Legacy config: `PhotosDirectory`, `ResizedDirectory`, `PhotosURL`, `ResizedURL`, S3 settings (`S3Region`, `S3OriginalsBucket`, `S3ResizedBucket`, `S3KeyPrefix`), face tagging (`PeopleCategoryId`, `FaceModelsDirectory`, `PeopleExclusions`), `SiteBaseURL` |
| `src/main/resources/sql/*.sql` | Hand-run DDL and diagnostic queries (there are no migrations) |

S3 uploads are disabled automatically if S3 config keys are missing from `src/config.properties`.

## JSON Serialization

`Photo` and `Category` use `@JsonFilter` (`photoFilter` / `categoryFilter`) with explicit `@JsonGetter`/`@JsonSerialize` annotations — **only annotated getters are serialized**. Each controller instantiates its own `ObjectMapper` with a `SimpleFilterProvider` to customize which fields are included per endpoint.

`/api/categories` is the exception: it serializes `Category.toSummaryMap()`, not entities, and a cover photo goes out
as `Photo.toCoverMap()` — an id and the one resolution the SPA draws at 750px — rather than the whole photo. The
SPA fetches it on every page load, so its size is the site's main cost under crawler traffic (880KB → 266KB). If
the SPA ever draws covers at another size, change `Category.COVER_MAX_DIMENSION` with it.