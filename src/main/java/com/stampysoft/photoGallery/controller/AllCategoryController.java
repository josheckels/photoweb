package com.stampysoft.photoGallery.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.stampysoft.photoGallery.Category;
import com.stampysoft.photoGallery.PhotoOperations;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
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
     * Serialized with the controller's shared {@code objectMapper}: building a new mapper per request threw away
     * Jackson's serializer cache and redid the reflection every time.
     */
    @GetMapping(produces = {MediaType.APPLICATION_JSON_VALUE}, value = {"/api/categories"})
    public ResponseEntity<?> getCategories(
            HttpServletRequest request,
            HttpServletResponse res) throws JsonProcessingException {

        List<Category> categories = photoOperations.getAllCategoriesAndDefaultPhotos(visibility(request, res, photoOperations));
        Map<Integer, Map<String, Object>> categoryMap = new HashMap<>();
        for (Category c : categories)
        {
            categoryMap.put(c.getCategoryId(), c.toSummaryMap());
        }

        return ResponseEntity.ok(objectMapper.writeValueAsString(categoryMap));
    }
}
