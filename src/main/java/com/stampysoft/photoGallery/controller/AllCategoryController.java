package com.stampysoft.photoGallery.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.stampysoft.photoGallery.Category;
import com.stampysoft.photoGallery.PhotoOperations;
import com.stampysoft.photoGallery.config.DatabaseChangeTracker;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.DigestUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RestController
public class AllCategoryController extends AbstractController {

    @Autowired
    private PhotoOperations photoOperations;

    /**
     * Every category the visitor may see, keyed by id. The SPA fetches this on every page load to build its tree,
     * which makes it the most requested API call by far, and the one a crawler rendering the site pays for on
     * every page. Each category goes out as {@link Category#toSummaryMap()} rather than as the entity, so the
     * cover photo is an id and one image instead of the whole photo.
     * <p>
     * An anonymous visitor's answer is the same for all of them, so it is kept as bytes and rebuilt only when
     * something has been written or {@link #CACHE_TTL_MILLIS} has passed. Anyone holding a token is answered from
     * the database every time, which is what keeps revoking a link immediate. The ETag saves a returning browser
     * the download; {@code no-cache} makes it ask each time, so unlocking something shows up at once.
     * <p>
     * Serialized with the controller's shared {@code objectMapper}: building a new mapper per request threw away
     * Jackson's serializer cache and redid the reflection every time.
     */
    @GetMapping(produces = {MediaType.APPLICATION_JSON_VALUE}, value = {"/api/categories"})
    public ResponseEntity<?> getCategories(
            HttpServletRequest request,
            HttpServletResponse res) throws JsonProcessingException {

        Listing listing = ShareTokenCookie.read(request).isEmpty()
                ? anonymousListing(request, res)
                : buildListing(request, res);
        return ResponseEntity.ok()
                .eTag(listing.etag())
                .cacheControl(CacheControl.noCache().cachePrivate())
                .body(listing.json());
    }

    /**
     * The write count is what normally invalidates this. The time limit covers what it can't see: a change made
     * outside the application, and a listing built between a statement running and its transaction committing.
     */
    private static final long CACHE_TTL_MILLIS = 60 * 1000L;

    private record Listing(byte[] json, String etag, long writeCount, long builtAt) {}

    private Listing _anonymousListing;

    /** Synchronized so that a burst of visitors arriving at an expired copy builds one replacement, not one each. */
    private synchronized Listing anonymousListing(HttpServletRequest request, HttpServletResponse res)
            throws JsonProcessingException
    {
        Listing cached = _anonymousListing;
        if (cached == null || cached.writeCount() != DatabaseChangeTracker.currentWriteCount()
                || System.currentTimeMillis() - cached.builtAt() >= CACHE_TTL_MILLIS)
        {
            cached = buildListing(request, res);
            _anonymousListing = cached;
        }
        return cached;
    }

    private Listing buildListing(HttpServletRequest request, HttpServletResponse res) throws JsonProcessingException
    {
        // Read before the query, so a write that lands during it makes this copy stale rather than current.
        long writeCount = DatabaseChangeTracker.currentWriteCount();
        List<Category> categories = photoOperations.getAllCategoriesAndDefaultPhotos(visibility(request, res, photoOperations));
        Map<Integer, Map<String, Object>> categoryMap = new HashMap<>();
        for (Category c : categories)
        {
            categoryMap.put(c.getCategoryId(), c.toSummaryMap());
        }

        byte[] json = objectMapper.writeValueAsBytes(categoryMap);
        return new Listing(json, '"' + DigestUtils.md5DigestAsHex(json) + '"', writeCount, System.currentTimeMillis());
    }
}
