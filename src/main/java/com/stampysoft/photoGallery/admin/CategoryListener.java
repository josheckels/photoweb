/*
 * CategoryListener.java
 *
 * Created on April 15, 2002, 9:12 AM
 */

package com.stampysoft.photoGallery.admin;

import com.stampysoft.photoGallery.Category;
import com.stampysoft.photoGallery.Photo;

/**
 * @author josh
 */
public interface CategoryListener
{

    void categoryChanged(Category category);

    void requestAddCategory(Category category);

    /** A category was given a new cover. Anyone holding another copy of it should update that copy. */
    default void defaultPhotoChanged(Category category, Photo photo) {}
}
