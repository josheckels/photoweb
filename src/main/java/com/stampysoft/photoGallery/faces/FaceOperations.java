package com.stampysoft.photoGallery.faces;

import com.stampysoft.photoGallery.Category;
import com.stampysoft.photoGallery.Photo;
import com.stampysoft.photoGallery.admin.AdminFrame;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Query;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * All database access for face tagging, following the same shape as {@link com.stampysoft.photoGallery.PhotoOperations}:
 * one transactional service, queries written out by hand against the EntityManager.
 * <p>
 * Similarity searches are native SQL using pgvector's {@code <=>} cosine operator, which depends only on pgvector
 * itself rather than on Hibernate's HQL vector function mapping; hibernate-vector is still what reads and writes the
 * embedding column through {@link PhotoFace}. Scoring a face against people is exact; only the searches for unmatched
 * neighbours go through the HNSW index, and those need {@link #useIterativeIndexScan()}.
 */
@Repository
@Transactional
@Service
public class FaceOperations
{
    /** How many of a person's own best matches get averaged into their score. */
    static final int TOP_MATCHES_PER_PERSON = 3;

    /**
     * The date in a filename, which is the only date a photo has. Newer names have a month, as in
     * {@code France-2026-06-228.jpg}. In older ones like {@code Cambodia2015-064.jpg} what follows the year is the
     * photo's number, so digits only count as a month when another separator comes after them.
     */
    private static final Pattern FILENAME_DATE = Pattern.compile("(?<![0-9])((?:19|20)[0-9]{2})(?:-(0[1-9]|1[0-2])-)?");

    /** Stands in for the month when a filename only has a year. */
    private static final int MID_YEAR = 6;

    /** How many photos either side of one, in import order, count as being taken around the same time. */
    private static final int NEARBY_PHOTOS = 50;

    /** How many neighbours each face considers when clustering the leftovers. */
    private static final int CLUSTER_NEIGHBOUR_LIMIT = 20;

    @PersistenceContext
    private EntityManager entityManager;

    public static FaceOperations getFaceOperations()
    {
        return AdminFrame.getFrame().getFaceOperations();
    }

    private EntityManager getEntityManager()
    {
        return entityManager;
    }

    // ------------------------------------------------------------------------------------------------
    // Phase 3 - backfill
    // ------------------------------------------------------------------------------------------------

    /**
     * The photos that still need scanning: never scanned, and not movies. Private photos are included on purpose -
     * the embeddings stay in local Postgres, and read access is gated by the existing includePrivate flag.
     */
    @Transactional(readOnly = true)
    public List<Integer> getUnscannedPhotoIds()
    {
        Query query = getEntityManager().createQuery(
                "select p.photoId from Photo p where p._faceScannedOn is null and p.movie = false order by p.photoId");
        return castList(query.getResultList());
    }

    @Transactional(readOnly = true)
    public long getScannedPhotoCount()
    {
        Query query = getEntityManager().createQuery(
                "select count(p) from Photo p where p._faceScannedOn is not null");
        return ((Number) query.getSingleResult()).longValue();
    }

    @Transactional(readOnly = true)
    public long getFaceCount()
    {
        return ((Number) getEntityManager().createQuery("select count(f) from PhotoFace f").getSingleResult()).longValue();
    }

    @Transactional(readOnly = true)
    public long getIgnoredFaceCount()
    {
        return ((Number) getEntityManager().createQuery("select count(f) from PhotoFace f where f.ignored = true")
                .getSingleResult()).longValue();
    }

    @Transactional(readOnly = true)
    public List<Photo> getPhotosByIds(Collection<Integer> photoIds)
    {
        if (photoIds.isEmpty())
        {
            return new ArrayList<>();
        }
        Query query = getEntityManager().createQuery("from Photo where photoId in :ids");
        query.setParameter("ids", photoIds);
        return castList(query.getResultList());
    }

    /**
     * Records the faces found in one photo and stamps {@code face_scanned_on}, even when no faces were found.
     * Stamping regardless is what makes the backfill resumable after a crash: an unstamped photo is one that was
     * never looked at, not one that turned out to be a landscape.
     * <p>
     * Existing unconfirmed faces for the photo are replaced, so a re-scan is idempotent. Confirmed and ignored faces
     * are left alone, because a human decision outranks anything detection has to say.
     */
    @Transactional
    public void saveScanResult(int photoId, List<FaceEncoder.DetectedFace> detectedFaces)
    {
        Photo photo = getEntityManager().find(Photo.class, photoId);
        if (photo == null)
        {
            return;
        }

        List<PhotoFace> decidedFaces = castList(getEntityManager()
                .createQuery("select f from PhotoFace f where f.photo.photoId = :photoId and (f.confirmed = true or f.ignored = true)")
                .setParameter("photoId", photoId)
                .getResultList());

        getEntityManager().createQuery("delete from PhotoFace f where f.photo.photoId = :photoId and f.confirmed = false and f.ignored = false")
                .setParameter("photoId", photoId)
                .executeUpdate();

        for (FaceEncoder.DetectedFace detected : detectedFaces)
        {
            // A confirmed or ignored face is a human decision, so a re-scan re-detecting the same region leaves it
            // alone instead of producing a duplicate that needs deciding all over again.
            if (overlapsDecidedFace(decidedFaces, detected))
            {
                continue;
            }
            PhotoFace face = new PhotoFace();
            face.setPhoto(photo);
            face.setX(detected.x());
            face.setY(detected.y());
            face.setW(detected.w());
            face.setH(detected.h());
            face.setDetectScore(detected.detectScore());
            face.setEmbedding(detected.embedding());
            face.setModelVersion(FaceEncoder.MODEL_VERSION);
            getEntityManager().persist(face);
        }

        photo.setFaceScannedOn(new Date());
    }

    /** True if the detection covers essentially the same region as a face a human has already confirmed or ignored. */
    private static boolean overlapsDecidedFace(List<PhotoFace> decidedFaces, FaceEncoder.DetectedFace detected)
    {
        for (PhotoFace existing : decidedFaces)
        {
            if (isSameRegion(existing, detected.x(), detected.y(), detected.w(), detected.h()))
            {
                return true;
            }
        }
        return false;
    }

    /** Whether a normalized box covers essentially the same part of the photo as this face. */
    static boolean isSameRegion(PhotoFace existing, float x, float y, float w, float h)
    {
        float overlapWidth = Math.min(existing.getX() + existing.getW(), x + w) - Math.max(existing.getX(), x);
        float overlapHeight = Math.min(existing.getY() + existing.getH(), y + h) - Math.max(existing.getY(), y);
        if (overlapWidth <= 0 || overlapHeight <= 0)
        {
            return false;
        }
        float intersection = overlapWidth * overlapHeight;
        float union = existing.getW() * existing.getH() + w * h - intersection;
        return union > 0 && intersection / union >= 0.5f;
    }

    /**
     * Records a whole batch of scan results in one transaction, which is what makes the backfill both fast and
     * resumable: a crash costs at most the batch in flight, and every photo in a committed batch is stamped.
     */
    @Transactional
    public void saveScanResults(Map<Integer, List<FaceEncoder.DetectedFace>> facesByPhotoId)
    {
        for (Map.Entry<Integer, List<FaceEncoder.DetectedFace>> entry : facesByPhotoId.entrySet())
        {
            saveScanResult(entry.getKey(), entry.getValue());
        }
    }

    /**
     * Clears the scan stamp and every undecided face, so that the backfill will revisit these photos.
     *
     * Boxes without an embedding are always kept: they were drawn by hand where detection found nothing usable, so
     * re-detecting can't bring them back, and there's no embedding for a model swap to invalidate.
     *
     * @param keepConfirmed keeps the faces a human has ruled on - confirmed and ignored alike - and re-detects the rest
     */
    @Transactional
    public int resetScan(boolean keepConfirmed)
    {
        if (!keepConfirmed)
        {
            getEntityManager().createQuery("delete from FacePersonRejection").executeUpdate();
            getEntityManager().createQuery("delete from PhotoFace f where f.embedding is not null").executeUpdate();
        }
        else
        {
            getEntityManager().createQuery("delete from PhotoFace f where f.confirmed = false and f.ignored = false")
                    .executeUpdate();
        }
        return getEntityManager().createQuery("update Photo p set p._faceScannedOn = null").executeUpdate();
    }

    // ------------------------------------------------------------------------------------------------
    // Phase 4 - seed from solo photos
    // ------------------------------------------------------------------------------------------------

    /**
     * Finds the unambiguous seeds: photos tagged with exactly one person and containing exactly one detected face.
     * One tag plus one face means that face is that person with no inference required.
     * <p>
     * A photo tagged with exactly N people and containing exactly N faces is constrained but the assignment among
     * them isn't, so those are left for propagation.
     *
     * @return face id to person category id
     */
    @Transactional(readOnly = true)
    public Map<Long, Integer> findSoloSeeds(Collection<Integer> personCategoryIds)
    {
        if (personCategoryIds.isEmpty())
        {
            return new LinkedHashMap<>();
        }

        Query query = getEntityManager().createNativeQuery(
                "SELECT f.face_id, solo.category_id " +
                "FROM photo_face f " +
                "JOIN (SELECT photo_id, min(category_id) AS category_id FROM photo_category_link " +
                "      WHERE category_id IN (:personIds) GROUP BY photo_id HAVING count(*) = 1) solo " +
                "  ON solo.photo_id = f.photo_id " +
                // Ignored faces don't count towards "exactly one face" either: a photo of one person standing in
                // front of a poster is still an unambiguous seed once the poster has been ruled out.
                "JOIN (SELECT photo_id FROM photo_face WHERE NOT ignored GROUP BY photo_id HAVING count(*) = 1) single " +
                "  ON single.photo_id = f.photo_id " +
                // A hand-drawn box does count towards "exactly one", since it's somebody else in the photo, but it
                // has nothing to seed with itself
                "WHERE f.person_category_id IS NULL AND NOT f.ignored AND f.embedding IS NOT NULL");
        query.setParameter("personIds", personCategoryIds);

        Map<Long, Integer> result = new LinkedHashMap<>();
        for (Object row : query.getResultList())
        {
            Object[] columns = (Object[]) row;
            result.put(((Number) columns[0]).longValue(), ((Number) columns[1]).intValue());
        }
        return result;
    }

    /** Assigns each face to its person as a confirmed match. Used only for seeds, which need no human review. */
    @Transactional
    public int assignConfirmed(Map<Long, Integer> facesToPeople)
    {
        int count = 0;
        for (Map.Entry<Long, Integer> entry : facesToPeople.entrySet())
        {
            PhotoFace face = getEntityManager().find(PhotoFace.class, entry.getKey());
            Category person = getEntityManager().find(Category.class, entry.getValue());
            if (face == null || person == null)
            {
                continue;
            }
            face.setPersonCategory(person);
            face.setConfirmed(true);
            face.setMatchScore(null);
            face.setClusterId(null);
            count++;
        }
        return count;
    }

    // ------------------------------------------------------------------------------------------------
    // Phase 5 - propagation
    // ------------------------------------------------------------------------------------------------

    /** The ids of every photo that has at least one face nobody has been assigned to yet. */
    @Transactional(readOnly = true)
    public List<Integer> getPhotoIdsWithUnassignedFaces()
    {
        Query query = getEntityManager().createQuery(
                "select distinct f.photo.photoId from PhotoFace f " +
                "where f.personCategory is null and f.ignored = false and f.embedding is not null order by f.photo.photoId");
        return castList(query.getResultList());
    }

    @Transactional(readOnly = true)
    public List<PhotoFace> getFacesForPhotos(Collection<Integer> photoIds)
    {
        if (photoIds.isEmpty())
        {
            return new ArrayList<>();
        }
        // The person is fetched rather than proxied because callers read it after the transaction has closed.
        Query query = getEntityManager().createQuery(
                "select f from PhotoFace f join fetch f.photo left join fetch f.personCategory where f.photo.photoId in :ids");
        query.setParameter("ids", photoIds);
        return castList(query.getResultList());
    }

    @Transactional(readOnly = true)
    public List<PhotoFace> getFacesForPhoto(int photoId)
    {
        Query query = getEntityManager().createQuery(
                "select f from PhotoFace f join fetch f.photo left join fetch f.personCategory " +
                "where f.photo.photoId = :id order by f.faceId");
        query.setParameter("id", photoId);
        return castList(query.getResultList());
    }

    /**
     * The outstanding proposals on these photos: a person is assigned but no human has confirmed it yet.
     * <p>
     * Ordered by person and then by photo, because that's the order a batch of proposals gets reviewed in - the
     * useful judgement about an import is "this person wasn't at this event", which is about one person at a time.
     */
    @Transactional(readOnly = true)
    public List<PhotoFace> getProposedFacesForPhotos(Collection<Integer> photoIds)
    {
        if (photoIds.isEmpty())
        {
            return new ArrayList<>();
        }
        // Both associations are fetched rather than proxied because the review UI reads them after the transaction
        // has closed. The inner join to the person is also what limits this to faces that were actually proposed.
        Query query = getEntityManager().createQuery(
                "select f from PhotoFace f join fetch f.photo join fetch f.personCategory person " +
                "where f.photo.photoId in :ids and f.confirmed = false and f.ignored = false " +
                "order by person.description, f.photo.photoId, f.faceId");
        query.setParameter("ids", photoIds);
        return castList(query.getResultList());
    }

    /**
     * The person categories tagged on each of the given photos. A positive tag is strong evidence the person is
     * present; a missing tag is weak evidence of absence, which is why propagation lowers the bar for tagged
     * candidates rather than excluding untagged ones.
     */
    @Transactional(readOnly = true)
    public Map<Integer, Set<Integer>> getTaggedPeopleByPhoto(Collection<Integer> photoIds, Collection<Integer> personCategoryIds)
    {
        Map<Integer, Set<Integer>> result = new LinkedHashMap<>();
        if (photoIds.isEmpty() || personCategoryIds.isEmpty())
        {
            return result;
        }
        Query query = getEntityManager().createNativeQuery(
                "SELECT photo_id, category_id FROM photo_category_link " +
                "WHERE photo_id IN (:photoIds) AND category_id IN (:personIds)");
        query.setParameter("photoIds", photoIds);
        query.setParameter("personIds", personCategoryIds);
        for (Object row : query.getResultList())
        {
            Object[] columns = (Object[]) row;
            result.computeIfAbsent(((Number) columns[0]).intValue(), k -> new LinkedHashSet<>())
                    .add(((Number) columns[1]).intValue());
        }
        return result;
    }

    /**
     * Scores this face against every person who has confirmed faces, as the mean of the top few cosine similarities
     * against that person's confirmed faces.
     * <p>
     * Deliberately not a single centroid per person: this library spans years, and a child's face at 3 and at 15
     * don't share one. Taking the best few matches lets one person be represented by several ages at once.
     * <p>
     * Also deliberately exact rather than an indexed nearest-neighbour search. The HNSW index applies the WHERE
     * clause <em>after</em> picking its ~40 nearest faces of any kind, so asking it for the nearest confirmed faces
     * typically returned half a dozen, and a person represented by one of them was scored on that one lucky match
     * instead of a mean. Comparing against every confirmed face costs around 10ms.
     */
    @Transactional(readOnly = true)
    public Map<Integer, Float> scoreAgainstEveryone(float[] embedding)
    {
        Map<Integer, Float> result = new LinkedHashMap<>();
        for (Object row : createScoreQuery(embedding, "f.person_category_id IS NOT NULL").getResultList())
        {
            Object[] columns = (Object[]) row;
            result.put(((Number) columns[0]).intValue(), ((Number) columns[1]).floatValue());
        }
        return result;
    }

    /** Scores this face against one specific person, the same way as {@link #scoreAgainstEveryone}. */
    @Transactional(readOnly = true)
    public float scoreAgainstPerson(float[] embedding, int personCategoryId)
    {
        Query query = createScoreQuery(embedding, "f.person_category_id = :personId");
        query.setParameter("personId", personCategoryId);
        List<?> rows = query.getResultList();
        return rows.isEmpty() ? Float.NEGATIVE_INFINITY : ((Number) ((Object[]) rows.get(0))[1]).floatValue();
    }

    /**
     * Ranks within a window instead of using ORDER BY ... LIMIT on the distance, because that form is what invites
     * the planner to use the approximate index.
     */
    private Query createScoreQuery(float[] embedding, String personCondition)
    {
        return getEntityManager().createNativeQuery(
                "SELECT person_category_id, avg(similarity) FROM (" +
                "   SELECT person_category_id, similarity, " +
                "          row_number() OVER (PARTITION BY person_category_id ORDER BY similarity DESC) AS match_rank " +
                "   FROM (SELECT f.person_category_id, 1 - (f.embedding <=> " + toVectorLiteral(embedding) + ") AS similarity " +
                "         FROM photo_face f WHERE f.confirmed = true AND f.embedding IS NOT NULL AND " + personCondition + ") scored" +
                ") ranked WHERE match_rank <= " + TOP_MATCHES_PER_PERSON + " " +
                "GROUP BY person_category_id");
    }

    /**
     * Makes HNSW searches in the current transaction keep going until they have as many rows as were asked for.
     * Without it the index looks at about 40 faces and only then applies the WHERE clause, so a filtered search
     * silently comes back short. Needs pgvector 0.8 or newer.
     */
    private void useIterativeIndexScan()
    {
        getEntityManager().createNativeQuery("SELECT set_config('hnsw.iterative_scan', 'strict_order', true)")
                .getSingleResult();
    }

    /** Every confirmed face with the month its photo was taken, for {@link RecentFaceScorer}. */
    @Transactional(readOnly = true)
    public List<RecentFaceScorer.Exemplar> getExemplars()
    {
        Query query = getEntityManager().createQuery(
                "select f.personCategory.categoryId, f.embedding, f.photo.filename from PhotoFace f " +
                "where f.confirmed = true and f.personCategory is not null and f.embedding is not null");
        List<RecentFaceScorer.Exemplar> result = new ArrayList<>();
        for (Object row : query.getResultList())
        {
            Object[] columns = (Object[]) row;
            result.add(new RecentFaceScorer.Exemplar(((Number) columns[0]).intValue(), (float[]) columns[1],
                    parseMonth((String) columns[2])));
        }
        return result;
    }

    private static YearMonth parseMonth(String filename)
    {
        Matcher matcher = FILENAME_DATE.matcher(filename == null ? "" : filename);
        if (!matcher.find())
        {
            return null;
        }
        int month = matcher.group(2) == null ? MID_YEAR : Integer.parseInt(matcher.group(2));
        return YearMonth.of(Integer.parseInt(matcher.group(1)), month);
    }

    /** The person categories that have at least one confirmed face to compare with, and are therefore matchable. */
    @Transactional(readOnly = true)
    public Set<Integer> getPeopleWithConfirmedFaces()
    {
        Query query = getEntityManager().createQuery(
                "select distinct f.personCategory.categoryId from PhotoFace f " +
                "where f.confirmed = true and f.personCategory is not null and f.embedding is not null");
        return new LinkedHashSet<>(castList(query.getResultList()));
    }

    /** Records a proposal for human review. Nothing here ever sets confirmed - only the review UI does that. */
    @Transactional
    public void saveProposals(Map<Long, PersonScore> proposals)
    {
        for (Map.Entry<Long, PersonScore> entry : proposals.entrySet())
        {
            PhotoFace face = getEntityManager().find(PhotoFace.class, entry.getKey());
            Category person = getEntityManager().find(Category.class, entry.getValue().categoryId());
            if (face == null || person == null || face.isConfirmed())
            {
                continue;
            }
            face.setPersonCategory(person);
            face.setConfirmed(false);
            face.setMatchScore(entry.getValue().score());
            face.setClusterId(null);
        }
    }

    /** Drops every outstanding proposal, so that a re-run starts from confirmed faces only. */
    @Transactional
    public int clearProposals()
    {
        return getEntityManager().createQuery(
                "update PhotoFace f set f.personCategory = null, f.matchScore = null where f.confirmed = false and f.personCategory is not null")
                .executeUpdate();
    }

    /** The (face, person) pairs a human has already said are wrong, which must never be proposed again. */
    @Transactional(readOnly = true)
    public Map<Long, Set<Integer>> getRejections()
    {
        Query query = getEntityManager().createQuery("select r.key.faceId, r.key.categoryId from FacePersonRejection r");
        Map<Long, Set<Integer>> result = new LinkedHashMap<>();
        for (Object row : query.getResultList())
        {
            Object[] columns = (Object[]) row;
            result.computeIfAbsent(((Number) columns[0]).longValue(), k -> new HashSet<>())
                    .add(((Number) columns[1]).intValue());
        }
        return result;
    }

    // ------------------------------------------------------------------------------------------------
    // Phase 6 - cluster the leftovers
    // ------------------------------------------------------------------------------------------------

    /** Every face that matched nobody, as (faceId, photoId) pairs, in id order. Ignored faces are not people. */
    @Transactional(readOnly = true)
    public List<FaceRef> getUnmatchedFaceRefs()
    {
        Query query = getEntityManager().createQuery(
                "select f.faceId, f.photo.photoId from PhotoFace f " +
                "where f.personCategory is null and f.ignored = false and f.embedding is not null order by f.faceId");
        List<FaceRef> result = new ArrayList<>();
        for (Object row : query.getResultList())
        {
            Object[] columns = (Object[]) row;
            result.add(new FaceRef(((Number) columns[0]).longValue(), ((Number) columns[1]).intValue()));
        }
        return result;
    }

    /**
     * Finds candidate merges among unmatched faces: for each of the given faces, its nearest unmatched neighbours
     * above the similarity floor. Queried through the HNSW index with a lateral join rather than an N-squared scan.
     */
    @Transactional(readOnly = true)
    public List<FacePair> findSimilarUnmatchedPairs(Collection<Long> faceIds, float minimumSimilarity)
    {
        if (faceIds.isEmpty())
        {
            return new ArrayList<>();
        }
        useIterativeIndexScan();
        Query query = getEntityManager().createNativeQuery(
                "SELECT a.face_id, neighbour.face_id, 1 - (a.embedding <=> neighbour.embedding) AS similarity " +
                "FROM photo_face a " +
                "CROSS JOIN LATERAL (" +
                "   SELECT b.face_id, b.embedding FROM photo_face b " +
                "   WHERE b.person_category_id IS NULL AND NOT b.ignored AND b.embedding IS NOT NULL AND b.face_id <> a.face_id " +
                "   ORDER BY b.embedding <=> a.embedding LIMIT " + CLUSTER_NEIGHBOUR_LIMIT + ") neighbour " +
                "WHERE a.face_id IN (:faceIds) " +
                "  AND 1 - (a.embedding <=> neighbour.embedding) >= :minimumSimilarity");
        query.setParameter("faceIds", faceIds);
        query.setParameter("minimumSimilarity", minimumSimilarity);

        List<FacePair> result = new ArrayList<>();
        for (Object row : query.getResultList())
        {
            Object[] columns = (Object[]) row;
            result.add(new FacePair(((Number) columns[0]).longValue(), ((Number) columns[1]).longValue(),
                    ((Number) columns[2]).floatValue()));
        }
        return result;
    }

    /**
     * Works outwards from one person's confirmed faces to the unmatched faces nearest them.
     * <p>
     * This is the cheap direction for "now go find the rest of them" after a cluster gets named: it costs one
     * indexed query per exemplar instead of one per unmatched face in the whole library.
     */
    @Transactional(readOnly = true)
    public List<FaceRef> findUnmatchedNeighboursOfPerson(int personCategoryId, float minimumSimilarity, int limitPerExemplar)
    {
        useIterativeIndexScan();
        Query query = getEntityManager().createNativeQuery(
                "SELECT DISTINCT neighbour.face_id, neighbour.photo_id " +
                "FROM photo_face a " +
                "CROSS JOIN LATERAL (" +
                "   SELECT b.face_id, b.photo_id, b.embedding FROM photo_face b " +
                "   WHERE b.person_category_id IS NULL AND NOT b.ignored AND b.embedding IS NOT NULL " +
                "   ORDER BY b.embedding <=> a.embedding LIMIT " + limitPerExemplar + ") neighbour " +
                "WHERE a.confirmed = true AND a.person_category_id = :personId AND a.embedding IS NOT NULL " +
                "  AND 1 - (neighbour.embedding <=> a.embedding) >= :minimumSimilarity");
        query.setParameter("personId", personCategoryId);
        query.setParameter("minimumSimilarity", minimumSimilarity);

        List<FaceRef> result = new ArrayList<>();
        for (Object row : query.getResultList())
        {
            Object[] columns = (Object[]) row;
            result.add(new FaceRef(((Number) columns[0]).longValue(), ((Number) columns[1]).intValue()));
        }
        return result;
    }

    @Transactional(readOnly = true)
    public List<PhotoFace> getFacesByIds(Collection<Long> faceIds)
    {
        if (faceIds.isEmpty())
        {
            return new ArrayList<>();
        }
        Query query = getEntityManager().createQuery("select f from PhotoFace f join fetch f.photo where f.faceId in :ids");
        query.setParameter("ids", faceIds);
        return castList(query.getResultList());
    }

    /** Writes the cluster assignment for a batch of faces. A null cluster id means "not in any cluster". */
    @Transactional
    public void saveClusterAssignments(Map<Long, Integer> clusterIdsByFace)
    {
        for (Map.Entry<Long, Integer> entry : clusterIdsByFace.entrySet())
        {
            PhotoFace face = getEntityManager().find(PhotoFace.class, entry.getKey());
            if (face != null && face.getPersonCategory() == null)
            {
                face.setClusterId(entry.getValue());
            }
        }
    }

    @Transactional
    public int clearClusters()
    {
        return getEntityManager().createQuery("update PhotoFace f set f.clusterId = null where f.clusterId is not null")
                .executeUpdate();
    }

    // ------------------------------------------------------------------------------------------------
    // Phase 7 - review UI queries
    // ------------------------------------------------------------------------------------------------

    /** The people who have proposals waiting, with how many each has. */
    @Transactional(readOnly = true)
    public List<PersonPendingCount> getPendingCountsByPerson()
    {
        Query query = getEntityManager().createQuery(
                "select f.personCategory.categoryId, f.personCategory.description, count(f) from PhotoFace f " +
                "where f.confirmed = false and f.personCategory is not null " +
                "group by f.personCategory.categoryId, f.personCategory.description order by count(f) desc");
        List<PersonPendingCount> result = new ArrayList<>();
        for (Object row : query.getResultList())
        {
            Object[] columns = (Object[]) row;
            result.add(new PersonPendingCount(((Number) columns[0]).intValue(), (String) columns[1],
                    ((Number) columns[2]).intValue()));
        }
        return result;
    }

    /**
     * The proposals for one person, best match first. Sorting by score is what makes the queue quick to work
     * through: confirm the top chunk in one click and only scrutinize the tail.
     */
    @Transactional(readOnly = true)
    public List<PhotoFace> getPendingFacesForPerson(int personCategoryId, int limit)
    {
        Query query = getEntityManager().createQuery(
                "select f from PhotoFace f join fetch f.photo " +
                "where f.confirmed = false and f.personCategory.categoryId = :personId " +
                "order by f.matchScore desc nulls last");
        query.setParameter("personId", personCategoryId);
        query.setMaxResults(limit);
        return castList(query.getResultList());
    }

    /** Clusters worth reviewing, biggest first. Singletons are noise, so the caller sets a floor. */
    @Transactional(readOnly = true)
    public List<ClusterSummary> getClusterSummaries(int minimumSize)
    {
        Query query = getEntityManager().createQuery(
                "select f.clusterId, count(f), min(f.faceId) from PhotoFace f " +
                "where f.clusterId is not null and f.personCategory is null " +
                "group by f.clusterId having count(f) >= :minimumSize order by count(f) desc");
        query.setParameter("minimumSize", (long) minimumSize);
        List<ClusterSummary> result = new ArrayList<>();
        for (Object row : query.getResultList())
        {
            Object[] columns = (Object[]) row;
            result.add(new ClusterSummary(((Number) columns[0]).intValue(), ((Number) columns[1]).intValue(),
                    ((Number) columns[2]).longValue()));
        }
        return result;
    }

    @Transactional(readOnly = true)
    public List<PhotoFace> getFacesInCluster(int clusterId, int limit)
    {
        Query query = getEntityManager().createQuery(
                "select f from PhotoFace f join fetch f.photo where f.clusterId = :clusterId and f.personCategory is null order by f.faceId");
        query.setParameter("clusterId", clusterId);
        query.setMaxResults(limit);
        return castList(query.getResultList());
    }

    @Transactional(readOnly = true)
    public List<PhotoFace> getAllFacesInCluster(int clusterId)
    {
        Query query = getEntityManager().createQuery(
                "select f from PhotoFace f where f.clusterId = :clusterId and f.personCategory is null");
        query.setParameter("clusterId", clusterId);
        return castList(query.getResultList());
    }

    /** Confirmed and pending face counts per person, for the People list. */
    @Transactional(readOnly = true)
    public Map<Integer, int[]> getFaceCountsByPerson()
    {
        Query query = getEntityManager().createQuery(
                "select f.personCategory.categoryId, f.confirmed, count(f) from PhotoFace f " +
                "where f.personCategory is not null group by f.personCategory.categoryId, f.confirmed");
        Map<Integer, int[]> result = new LinkedHashMap<>();
        for (Object row : query.getResultList())
        {
            Object[] columns = (Object[]) row;
            int[] counts = result.computeIfAbsent(((Number) columns[0]).intValue(), k -> new int[2]);
            boolean confirmed = Boolean.TRUE.equals(columns[1]);
            counts[confirmed ? 0 : 1] = ((Number) columns[2]).intValue();
        }
        return result;
    }

    /**
     * How much material each person has and how recent it is, for deciding who is worth curating.
     * <p>
     * There is no date on the photo table at all - no date taken, no imported-on - so "recent" comes from the
     * {@code YYYY-MM} in newer filenames, or just the year in older ones, where the digits after it are a photo
     * number. That is imperfect by design: coverage is 100% for the newest several thousand photos and thins out
     * going back, which is the right way round, since the question this answers is "who turns up in photos I'm
     * still taking". Photos with no parseable date report null rather than guessing. {@code max(photo_id)} comes back too as an import-order tiebreak that is always present.
     *
     * @return person category id to their stats
     */
    @Transactional(readOnly = true)
    public Map<Integer, PersonPhotoStats> getPersonPhotoStats(Collection<Integer> personCategoryIds)
    {
        Map<Integer, PersonPhotoStats> result = new LinkedHashMap<>();
        if (personCategoryIds.isEmpty())
        {
            return result;
        }
        // The same dates as FILENAME_DATE. Only the outer group captures, because substring() returns the first
        // capture group. A bare year sorts before any month in it, so max() prefers a month when there is one.
        Query query = getEntityManager().createNativeQuery(
                "SELECT l.category_id, count(*) AS tagged_photos, " +
                "       max(substring(p.filename from '(?<![0-9])((?:19|20)[0-9]{2}(?:-(?:0[1-9]|1[0-2])(?=-))?)')) AS latest_month, " +
                "       max(p.photo_id) AS latest_photo_id " +
                "FROM photo_category_link l JOIN photo p ON p.photo_id = l.photo_id " +
                "WHERE l.category_id IN (:personIds) " +
                "GROUP BY l.category_id");
        query.setParameter("personIds", personCategoryIds);

        for (Object row : query.getResultList())
        {
            Object[] columns = (Object[]) row;
            result.put(((Number) columns[0]).intValue(), new PersonPhotoStats(
                    ((Number) columns[1]).intValue(),
                    (String) columns[2],
                    ((Number) columns[3]).intValue()));
        }
        return result;
    }

    /**
     * The detection-recall report: people who are tagged on scanned photos where no face was matched to them.
     * <p>
     * These are not wrong tags - her back was turned, she's in profile, or YuNet missed her. A large number here
     * means detection is the problem, not the tags, which is exactly why tags are never removed.
     */
    @Transactional(readOnly = true)
    public List<PersonPendingCount> getTaggedWithoutFaceReport(Collection<Integer> personCategoryIds)
    {
        if (personCategoryIds.isEmpty())
        {
            return new ArrayList<>();
        }
        Query query = getEntityManager().createNativeQuery(
                "SELECT c.category_id, c.description, count(*) AS missing " +
                "FROM photo_category_link l " +
                "JOIN category c ON c.category_id = l.category_id " +
                "JOIN photo p ON p.photo_id = l.photo_id " +
                "WHERE l.category_id IN (:personIds) AND p.face_scanned_on IS NOT NULL " +
                "  AND NOT EXISTS (SELECT 1 FROM photo_face f " +
                "                  WHERE f.photo_id = l.photo_id AND f.person_category_id = l.category_id) " +
                "GROUP BY c.category_id, c.description ORDER BY 3 DESC");
        query.setParameter("personIds", personCategoryIds);

        List<PersonPendingCount> result = new ArrayList<>();
        for (Object row : query.getResultList())
        {
            Object[] columns = (Object[]) row;
            result.add(new PersonPendingCount(((Number) columns[0]).intValue(), (String) columns[1],
                    ((Number) columns[2]).intValue()));
        }
        return result;
    }

    // ------------------------------------------------------------------------------------------------
    // Confirm / reject / ignore / reassign
    // ------------------------------------------------------------------------------------------------

    @Transactional
    public void confirmFaces(Collection<Long> faceIds)
    {
        if (faceIds.isEmpty())
        {
            return;
        }
        getEntityManager().createQuery(
                "update PhotoFace f set f.confirmed = true, f.clusterId = null " +
                "where f.faceId in :ids and f.personCategory is not null")
                .setParameter("ids", faceIds)
                .executeUpdate();
    }

    /**
     * Records that these faces are not the person they were proposed as, and clears the proposal. The rejection is
     * what stops the next propagation round from proposing it all over again.
     */
    @Transactional
    public void rejectFaces(Collection<Long> faceIds)
    {
        for (Long faceId : faceIds)
        {
            PhotoFace face = getEntityManager().find(PhotoFace.class, faceId);
            if (face == null || face.getPersonCategory() == null)
            {
                continue;
            }
            rejectFace(face, face.getPersonCategory().getCategoryId());
        }
    }

    @Transactional
    public void rejectFace(PhotoFace face, int personCategoryId)
    {
        PhotoFace managed = getEntityManager().find(PhotoFace.class, face.getFaceId());
        if (managed == null)
        {
            return;
        }
        FacePersonRejection.Key key = new FacePersonRejection.Key(managed.getFaceId(), personCategoryId);
        if (getEntityManager().find(FacePersonRejection.class, key) == null)
        {
            getEntityManager().persist(new FacePersonRejection(managed.getFaceId(), personCategoryId));
        }
        if (managed.getPersonCategory() != null && managed.getPersonCategory().getCategoryId() == personCategoryId)
        {
            managed.setPersonCategory(null);
            managed.setConfirmed(false);
            managed.setMatchScore(null);
        }
    }

    /**
     * Marks these faces as nobody at all, so that no person is ever proposed for them again.
     * <p>
     * This is the answer to the faces that are never going to be anyone: the poster on the bedroom wall that turns
     * up in a hundred photos, a face on a T-shirt, a stranger in the background of a beach shot, or a detection that
     * isn't a face at all. Rejecting those one person at a time never converges, because the next round just
     * proposes the next-nearest person; and they pollute the unknown clusters, which is where the poster shows up as
     * a 90-face cluster of somebody you'll never name.
     * <p>
     * Any outstanding proposal is dropped, since an ignored face belongs to nobody by definition. Existing
     * rejections are left alone: they cost nothing and are exactly what's wanted if the face is un-ignored later.
     *
     * @return how many faces changed
     */
    @Transactional
    public int ignoreFaces(Collection<Long> faceIds)
    {
        if (faceIds.isEmpty())
        {
            return 0;
        }
        return getEntityManager().createQuery(
                "update PhotoFace f set f.ignored = true, f.personCategory = null, f.confirmed = false, " +
                "f.matchScore = null, f.clusterId = null where f.faceId in :ids")
                .setParameter("ids", faceIds)
                .executeUpdate();
    }

    /**
     * Puts ignored faces back in the pool. They come back unassigned, so the next matching pass treats them as any
     * other unknown face.
     *
     * @return how many faces changed
     */
    @Transactional
    public int unignoreFaces(Collection<Long> faceIds)
    {
        if (faceIds.isEmpty())
        {
            return 0;
        }
        return getEntityManager().createQuery("update PhotoFace f set f.ignored = false where f.faceId in :ids")
                .setParameter("ids", faceIds)
                .executeUpdate();
    }

    /**
     * Whether the database accepts boxes with no embedding. Databases created before those existed need
     * faces-schema.sql run again.
     */
    @Transactional(readOnly = true)
    public boolean isEmbeddingOptional()
    {
        return !getEntityManager().createNativeQuery(
                "SELECT 1 FROM pg_attribute WHERE attrelid = 'photo_face'::regclass " +
                "AND attname = 'embedding' AND NOT attnotnull").getResultList().isEmpty();
    }

    /**
     * Removes a hand-drawn box. Only ones without an embedding: a detected face would just come back on the next
     * scan, and ignoring is the answer for those.
     */
    @Transactional
    public void deleteBox(long faceId)
    {
        getEntityManager().createNativeQuery("DELETE FROM photo_face WHERE face_id = :faceId AND embedding IS NULL")
                .setParameter("faceId", faceId)
                .executeUpdate();
    }

    /**
     * The people tagged on the photos around this one, most often first: photos imported next to it, and the ones in
     * the smallest non-person category it's in, which is as close as the data gets to "the same event".
     */
    @Transactional(readOnly = true)
    public List<Integer> getPeopleTaggedNearby(int photoId, Collection<Integer> personCategoryIds)
    {
        if (personCategoryIds.isEmpty())
        {
            return new ArrayList<>();
        }
        Query query = getEntityManager().createNativeQuery(
                "SELECT l.category_id FROM photo_category_link l " +
                "WHERE l.category_id IN (:personIds) AND (l.photo_id BETWEEN :firstId AND :lastId " +
                "   OR l.photo_id IN (SELECT e.photo_id FROM photo_category_link e WHERE e.category_id = (" +
                "      SELECT c.category_id FROM photo_category_link c " +
                "      WHERE c.category_id IN (SELECT category_id FROM photo_category_link WHERE photo_id = :photoId) " +
                "        AND c.category_id NOT IN (:personIds) " +
                "      GROUP BY c.category_id ORDER BY count(*), c.category_id LIMIT 1))) " +
                "GROUP BY l.category_id ORDER BY count(*) DESC, l.category_id");
        query.setParameter("personIds", personCategoryIds);
        query.setParameter("photoId", photoId);
        query.setParameter("firstId", photoId - NEARBY_PHOTOS);
        query.setParameter("lastId", photoId + NEARBY_PHOTOS);
        List<Integer> result = new ArrayList<>();
        for (Object categoryId : query.getResultList())
        {
            result.add(((Number) categoryId).intValue());
        }
        return result;
    }

    /** Moves every face and rejection from one person onto another, for merging duplicate person categories. */
    @Transactional
    public int reassignFaces(int fromCategoryId, int toCategoryId)
    {
        Category target = getEntityManager().find(Category.class, toCategoryId);
        if (target == null)
        {
            return 0;
        }
        int moved = getEntityManager().createQuery(
                "update PhotoFace f set f.personCategory = :target where f.personCategory.categoryId = :from")
                .setParameter("target", target)
                .setParameter("from", fromCategoryId)
                .executeUpdate();

        // Carry the rejections across too, otherwise a merge quietly re-opens matches that were already turned down.
        getEntityManager().createNativeQuery(
                "INSERT INTO face_person_rejection (face_id, category_id) " +
                "SELECT face_id, :to FROM face_person_rejection WHERE category_id = :from " +
                "ON CONFLICT DO NOTHING")
                .setParameter("to", toCategoryId)
                .setParameter("from", fromCategoryId)
                .executeUpdate();
        getEntityManager().createQuery("delete from FacePersonRejection r where r.key.categoryId = :from")
                .setParameter("from", fromCategoryId)
                .executeUpdate();
        return moved;
    }

    /**
     * Formats an embedding as a pgvector literal. Safe to inline into SQL: every element is a float we produced
     * ourselves, so there's nothing here a bind parameter would protect against.
     */
    static String toVectorLiteral(float[] embedding)
    {
        StringBuilder sb = new StringBuilder(embedding.length * 12 + 16);
        sb.append("'[");
        for (int i = 0; i < embedding.length; i++)
        {
            if (i > 0)
            {
                sb.append(',');
            }
            sb.append(embedding[i]);
        }
        sb.append("]'::vector");
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static <T> List<T> castList(List<?> list)
    {
        return (List<T>) list;
    }

    /** A person and a similarity score, as produced by propagation. */
    public record PersonScore(int categoryId, float score)
    {
    }

    /** A face and the photo it came from, which is all clustering needs in memory. */
    public record FaceRef(long faceId, int photoId)
    {
    }

    public record FacePair(long firstFaceId, long secondFaceId, float similarity)
    {
    }

    public record PersonPendingCount(int categoryId, String description, int count)
    {
    }

    /**
     * How many photos a person is tagged on and how recent they are.
     *
     * @param latestMonth the newest {@code YYYY-MM} in their photos' filenames, just {@code YYYY} if the newest only has
     *                    a year, or null if none carried a date
     */
    public record PersonPhotoStats(int taggedPhotos, String latestMonth, int latestPhotoId)
    {
    }

    public record ClusterSummary(int clusterId, int size, long representativeFaceId)
    {
    }
}
