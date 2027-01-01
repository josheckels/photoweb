package com.stampysoft.photoGallery.faces;

import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Scores new faces against everybody's confirmed faces, counting recent ones for slightly more than old ones.
 * <p>
 * Only for photos that were just taken: "recent" means recent as of now, so using this on old photos would favour
 * exactly the wrong faces. Otherwise it's the same mean-of-the-best-few as
 * {@link FaceOperations#scoreAgainstEveryone}, done in memory because working out every face's age in SQL for
 * every face scored was several times slower.
 */
class RecentFaceScorer
{
    /** What a face this old or older loses. Younger faces lose proportionally less. */
    static final float MAXIMUM_AGE_PENALTY = 0.06f;
    private static final float FULL_PENALTY_MONTHS = 120;

    /**
     * One confirmed face.
     *
     * @param takenIn when its photo was taken, or null if the filename doesn't say
     */
    record Exemplar(int personCategoryId, float[] embedding, YearMonth takenIn)
    {
    }

    private record WeightedFace(float[] unitEmbedding, float penalty)
    {
    }

    private final Map<Integer, List<WeightedFace>> _facesByPerson = new HashMap<>();

    RecentFaceScorer(List<Exemplar> exemplars, YearMonth now)
    {
        for (Exemplar exemplar : exemplars)
        {
            _facesByPerson.computeIfAbsent(exemplar.personCategoryId(), k -> new ArrayList<>())
                    .add(new WeightedFace(normalize(exemplar.embedding()), getPenalty(exemplar.takenIn(), now)));
        }
    }

    /** An undated photo counts as old, because recent filenames all carry a date. */
    private static float getPenalty(YearMonth takenIn, YearMonth now)
    {
        if (takenIn == null)
        {
            return MAXIMUM_AGE_PENALTY;
        }
        float months = Math.max(0, ChronoUnit.MONTHS.between(takenIn, now));
        return MAXIMUM_AGE_PENALTY * Math.min(1, months / FULL_PENALTY_MONTHS);
    }

    /** @return each of these people's score, leaving out anyone with no confirmed faces */
    Map<Integer, Float> score(float[] embedding, Iterable<Integer> personCategoryIds)
    {
        float[] probe = normalize(embedding);
        Map<Integer, Float> result = new HashMap<>();
        for (Integer personId : personCategoryIds)
        {
            List<WeightedFace> faces = _facesByPerson.get(personId);
            if (faces != null)
            {
                result.put(personId, meanOfBest(probe, faces));
            }
        }
        return result;
    }

    private static float meanOfBest(float[] probe, List<WeightedFace> faces)
    {
        // Ascending, so the weakest of the best few is always first and is the one to replace
        float[] best = new float[Math.min(FaceOperations.TOP_MATCHES_PER_PERSON, faces.size())];
        Arrays.fill(best, Float.NEGATIVE_INFINITY);
        for (WeightedFace face : faces)
        {
            float similarity = dot(probe, face.unitEmbedding()) - face.penalty();
            if (similarity > best[0])
            {
                best[0] = similarity;
                Arrays.sort(best);
            }
        }
        float total = 0;
        for (float similarity : best)
        {
            total += similarity;
        }
        return total / best.length;
    }

    private static float dot(float[] first, float[] second)
    {
        float total = 0;
        for (int i = 0; i < first.length; i++)
        {
            total += first[i] * second[i];
        }
        return total;
    }

    private static float[] normalize(float[] embedding)
    {
        float length = (float) Math.sqrt(dot(embedding, embedding));
        float[] result = new float[embedding.length];
        for (int i = 0; i < embedding.length; i++)
        {
            result[i] = length == 0 ? 0 : embedding[i] / length;
        }
        return result;
    }
}
