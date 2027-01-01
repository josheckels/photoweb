package com.stampysoft.photoGallery;

/**
 * Why a category's page and card show no cover photo to an anonymous visitor. See
 * {@link PhotoOperations#getBrokenCovers()}.
 */
public enum CoverProblem
{
    NO_COVER("No cover chosen", "No cover photo has been chosen"),
    PRIVATE_PHOTO("Private photo", "The cover is a private photo, so the public sees none"),
    OPTED_OUT_PERSON("Opted-out person", "The cover shows somebody who has opted out, so the public sees none");

    private final String _label;
    private final String _explanation;

    CoverProblem(String label, String explanation)
    {
        _label = label;
        _explanation = explanation;
    }

    /** A few words, for a table cell. */
    public String getLabel()
    {
        return _label;
    }

    /** A sentence without its full stop, for a tooltip. */
    public String getExplanation()
    {
        return _explanation;
    }

    /**
     * What is wrong with this photo as a cover, or null if the visitor can see it. {@link Visibility#canSee(Photo)}
     * makes the decision; this only puts a name to a refusal.
     */
    static CoverProblem of(Photo photo, Visibility visibility)
    {
        if (photo == null)
        {
            return NO_COVER;
        }
        if (visibility.canSee(photo))
        {
            return null;
        }
        return photo.isPrivate() ? PRIVATE_PHOTO : OPTED_OUT_PERSON;
    }
}
