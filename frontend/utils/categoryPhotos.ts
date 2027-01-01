import { apiFetch } from "@/utils/urlHelpers";
import { Photo } from "@/utils/Types";

// The photos of recently viewed categories, shared by the category grid and the photo viewer so that
// stepping through a category doesn't ask the server for it again at every photo. A category's photos are
// the same objects /api/photo/{id} returns, so a cached category also answers for each of its photos.
//
// In memory only: what a visitor may see depends on their pw_unlock cookie, and following an /unlock link
// reloads the page, which empties this. The lifetime bounds how long an open tab can miss a change.
const CACHE_LIFETIME_MS = 5 * 60 * 1000;

interface Entry {
  promise: Promise<Photo[]>;
  photos?: Photo[];
  expires: number;
}

const cache = new Map<number, Entry>();

function getEntry(categoryId: number): Entry | undefined {
  const entry = cache.get(categoryId);
  if (entry && entry.expires <= Date.now()) {
    cache.delete(categoryId);
    return undefined;
  }
  return entry;
}

/** The category's photos if they're already here, for rendering without a loading state. */
export function getCachedCategoryPhotos(categoryId: number | null): Photo[] | undefined {
  return categoryId ? getEntry(categoryId)?.photos : undefined;
}

/** The category's photos, joining a request already in flight. A failure isn't cached. */
export function loadCategoryPhotos(categoryId: number): Promise<Photo[]> {
  const existing = getEntry(categoryId);
  if (existing) return existing.promise;

  const promise = (async () => {
    const response = await apiFetch(`/category/${categoryId}`);
    if (!response.ok) {
      throw new Error(response.status === 404 ? "Category not found" : "Failed to fetch category");
    }
    const data = await response.json();
    return (data.photos ?? []) as Photo[];
  })();

  const entry: Entry = { promise, expires: Date.now() + CACHE_LIFETIME_MS };
  cache.set(categoryId, entry);
  promise.then(
    (photos) => { entry.photos = photos },
    () => { if (cache.get(categoryId) === entry) cache.delete(categoryId) },
  );
  return promise;
}
