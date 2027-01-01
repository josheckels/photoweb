package com.stampysoft.photoGallery.faces;

import com.stampysoft.util.Configuration;
import org.bytedeco.javacpp.indexer.FloatIndexer;
import org.bytedeco.opencv.global.opencv_imgcodecs;
import org.bytedeco.opencv.global.opencv_imgproc;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.Rect;
import org.bytedeco.opencv.opencv_core.Size;
import org.bytedeco.opencv.opencv_objdetect.FaceDetectorYN;
import org.bytedeco.opencv.opencv_objdetect.FaceRecognizerSF;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Wraps the two OpenCV models that turn an image into a list of faces with embeddings: YuNet for detection and
 * SFace for recognition.
 * <p>
 * <b>Neither underlying model is thread-safe</b>, so each worker thread needs its own FaceEncoder. Sharing one
 * across a pool produces garbage embeddings or segfaults. The {@link Mat}s here are native memory rather than heap,
 * so they're all closed explicitly; leaking them OOMs the JVM outside the heap, which is miserable to diagnose.
 * <p>
 * Detection and embedding are deliberately one stage: {@link #MODEL_VERSION} is recorded on every face, so
 * swapping in better embeddings later means re-running the backfill and nothing else.
 */
public class FaceEncoder implements AutoCloseable
{
    public static final int EMBEDDING_LENGTH = 128;

    public static final String YUNET_MODEL_FILENAME = "face_detection_yunet_2023mar.onnx";
    public static final String SFACE_MODEL_FILENAME = "face_recognition_sface_2021dec.onnx";

    /** Recorded on every face so that a future model swap only requires re-running detection. */
    public static final String MODEL_VERSION = "yunet-2023mar+sface-2021dec";

    /**
     * OpenCV's documented same-identity cutoff for SFace cosine similarity. Anything below this is a different
     * person as far as the model is concerned.
     */
    public static final float SAME_IDENTITY_COSINE = 0.363f;

    private static final String MODELS_DIRECTORY_PROPERTY = "FaceModelsDirectory";

    /** YuNet's detection confidence floor. Lower finds more faces in group shots at the cost of more junk. */
    private static final float SCORE_THRESHOLD = 0.7f;

    /**
     * The floor when looking inside a box somebody has drawn. Lower, because a human has already said there's a
     * person there; anything under {@link #SCORE_THRESHOLD} is only used to guess a name, never to learn from. Not
     * lower still, because at 0.3 a tenth of boxes drawn on nothing in particular came back with a face in them.
     */
    private static final float REGION_SCORE_THRESHOLD = 0.5f;

    /** How much of the photo around a drawn box to include, as a fraction of the box. YuNet needs the context. */
    private static final float REGION_PADDING = 0.75f;

    /** Sizes to scale a drawn box to, in pixels on its long edge. YuNet misses faces that are too big or small. */
    private static final int[] REGION_SIZES = {120, 240, 480};

    /** The least of a drawn box a face has to fill, so that a stranger in the background isn't taken for its subject. */
    private static final float REGION_MINIMUM_FILL = 0.2f;

    private static final float NMS_THRESHOLD = 0.3f;
    private static final int TOP_K = 5000;

    private final FaceDetectorYN _detector;
    private final FaceRecognizerSF _recognizer;

    public FaceEncoder()
    {
        File modelsDirectory = getModelsDirectory();
        if (modelsDirectory == null)
        {
            throw new FaceConfigurationException("No " + MODELS_DIRECTORY_PROPERTY + " is set in config.properties.");
        }
        File yunet = new File(modelsDirectory, YUNET_MODEL_FILENAME);
        File sface = new File(modelsDirectory, SFACE_MODEL_FILENAME);
        if (!yunet.isFile() || !sface.isFile())
        {
            throw new FaceConfigurationException("Missing face model files. Expected " + YUNET_MODEL_FILENAME +
                    " and " + SFACE_MODEL_FILENAME + " in " + modelsDirectory.getAbsolutePath() +
                    ", downloadable from https://github.com/opencv/opencv_zoo");
        }

        // The input size here is a placeholder: setInputSize() has to be called for each image anyway.
        // The trailing zeroes are backend_id and target_id, which mean "let OpenCV choose".
        _detector = FaceDetectorYN.create(yunet.getAbsolutePath(), "", new Size(320, 320),
                SCORE_THRESHOLD, NMS_THRESHOLD, TOP_K, 0, 0);
        _recognizer = FaceRecognizerSF.create(sface.getAbsolutePath(), "");
    }

    /** The directory holding the ONNX models, or null if it isn't configured. */
    public static File getModelsDirectory()
    {
        String value = Configuration.getConfiguration().getProperty(MODELS_DIRECTORY_PROPERTY, null);
        return value == null || value.isBlank() ? null : new File(value.trim());
    }

    /**
     * A description of what's missing before faces can be detected, or null if everything's in place. Lets the UI
     * explain itself instead of throwing when the optional configuration hasn't been filled in.
     */
    public static String describeMissingConfiguration()
    {
        File directory = getModelsDirectory();
        if (directory == null)
        {
            return "Set " + MODELS_DIRECTORY_PROPERTY + " in src/config.properties to the directory holding " +
                    YUNET_MODEL_FILENAME + " and " + SFACE_MODEL_FILENAME + ".";
        }
        if (!directory.isDirectory())
        {
            return MODELS_DIRECTORY_PROPERTY + " points at " + directory.getAbsolutePath() + ", which isn't a directory.";
        }
        List<String> missing = new ArrayList<>();
        for (String filename : new String[]{YUNET_MODEL_FILENAME, SFACE_MODEL_FILENAME})
        {
            if (!new File(directory, filename).isFile())
            {
                missing.add(filename);
            }
        }
        if (!missing.isEmpty())
        {
            return "Missing " + String.join(" and ", missing) + " in " + directory.getAbsolutePath() +
                    ". Download them from https://github.com/opencv/opencv_zoo";
        }
        return null;
    }

    public static boolean isConfigured()
    {
        return describeMissingConfiguration() == null;
    }

    /**
     * Detects every face in the given image and returns each one's normalized bounding box and L2-normalized
     * embedding. Returns an empty list when the image contains no faces, which is a normal outcome rather than
     * an error.
     */
    public List<DetectedFace> encode(File imageFile)
    {
        List<DetectedFace> result = new ArrayList<>();
        try (Mat image = opencv_imgcodecs.imread(imageFile.getAbsolutePath()))
        {
            if (image.empty())
            {
                throw new FaceDetectionException("Unable to read " + imageFile.getAbsolutePath());
            }

            int imageWidth = image.cols();
            int imageHeight = image.rows();

            try (Mat detections = new Mat())
            {
                // Required before every detect() on a differently-sized image, and every photo is a different size.
                _detector.setInputSize(new Size(imageWidth, imageHeight));
                _detector.detect(image, detections);

                if (detections.empty() || detections.rows() == 0)
                {
                    return result;
                }

                // Each row is [x, y, w, h, 5 landmark xy pairs, score] in CV_32F.
                try (FloatIndexer indexer = detections.createIndexer())
                {
                    for (int row = 0; row < detections.rows(); row++)
                    {
                        float[] embedding = extractEmbedding(image, detections, row);
                        if (embedding == null)
                        {
                            continue;
                        }
                        result.add(new DetectedFace(
                                indexer.get(row, 0) / imageWidth,
                                indexer.get(row, 1) / imageHeight,
                                indexer.get(row, 2) / imageWidth,
                                indexer.get(row, 3) / imageHeight,
                                indexer.get(row, detections.cols() - 1),
                                embedding));
                    }
                }
            }
        }
        return result;
    }

    /**
     * Looks for the face in one region of an image, trying harder than {@link #encode} does: at several sizes, and
     * accepting a much lower score. The region and the result are both normalized 0..1 against the whole image.
     *
     * @return the best face centred in the region, or null if there isn't one. Check {@link DetectedFace#isClear()}
     * before keeping its embedding.
     */
    public DetectedFace encodeRegion(File imageFile, float x, float y, float w, float h)
    {
        // Without the orientation flag OpenCV rotates by the EXIF tag, which nothing else here does, and the region
        // would be looked up in the wrong place
        try (Mat image = opencv_imgcodecs.imread(imageFile.getAbsolutePath(),
                opencv_imgcodecs.IMREAD_COLOR | opencv_imgcodecs.IMREAD_IGNORE_ORIENTATION))
        {
            if (image.empty())
            {
                throw new FaceDetectionException("Unable to read " + imageFile.getAbsolutePath());
            }
            int imageWidth = image.cols();
            int imageHeight = image.rows();
            int left = clamp(Math.round((x - w * REGION_PADDING) * imageWidth), 0, imageWidth - 1);
            int top = clamp(Math.round((y - h * REGION_PADDING) * imageHeight), 0, imageHeight - 1);
            int right = clamp(Math.round((x + w * (1 + REGION_PADDING)) * imageWidth), left + 1, imageWidth);
            int bottom = clamp(Math.round((y + h * (1 + REGION_PADDING)) * imageHeight), top + 1, imageHeight);

            DetectedFace best = null;
            _detector.setScoreThreshold(REGION_SCORE_THRESHOLD);
            try (Rect bounds = new Rect(left, top, right - left, bottom - top);
                 Mat crop = new Mat(image, bounds))
            {
                float boxSize = Math.max(w * imageWidth, h * imageHeight);
                for (int size : REGION_SIZES)
                {
                    DetectedFace face = detectInCrop(crop, size / boxSize, left, top, imageWidth, imageHeight, x, y, w, h);
                    if (face != null && (best == null || face.detectScore() > best.detectScore()))
                    {
                        best = face;
                    }
                }
            }
            finally
            {
                _detector.setScoreThreshold(SCORE_THRESHOLD);
            }
            return best;
        }
    }

    /** One pass of {@link #encodeRegion} at one scale. */
    private DetectedFace detectInCrop(Mat crop, float scale, int left, int top, int imageWidth, int imageHeight,
                                      float x, float y, float w, float h)
    {
        int width = Math.max(1, Math.round(crop.cols() * scale));
        int height = Math.max(1, Math.round(crop.rows() * scale));
        try (Mat scaled = new Mat();
             Mat detections = new Mat();
             Size size = new Size(width, height))
        {
            opencv_imgproc.resize(crop, scaled, size, 0, 0,
                    scale < 1 ? opencv_imgproc.INTER_AREA : opencv_imgproc.INTER_CUBIC);
            _detector.setInputSize(size);
            _detector.detect(scaled, detections);
            if (detections.empty() || detections.rows() == 0)
            {
                return null;
            }

            float toImageX = (float) crop.cols() / width;
            float toImageY = (float) crop.rows() / height;
            DetectedFace best = null;
            int bestRow = -1;
            try (FloatIndexer indexer = detections.createIndexer())
            {
                for (int row = 0; row < detections.rows(); row++)
                {
                    float faceX = (left + indexer.get(row, 0) * toImageX) / imageWidth;
                    float faceY = (top + indexer.get(row, 1) * toImageY) / imageHeight;
                    float faceW = indexer.get(row, 2) * toImageX / imageWidth;
                    float faceH = indexer.get(row, 3) * toImageY / imageHeight;
                    float score = indexer.get(row, detections.cols() - 1);

                    float centreX = faceX + faceW / 2;
                    float centreY = faceY + faceH / 2;
                    boolean centred = centreX >= x && centreX <= x + w && centreY >= y && centreY <= y + h;
                    if (centred && faceW * faceH >= REGION_MINIMUM_FILL * w * h
                            && (best == null || score > best.detectScore()))
                    {
                        best = new DetectedFace(faceX, faceY, faceW, faceH, score, null);
                        bestRow = row;
                    }
                }
            }
            if (best == null)
            {
                return null;
            }
            float[] embedding = extractEmbedding(scaled, detections, bestRow);
            return embedding == null ? null
                    : new DetectedFace(best.x(), best.y(), best.w(), best.h(), best.detectScore(), embedding);
        }
    }

    private static int clamp(int value, int minimum, int maximum)
    {
        return Math.max(minimum, Math.min(value, maximum));
    }

    /**
     * Aligns and crops the one face in the given detection row, then runs it through SFace. Returns null if the
     * feature came back the wrong shape, which shouldn't happen but isn't worth aborting a whole scan over.
     */
    private float[] extractEmbedding(Mat image, Mat detections, int row)
    {
        try (Mat faceBox = detections.row(row);
             Mat aligned = new Mat();
             Mat feature = new Mat())
        {
            _recognizer.alignCrop(image, faceBox, aligned);
            _recognizer.feature(aligned, feature);

            int length = feature.rows() * feature.cols();
            if (length != EMBEDDING_LENGTH)
            {
                return null;
            }

            float[] embedding = new float[EMBEDDING_LENGTH];
            try (FloatIndexer indexer = feature.createIndexer())
            {
                for (int i = 0; i < EMBEDDING_LENGTH; i++)
                {
                    embedding[i] = indexer.get(0, i);
                }
            }
            return normalize(embedding);
        }
    }

    /**
     * Scales the vector to unit length so that cosine similarity and inner product agree, which is what lets the
     * pgvector cosine index and any hand-rolled dot product give the same answer.
     */
    static float[] normalize(float[] vector)
    {
        double sumOfSquares = 0;
        for (float value : vector)
        {
            sumOfSquares += (double) value * value;
        }
        if (sumOfSquares == 0)
        {
            return vector;
        }
        float length = (float) Math.sqrt(sumOfSquares);
        for (int i = 0; i < vector.length; i++)
        {
            vector[i] = vector[i] / length;
        }
        return vector;
    }

    /** Cosine similarity of two embeddings that are already unit length. */
    public static float similarity(float[] a, float[] b)
    {
        float total = 0;
        for (int i = 0; i < a.length && i < b.length; i++)
        {
            total += a[i] * b[i];
        }
        return total;
    }

    @Override
    public void close()
    {
        _detector.close();
        _recognizer.close();
    }

    /** One detected face: bounding box normalized 0..1 against the image, plus its unit-length embedding. */
    public record DetectedFace(float x, float y, float w, float h, float detectScore, float[] embedding)
    {
        /** Whether a scan would have accepted this face, which is also the bar for other faces being matched to it. */
        public boolean isClear()
        {
            return detectScore >= SCORE_THRESHOLD;
        }
    }

    /** Thrown when the models aren't configured or aren't where they're supposed to be. */
    public static class FaceConfigurationException extends RuntimeException
    {
        public FaceConfigurationException(String message)
        {
            super(message);
        }
    }

    /** Thrown when a specific image can't be processed, leaving the rest of a scan to continue. */
    public static class FaceDetectionException extends RuntimeException
    {
        public FaceDetectionException(String message)
        {
            super(message);
        }
    }
}
