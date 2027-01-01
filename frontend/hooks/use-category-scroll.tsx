import { useCallback, useLayoutEffect } from "react"
import type { MouseEvent } from "react"
import { NavigationType, useLocation, useNavigationType } from "react-router-dom"

// Where each category was scrolled to when a photo was opened from it. An entry lasts until the category is next shown.
const positions = new Map<number, number>()

/** Navigation state for a link that goes back to a category, as opposed to one that opens it afresh at the top. */
export const RETURN_TO_CATEGORY = { returnToCategory: true }

/**
 * Puts a category back where it was after viewing a photo, whether by the viewer's own button or the browser's.
 * The browser can't do the first itself, because that button adds a history entry instead of going back.
 *
 * @param ready - whether the page has its full height yet; scrolling any sooner would stop short
 * @returns a click handler for the links to the category's photos, which records the position
 */
export function useCategoryScroll(categoryId: number | null, ready: boolean) {
  const { state } = useLocation()
  const returning = useNavigationType() === NavigationType.Pop || Boolean(state?.returnToCategory)

  // A layout effect, so that the top of the page is never painted first
  useLayoutEffect(() => {
    if (!categoryId || !ready) return
    const position = positions.get(categoryId)
    positions.delete(categoryId)
    if (returning && position !== undefined) window.scrollTo(0, position)
  }, [categoryId, ready, returning])

  return useCallback((event: MouseEvent) => {
    // These open the photo in another tab or window, leaving this page where it is
    if (event.metaKey || event.ctrlKey || event.shiftKey) return
    if (categoryId) positions.set(categoryId, window.scrollY)
  }, [categoryId])
}
