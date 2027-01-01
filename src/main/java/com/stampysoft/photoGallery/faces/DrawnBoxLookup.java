package com.stampysoft.photoGallery.faces;

import com.stampysoft.photoGallery.Category;
import com.stampysoft.photoGallery.Photo;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Works out what's in a box somebody has drawn on a photo, and who it might be. Reads only, so that nothing is
 * written until a name has been chosen. Slow enough to belong off the Swing thread.
 */
public class DrawnBoxLookup
{
    /**
     * @param existing  the face already recorded in that spot, in which case the rest doesn't matter; or null
     * @param face      the face found in the box, or null if there wasn't one
     * @param people    everyone, likeliest first
     * @param bestMatch who the face matches well enough to suggest, or null
     */
    public record Result(PhotoFace existing, FaceEncoder.DetectedFace face, List<Category> people, Category bestMatch,
                         float bestScore)
    {
    }

    private final FaceOperations _faceOperations;
    private final PeopleService _peopleService;

    public DrawnBoxLookup(FaceOperations faceOperations, PeopleService peopleService)
    {
        _faceOperations = faceOperations;
        _peopleService = peopleService;
    }

    public Result look(Photo photo, float x, float y, float w, float h)
    {
        List<PhotoFace> photoFaces = _faceOperations.getFacesForPhoto(photo.getPhotoId());
        PhotoFace existing = findExisting(photoFaces, x, y, w, h);
        FaceEncoder.DetectedFace face = null;
        if (existing == null)
        {
            face = detect(photo, x, y, w, h);
            if (face != null)
            {
                // The drawn box may have been too loose to overlap a face that's already known
                existing = findExisting(photoFaces, face.x(), face.y(), face.w(), face.h());
            }
        }
        if (existing != null)
        {
            return new Result(existing, null, List.of(), null, 0);
        }

        List<Category> people = _peopleService.getAllPeople();
        Set<Integer> personIds = new HashSet<>();
        for (Category person : people)
        {
            personIds.add(person.getCategoryId());
        }
        Set<Integer> alreadyBoxed = new HashSet<>();
        for (PhotoFace other : photoFaces)
        {
            if (other.isConfirmed() && other.getPersonCategory() != null)
            {
                alreadyBoxed.add(other.getPersonCategory().getCategoryId());
            }
        }
        Set<Integer> tagged = _faceOperations.getTaggedPeopleByPhoto(List.of(photo.getPhotoId()), personIds)
                .getOrDefault(photo.getPhotoId(), Set.of());

        Integer bestId = null;
        float bestScore = 0;
        List<Integer> similar = new ArrayList<>();
        if (face != null)
        {
            Map<Integer, Float> scores = _faceOperations.scoreAgainstNeighbours(face.embedding());
            scores.keySet().retainAll(personIds);
            scores.keySet().removeAll(alreadyBoxed);
            scores.values().removeIf(score -> score < FaceMatcher.TAGGED_THRESHOLD);
            similar.addAll(scores.keySet());
            similar.sort(Comparator.comparing(scores::get).reversed());
            for (Integer personId : similar)
            {
                if (tagged.contains(personId) || scores.get(personId) >= FaceMatcher.UNTAGGED_THRESHOLD)
                {
                    bestId = personId;
                    bestScore = scores.get(personId);
                    break;
                }
            }
        }

        // Somebody tagged here with no face yet is the likeliest answer of all when there's no face to go by
        List<Integer> likely = new ArrayList<>();
        if (bestId != null)
        {
            likely.add(bestId);
        }
        likely.addAll(tagged);
        likely.addAll(similar);
        likely.addAll(_faceOperations.getPeopleTaggedNearby(photo.getPhotoId(), personIds));
        List<Category> ordered = order(people, likely, alreadyBoxed);
        return new Result(null, face, ordered, bestId == null ? null : ordered.get(0), bestScore);
    }

    private static PhotoFace findExisting(List<PhotoFace> faces, float x, float y, float w, float h)
    {
        for (PhotoFace face : faces)
        {
            if (FaceOperations.isSameRegion(face, x, y, w, h))
            {
                return face;
            }
        }
        return null;
    }

    /** The likely people in the order given, then everyone else by name, with those already boxed here at the end. */
    private static List<Category> order(List<Category> people, Collection<Integer> likely, Set<Integer> alreadyBoxed)
    {
        Set<Category> result = new LinkedHashSet<>();
        for (Integer personId : likely)
        {
            for (Category person : people)
            {
                if (person.getCategoryId().equals(personId) && !alreadyBoxed.contains(personId))
                {
                    result.add(person);
                }
            }
        }
        for (Category person : people)
        {
            if (!alreadyBoxed.contains(person.getCategoryId()))
            {
                result.add(person);
            }
        }
        result.addAll(people);
        return new ArrayList<>(result);
    }

    /**
     * Looks in the original, which has detail the scan's 1400px copy doesn't. A failure counts as no face, since the
     * box is still worth recording and naming by hand.
     */
    private static FaceEncoder.DetectedFace detect(Photo photo, float x, float y, float w, float h)
    {
        if (!FaceEncoder.isConfigured())
        {
            return null;
        }
        File file = FaceImages.getOriginalFile(photo);
        if (file == null || !file.isFile())
        {
            file = FaceImages.getDetectionFile(photo);
        }
        if (file == null || !file.isFile())
        {
            return null;
        }
        try (FaceEncoder encoder = new FaceEncoder())
        {
            return encoder.encodeRegion(file, x, y, w, h);
        }
        catch (RuntimeException | LinkageError e)
        {
            System.err.println("Couldn't look for a face in " + photo.getFilename() + ": " + e);
            return null;
        }
    }
}
