// Filled in by vite.config.mts when the bundle is built, so it describes the code the browser is running
declare const __BUILD_INFO__: { commit: string; time: string } | null;

/** Which frontend build this is, e.g. "Build f618ae5+ · Jan 1, 2027, 1:50 PM". The + means uncommitted changes. */
export const BUILD_LABEL = __BUILD_INFO__
  ? `Build ${__BUILD_INFO__.commit} · ${new Date(__BUILD_INFO__.time).toLocaleString(undefined, { dateStyle: "medium", timeStyle: "short" })}`
  : "Development (live)";
