/*
 * AdminModel.java
 *
 * Created on April 15, 2002, 9:11 AM
 */

package com.stampysoft.photoGallery.admin;

import com.stampysoft.photoGallery.*;
import com.stampysoft.photoGallery.faces.FaceProposalReviewDialog;
import com.stampysoft.photoGallery.faces.PhotoFace;
import com.stampysoft.util.SystemException;

import javax.swing.*;
import java.awt.*;
import java.util.*;
import java.util.List;

/**
 * @author josh
 */
public class AdminModel
{

    private Category _currentCategory;
    private List<CategoryListener> _categoryListeners = new ArrayList<>();

    private List<Photo> _currentPhotos = Collections.emptyList();
    private Photo _leadPhoto = null;
    private List<Photo> _lastScanPhotos = Collections.emptyList();
    private List<PhotoListener> _photoListeners = new ArrayList<>();

    private List<PhotographerListener> _photographerListeners = new ArrayList<>();

    private List<FaceListener> _faceListeners = new ArrayList<>();

    /**
     * Creates a new instance of AdminModel
     */
    private AdminModel()
    {
    }

    public void addCategoryListener(CategoryListener cl)
    {
        List<CategoryListener> newListeners = new ArrayList<>(_categoryListeners);
        newListeners.add(cl);
        _categoryListeners = newListeners;
    }

    public void fireCategoryChanged(Category category)
    {
        _currentCategory = category;
        for (CategoryListener listener : _categoryListeners)
        {
            listener.categoryChanged(_currentCategory);
        }
    }

    public void addPhotographerListener(PhotographerListener pl)
    {
        List<PhotographerListener> newListeners = new ArrayList<>(_photographerListeners);
        newListeners.add(pl);
        _photographerListeners = newListeners;
    }

    public void firePhotographersChanged()
    {
        for (PhotographerListener listener : _photographerListeners)
        {
            listener.photographerListChanged();
        }
    }

    public void addFaceListener(FaceListener fl)
    {
        List<FaceListener> newListeners = new ArrayList<>(_faceListeners);
        newListeners.add(fl);
        _faceListeners = newListeners;
    }

    public void fireFacesChanged()
    {
        for (FaceListener listener : _faceListeners)
        {
            listener.facesChanged();
        }
    }

    public void addPhotoListener(PhotoListener pl)
    {
        List<PhotoListener> newListeners = new ArrayList<>(_photoListeners);
        newListeners.add(pl);
        _photoListeners = newListeners;
    }

    public void fireSelectedPhotosChanged(List<Photo> photos)
    {
        fireSelectedPhotosChanged(photos, photos.isEmpty() ? null : photos.get(0));
    }

    /**
     * @param leadPhoto the photo the user most recently clicked or arrowed onto, which is not necessarily the first
     * one in the list. The UI shows this one when several photos are selected, so that each photo added to the
     * selection is visible as it's added.
     */
    public void fireSelectedPhotosChanged(List<Photo> photos, Photo leadPhoto)
    {
        List<Photo> oldPhotos = _currentPhotos;
        _currentPhotos = photos;
        _leadPhoto = leadPhoto;
        for (PhotoListener listener : _photoListeners)
        {
            listener.selectedPhotosChanged(_currentPhotos, oldPhotos);
        }
    }

    public void fireRequestNextPhotoSelection()
    {
        for (PhotoListener listener : _photoListeners)
        {
            listener.requestNextPhotoSelection();
        }
    }

    public void fireRequestPreviousPhotoSelection()
    {
        for (PhotoListener listener : _photoListeners)
        {
            listener.requestPreviousPhotoSelection();
        }
    }

    public void fireRequestPhotoSelection(Collection<Photo> photos)
    {
        for (PhotoListener listener : _photoListeners)
        {
            listener.requestPhotoSelection(photos);
        }
    }

    public void fireRequestAddCategory(Category category)
    {
        for (CategoryListener listener : _categoryListeners)
        {
            listener.requestAddCategory(category);
        }
    }

