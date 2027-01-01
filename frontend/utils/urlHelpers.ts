import {Photo} from "@/utils/Types";

// Always the origin the page came from: in development, Vite forwards these to the server (see vite.config.mts).
const BASE_API_URL = "/api";

// Images used to be fetched straight from two public S3 buckets, which meant a photo the API was
// hiding was still reachable by anyone who guessed its filename. They now go through the server,
// which applies the same visibility rule it applies to the JSON. See PROXY.md.
const RESIZED_BASE_URL = "/img/r/";
const FULL_SIZE_BASE_URL = "/img/o/";
const RESIZED_REGEX = /\d+-\d+x\d+.*/;

/**
 * Navigation helper functions for static export compatibility
 * These functions generate URLs with GET parameters instead of path parameters
 */

/**
 * Generate a URL for a photo page
 * @param photoId - The ID of the photo
 * @param categoryId - Category ID for context
 * @returns - URL string with path parameters
 */
export function getPhotoUrl(photoId: number, categoryId?: number | null): string {
  if (categoryId === null || categoryId === undefined) {
    return `/photo/${photoId}`;
  }
  return `/category/${categoryId}/${photoId}`;
}

/**
 * Generate a URL for a category page
 * @param categoryId - The ID of the category
 * @returns - URL string with path parameters
 */
export function getCategoryUrl(categoryId: number | string): string {
  return `/category/${categoryId}`;
}

/**
 * Generate a URL for the multi-category filter results page.
 * @param categoryIds - The IDs of the selected categories
 * @returns - URL string with the selected category ids as a query parameter
 */
export function getFilterUrl(categoryIds: number[]): string {
  return `/filter?cats=${categoryIds.join(",")}`;
}

declare global {
  interface Window {
    /** Requests index.html started before the bundle arrived, by URL. Each is used once. */
    __earlyFetches?: Record<string, Promise<Response>>;
  }
}

/**
 * A helper function to make API requests by adding a URL prefix automatically
 * and optionally accepting the fetch options.
 * @param endpoint - The specific API endpoint (e.g., `/category/123`)
 * @param options - Optional fetch configuration options
 * @returns - Promise resolving to a Response object
 */
export function apiFetch(endpoint: string, options?: RequestInit): Promise<Response> {
  const url = `${BASE_API_URL}${endpoint}`;
  const early = options ? undefined : window.__earlyFetches?.[url];
  if (early) {
    // A response body can only be read once, and a later request wants a current answer anyway
    delete window.__earlyFetches![url];
    return early;
  }
  return fetch(url, {
    ...options,
    credentials: 'include'
  });
}

// An original is named by the photo's own filename, which — unlike a resized filename — doesn't say
// which photo it belongs to. So the id goes in the path, and the server checks the two agree.
export function getOriginalS3ImageUrl(photo: Photo): string {
    return `${FULL_SIZE_BASE_URL}${photo.id}/${photo.filename}`;
}

export function getS3ImageUrl(photo: Photo, maxDimension: number): string {

  let bestResolution = photo.resolutions[0];
  for (const resolution of photo.resolutions) {
    if (resolution.width <= maxDimension && resolution.height <= maxDimension) {
      bestResolution = resolution;
    }
  }

  // A requested size that matches the original dimensions is named after the original file rather
  // than being resized, so it comes from the originals path instead.
  if (RESIZED_REGEX.test(bestResolution.filename)) {
    return `${RESIZED_BASE_URL}${bestResolution.filename}`;
  }
  return `${FULL_SIZE_BASE_URL}${photo.id}/${bestResolution.filename}`;
}