    public void firePhotoChanged(Photo photo, boolean categoriesChanged)
    {
        for (PhotoListener listener : _photoListeners)
        {
            listener.photoChanged(photo, categoriesChanged);
        }
    }

    public void firePhotoListChanged()
    {
        fireSelectedPhotosChanged(Collections.emptyList());
        for (PhotoListener listener : _photoListeners)
        {
            listener.photoListChanged();
        }
    }

    private static final AdminModel g_model = new AdminModel();

    public static AdminModel getModel()
    {
        return g_model;
    }

    public Category getCurrentCategory()
    {
        return _currentCategory;
    }

    public void savePhoto(Photo photo, boolean categoriesChanged) throws SystemException, PhotoNotFoundException
    {
        photo = AdminFrame.getFrame().getPhotoOperations().savePhoto(photo);
        firePhotoChanged(photo, categoriesChanged);
    }

    public void saveCategory(Category category)
    {
        AdminFrame.getFrame().getPhotoOperations().saveCategory(category);
    }

    /**
     * Writes just the cover photo, and updates the caller's copy so the tree renders it straight away.
     * Not saveCategory: that merges the whole detached category, which carries anything else that has gone stale
     * on it back to the database along with the change.
     */
    public void setDefaultPhoto(Category category, Photo photo)
    {
        AdminFrame.getFrame().getPhotoOperations().setDefaultPhoto(category, photo);
        category.setDefaultPhoto(photo);
        for (CategoryListener listener : _categoryListeners)
        {
            listener.defaultPhotoChanged(category, photo);
        }
    }

    public void deleteCategory(Category category)
        throws SystemException, CategoryNotFoundException
    {
        AdminFrame.getFrame().getPhotoOperations().deleteCategory(category);
        // Photos that were only in this category are now uncategorized, so the photo list has to pick that up
        firePhotoListChanged();
    }

    public void scanForNewPhotos() throws SystemException, PhotoManipulationException
    {
        final JDialog dialog = new JDialog(AdminFrame.getFrame(), "Scanning...", true);
        JPanel panel = new JPanel(new BorderLayout());
        final JProgressBar progressBar = new JProgressBar();
        final JLabel taskNameLabel = new JLabel("Unknown task");
        progressBar.setPreferredSize(new Dimension(200, 20));
        panel.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
        panel.add(progressBar, BorderLayout.CENTER);
        panel.add(taskNameLabel, BorderLayout.NORTH);
        dialog.setContentPane(panel);
        dialog.pack();

        PhotoAdderThread t = new PhotoAdderThread(dialog, progressBar, taskNameLabel);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
        dialog.setVisible(true);

        if (t.getPhotosAdded() > 0)
        {
            _lastScanPhotos = new ArrayList<>(t.getNewPhotos());

            // Asked before the list is rebuilt and a photo is selected, so that the panel opens on what survived
            // the review rather than on proposals that were just thrown away.
            List<PhotoFace> proposals = t.getFaceProposals();
            if (proposals.isEmpty())
            {
                JOptionPane.showMessageDialog(AdminFrame.getFrame(), "Found " + t.getPhotosAdded() + " new photo(s)");
            }
            else
            {
                FaceProposalReviewDialog.review(t.getPhotosAdded(), t.getScannedPhotoIds(), proposals);
            }

            firePhotoListChanged();
            // Select a new photo so the user can start categorizing without hunting for it in the list
            if (!t.getNewPhotos().isEmpty())
            {
                fireRequestPhotoSelection(t.getNewPhotos());
            }
        }
    }

    public List<Photo> getCurrentPhotos()
    {
        return _currentPhotos;
    }

    /** The photo the user most recently clicked or arrowed onto, or null if there is no selection. */
    public Photo getLeadPhoto()
    {
        return _leadPhoto;
    }

    /** The photos created by the most recent scan that actually found new photos. Empty until such a scan runs. */
    public List<Photo> getLastScanPhotos()
    {
        return _lastScanPhotos;
    }
}
