/*
 * PhotoInfoPanel.java
 *
 * Created on April 15, 2002, 9:57 AM
 */

package com.stampysoft.photoGallery.admin;

import com.stampysoft.gui.AbstractPanel;
import com.stampysoft.gui.HiDpi;
import com.stampysoft.photoGallery.*;
import com.stampysoft.photoGallery.common.Resolution;
import com.stampysoft.photoGallery.faces.DrawnBoxLookup;
import com.stampysoft.photoGallery.faces.FaceNameCombo;
import com.stampysoft.photoGallery.faces.PeopleService;
import com.stampysoft.photoGallery.faces.PhotoFace;
import com.stampysoft.util.SystemException;

import javax.imageio.ImageIO;
import javax.swing.*;
import java.awt.*;
import java.awt.event.*;
import java.awt.geom.AffineTransform;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.*;
import java.util.TreeSet;

/**
 * @author josh
 */
public class PhotoInfoPanel extends AbstractPanel
{

    private final PreviewLabel _photoLabel = new PreviewLabel();
    private final SpellCheckPane _captionTextArea = new SpellCheckPane(2);
    private final JCheckBox _privateCheckBox = new JCheckBox("Private");
    private final JCheckBox _showFacesCheckBox = new JCheckBox("Show faces", true);
    private final JButton _acceptFacesButton = new JButton("Accept face matches");
    private final CategoryListModel _categoryListModel = new CategoryListModel();
    private final JList<Category> _categoryList = new JList<>(_categoryListModel);
    private final JButton _saveButton = new JButton("Save");
    private final JButton _deleteButton = new JButton("Delete");
    private final JButton _scanForNewPhotosButton = new JButton("Scan for new photos");
    private final JButton _renameButton = new JButton("Rename files");
    private final PhotographerPanel _photographerPanel = new PhotographerPanel();

    private TreeSet<Category> _originalCategories = null;

    /** Bumped on the EDT every time the displayed photo changes, so that a slow load can't overwrite a newer one. */
    private int _thumbnailGeneration = 0;

    /** The photo currently drawn in the preview, which is not always the only selected one. */
    private Photo _displayedPhoto = null;

    /** Where each face landed in the displayed image, so that a click can be turned back into a face. */
    private java.util.List<FaceBox> _faceBoxes = java.util.List.of();

    /**
     * The preview as it was before the outlines and names went on, at the same resolution. The selected face is
     * redrawn from this so it's never hidden under a neighbour's label.
     */
    private BufferedImage _cleanPreview = null;

    /** The resized image the preview was scaled down from, which the zoom on the selected face is cut from. */
    private BufferedImage _previewSource = null;

    /**
     * True while a face's menu or name dialog is up. Either one takes focus off the preview, which would otherwise
     * take the zoom away at exactly the moment it's needed.
     */
    private boolean _faceInteractionActive = false;

    /**
     * Set once a face has been named, so its zoom goes away while the ring stays on it - the arrow keys still carry
     * on from there. Choosing a face again, by click or arrow key, brings the zoom back.
     */
    private boolean _zoomDismissed = false;

    /** The unconfirmed matches on the displayed photo, which is what the accept button acts on. */
    private java.util.List<PhotoFace> _proposedFaces = java.util.List.of();

    /** Whether the preview/form divider has been placed at a real window size yet. */
    private boolean _formHeightSet = false;

    /**
     * The face the keyboard is on, by id rather than by object, so that it survives the redraw that every face
     * change triggers - the boxes are rebuilt from a fresh query each time.
     */
    private Long _selectedFaceId = null;

    /** Where focus came from when F2 started face navigation, so Escape can hand it back. */
    private Component _focusBeforeFaceNavigation = null;

    /** Set when F2 had to switch the overlay on first: the selection is made once the boxes have been laid out. */
    private boolean _selectFaceWhenLoaded = false;

    /** Whether the loupe is up: Option held down with the pointer over the photo. */
    private boolean _loupeActive = false;

    /** Where the pointer is over the preview, which is where the loupe is centred; null when it's elsewhere. */
    private Point _loupePoint = null;

    /**
     * The loupe's magnification, as screen pixels per pixel of the original: 1 is actual pixels. Kept in those terms
     * rather than relative to the preview so that a level chosen on one photo means the same on the next, whatever
     * size each original is.
     */
    private double _loupeScale = 1.0;

    /**
     * The full-size original of the displayed photo, which the loupe reads from. Loaded the first time the loupe
     * is wanted on a photo rather than with the preview, because it's tens of megabytes decoded and most photos
     * are never zoomed into. Only the displayed photo's is kept.
     */
    private BufferedImage _original = null;

    /** The photo {@link #_original} is for, or is being loaded for. */
    private Photo _originalFor = null;

    /** Set when the original couldn't be read, so the loupe falls back to the preview's source instead. */
    private boolean _originalFailed = false;

    /** Where a drag that might be drawing a box started, in label coordinates, or null when there isn't one. */
    private Point _dragStart = null;

    /**
     * The box being drawn, or the one waiting to be named, as fractions of the photo so that it survives the preview
     * being resized. Null when there isn't one.
     */
    private Rectangle2D.Float _drawnBox = null;

    /** True from when a box is finished until it's been named or abandoned, during which no other can be started. */
    private boolean _namingDrawnBox = false;

    public PhotoInfoPanel()
    {
        addComponents();
        addListeners();

        _categoryList.setTransferHandler(new CategorySelection());
        _categoryList.setDragEnabled(true);
    }

    private void addComponents()
    {
        setLayout(new BorderLayout());

        JPanel immutablePanel = new JPanel(new BorderLayout());

        _photoLabel.setHorizontalAlignment(SwingConstants.CENTER);
        _photoLabel.setVerticalAlignment(SwingConstants.CENTER);
        // A starting size, not a fixed one, and no scroll pane around it. The preview is always scaled down to fit
        // the label, so it never has anything to scroll; what the viewport did do was hold the label at exactly its
        // preferred size, which pinned the photo to 700 points however much room the window had.
        _photoLabel.setPreferredSize(new Dimension(Photo.DEFAULT_MAX_DIMENSION, Photo.DEFAULT_MAX_DIMENSION));
        _photoLabel.setMinimumSize(new Dimension(120, 120));
        immutablePanel.add(_photoLabel, BorderLayout.CENTER);

        JPanel mutablePanel = new JPanel(new GridBagLayout());
        GridBagConstraints labelGBC = new GridBagConstraints();
        labelGBC.anchor = GridBagConstraints.WEST;
        GridBagConstraints valueGBC = new GridBagConstraints();
        valueGBC.weightx = 1.0;
        valueGBC.weighty = 1.0;
        valueGBC.gridwidth = GridBagConstraints.REMAINDER;
        valueGBC.fill = GridBagConstraints.HORIZONTAL;
        valueGBC.fill = GridBagConstraints.BOTH;

        JScrollPane captionScrollPane = new JScrollPane(_captionTextArea);

        JLabel captionLabel = new JLabel("Caption: ");
        captionLabel.setDisplayedMnemonic('a');
        captionLabel.setLabelFor(_captionTextArea);
        mutablePanel.add(captionLabel, labelGBC);
        mutablePanel.add(captionScrollPane, valueGBC);

        mutablePanel.add(new JLabel(), labelGBC);
        JPanel flagsPanel = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0));
        flagsPanel.add(_privateCheckBox);
        _showFacesCheckBox.setToolTipText("Outline detected faces on the preview. Click a face to name it, or " +
                "right-click for the people already tagged on this photo. F2 starts stepping through the faces with " +
                "the arrow keys, Enter opens the same menu, Escape stops. Drag a box around anybody who was missed to tag them.");
        flagsPanel.add(_showFacesCheckBox);
        flagsPanel.add(Box.createHorizontalStrut(12));
        _acceptFacesButton.setToolTipText("Confirms every proposed match on this photo at once - the amber names on " +
                "the preview - and tags the photo with those people.");
        flagsPanel.add(_acceptFacesButton);
        mutablePanel.add(flagsPanel, valueGBC);

        _categoryList.setToolTipText("Drag and drop categories from the tree to add, select and hit Delete to remove");
//        _categoryList.setFont(new Font("Arial", Font.PLAIN, 10));
        JScrollPane categoryListScrollPane = new JScrollPane(_categoryList);
        JLabel categoryListLabel = new JLabel("Categories: ");
        categoryListLabel.setDisplayedMnemonic('g');
        categoryListLabel.setLabelFor(_categoryList);
        mutablePanel.add(categoryListLabel, labelGBC);
        valueGBC.weighty = 2.0;
        mutablePanel.add(categoryListScrollPane, valueGBC);
        valueGBC.weighty = 1.0;


        JLabel photographerLabel = new JLabel("Photographer:");
        photographerLabel.setDisplayedMnemonic('P');
        photographerLabel.setLabelFor(_photographerPanel);
        mutablePanel.add(photographerLabel, labelGBC);
        mutablePanel.add(_photographerPanel, valueGBC);

        JPanel buttonPanel = new JPanel();
        buttonPanel.add(_saveButton);
        _saveButton.setMnemonic('S');
        buttonPanel.add(_deleteButton);
        _deleteButton.setMnemonic('D');
        buttonPanel.add(_scanForNewPhotosButton);
        _scanForNewPhotosButton.setMnemonic('n');
        buttonPanel.add(_renameButton);
        _renameButton.setMnemonic('R');

        mutablePanel.add(buttonPanel, valueGBC);

        enableButtons(0);
        setProposedFaces(java.util.List.of());

        // A split rather than NORTH/CENTER. NORTH grants the preview exactly its preferred height and not a pixel
        // more, so the photo stayed the same size no matter how much room this side of the window had. Now the
        // photo takes the extra space, and the divider is there to give it back to the form.
        JSplitPane splitPane = new JSplitPane(JSplitPane.VERTICAL_SPLIT, immutablePanel, mutablePanel);
        splitPane.setResizeWeight(1.0);
        startFormAtPreferredHeight(splitPane, mutablePanel);
        add(splitPane, BorderLayout.CENTER);
    }

    /**
     * Gives the form the height it asks for and the photo everything else, once.
     * <p>
     * AdminFrame sizes the window to 100 pixels tall before maximizing it, and a divider placed while it's that
     * small is clamped to nothing; the resize weight would then hand all the recovered height to the photo and
     * leave the form squashed at its minimum. So wait until there's room for both and place it properly.
     */
    private void startFormAtPreferredHeight(JSplitPane splitPane, JComponent form)
    {
        splitPane.addComponentListener(new ComponentAdapter()
        {
            @Override
            public void componentResized(ComponentEvent e)
            {
                int formHeight = form.getPreferredSize().height;
                if (_formHeightSet || splitPane.getHeight() < formHeight + _photoLabel.getMinimumSize().height)
                {
                    return;
                }
                _formHeightSet = true;
                splitPane.setDividerLocation(splitPane.getHeight() - formHeight - splitPane.getDividerSize());
            }
        });
    }

    private void enableButtons(int photoCount)
    {
        _saveButton.setEnabled(photoCount > 0);
        _deleteButton.setEnabled(photoCount > 0);
        _captionTextArea.setEnabled(photoCount == 1);
        _privateCheckBox.setEnabled(photoCount == 1);
    }

    private void addListeners()
    {
        AdminModel.getModel().addPhotoListener(new PhotoListener()
        {
            @Override
            public void selectedPhotosChanged(final java.util.List<Photo> newPhotos, java.util.List<Photo> oldPhotos)
            {
                saveCurrentPhoto(oldPhotos);

                newPhotos.replaceAll(object -> PhotoOperations.getPhotoOperations().merge(object));

                enableButtons(newPhotos.size());

                _originalCategories = null;
                _photographerPanel.refreshPhotos(newPhotos);

                if (newPhotos.size() == 1)
                {
                    final Photo photo = newPhotos.get(0);
                    AdminFrame.getFrame().setTitle("Photo Gallery: " + photo.getFilename() + " - " + photo.getWidth() + "x" + photo.getHeight());
                    _captionTextArea.setText(photo.getCaption());
                    _privateCheckBox.setSelected(photo.isPrivate());
                    _categoryListModel.setCategories(new java.util.TreeSet<>(AdminFrame.getFrame().getPhotoOperations().getInitializedCategories(photo, true)));

                    _originalCategories = new TreeSet<>(AdminFrame.getFrame().getPhotoOperations().getInitializedCategories(photo, true));
                    showThumbnail(photo);
                }
                else
                {
                    if (newPhotos.size() > 1)
                    {
                        // Show the photo the user most recently clicked or arrowed onto, rather than the first one
                        // in the list, so that each photo added to the selection is visible as it's added.
                        final Photo leadPhoto = findLeadPhoto(newPhotos);
                        AdminFrame.getFrame().setTitle("Photo Gallery: " + newPhotos.size() + " photos selected - showing " + leadPhoto.getFilename());
                        java.util.Set<Category> firstCats = AdminFrame.getFrame().getPhotoOperations().getInitializedCategories(newPhotos.get(0), true);
                        TreeSet<Category> commonCategories = new TreeSet<>(firstCats);
                        for (int i = 1; i < newPhotos.size(); i++)
                        {
                            java.util.Set<Category> cats = AdminFrame.getFrame().getPhotoOperations().getInitializedCategories(newPhotos.get(i), true);
                            commonCategories.removeIf(category -> !cats.contains(category));
                        }
                        _categoryListModel.setCategories(commonCategories);
                        _originalCategories = new TreeSet<>(commonCategories);
                        showThumbnail(leadPhoto);
                    }
                    else
                    {
                        AdminFrame.getFrame().setTitle("Photo Gallery");
                        _categoryListModel.setCategories(new TreeSet<>());
                        showThumbnail(null);
                    }
                    _captionTextArea.setText("");
                }
            }
        });

        _categoryList.addKeyListener(new KeyAdapter()
        {
            public void keyPressed(KeyEvent e)
            {
                if (e.getKeyCode() == KeyEvent.VK_DELETE)
                {
                    for (Category selectedObject : _categoryList.getSelectedValuesList())
                    {
                        _categoryListModel.removeCategory(selectedObject);
                    }
                }
            }
        });

        _saveButton.addActionListener(e -> saveCurrentPhoto());

        KeyListener nextPhotoListener = new NextPreviousKeyListener(this);

        _captionTextArea.addKeyListener(nextPhotoListener);
        _categoryList.addKeyListener(nextPhotoListener);

        AdminModel.getModel().addCategoryListener(new CategoryListener()
        {

            public void categoryChanged(Category category)
            {
            }

            public void requestAddCategory(Category category)
            {
                _categoryListModel.addCategory(category);
            }
        });

        _deleteButton.addActionListener(e ->
                PhotoDeleter.confirmAndDelete(this, new java.util.ArrayList<>(AdminModel.getModel().getCurrentPhotos())));

        _scanForNewPhotosButton.addActionListener(e -> {
            try
            {
                AdminModel.getModel().scanForNewPhotos();
            }
            catch (SystemException | PhotoManipulationException ex)
            {
                handleException(ex);
            }
        });

        _renameButton.addActionListener(e -> {
            JFrame parent = AdminFrame.getFrame();
            ImageRenamer renamer = new ImageRenamer(parent);
            renamer.setVisible(true);
        });

        _showFacesCheckBox.addActionListener(e -> {
            if (_displayedPhoto != null)
            {
                showThumbnail(_displayedPhoto);
            }
        });

        _acceptFacesButton.addActionListener(e -> saveAndAcceptProposedFaces());

        // The preview is rendered to fit the label, so now that the label can change size the image has to be built
        // again to match - otherwise dragging a divider just letterboxes the old one. Coalesced through a timer
        // because a drag fires a resize per pixel and each render decodes a JPEG.
        javax.swing.Timer resizeTimer = new javax.swing.Timer(150, e -> {
            if (_displayedPhoto != null)
            {
                showThumbnail(_displayedPhoto);
            }
        });
        resizeTimer.setRepeats(false);
        _photoLabel.addComponentListener(new ComponentAdapter()
        {
            @Override
            public void componentResized(ComponentEvent e)
            {
                resizeTimer.restart();
            }
        });

        _photoLabel.addMouseListener(new MouseAdapter()
        {
            @Override
            public void mouseClicked(MouseEvent e)
            {
                // Left-click goes straight to the name box; the popup trigger is handled below instead
                if (e.getButton() != MouseEvent.BUTTON1 || e.isPopupTrigger() || _namingDrawnBox)
                {
                    return;
                }
                PhotoFace face = findFaceAt(e.getPoint());
                if (face != null)
                {
                    // Leaves the keyboard on whatever was clicked, so that arrowing on from a face named with the
                    // mouse carries on from there rather than from wherever the keyboard had been left
                    selectFace(face);
                    _photoLabel.requestFocusInWindow();
                    assignFace(face);
                }
            }

            @Override
            public void mousePressed(MouseEvent e)
            {
                _dragStart = e.getButton() == MouseEvent.BUTTON1 && !e.isPopupTrigger() && canDrawBoxAt(e.getPoint())
                        ? e.getPoint() : null;
                if (e.getButton() == MouseEvent.BUTTON1 && !e.isPopupTrigger() && findFaceAt(e.getPoint()) == null)
                {
                    clearFaceSelection();
                    return;
                }
                maybeShowFaceMenu(e);
            }

            @Override
            public void mouseReleased(MouseEvent e)
            {
                if (_dragStart != null && e.getButton() == MouseEvent.BUTTON1)
                {
                    finishDrawingBox();
                    return;
                }
                maybeShowFaceMenu(e);
            }

            /** Which of press and release is the popup trigger is platform-specific, so both are checked. */
            private void maybeShowFaceMenu(MouseEvent e)
            {
                if (!e.isPopupTrigger())
                {
                    return;
                }
                PhotoFace face = findFaceAt(e.getPoint());
                if (face != null)
                {
                    selectFace(face);
                    _photoLabel.requestFocusInWindow();
                    showFaceMenu(face, e.getX(), e.getY());
                }
                else if (_previewSource != null)
                {
                    JPopupMenu menu = new JPopupMenu();
                    if (canDrawBoxAt(e.getPoint()))
                    {
                        JMenuItem tagItem = new JMenuItem("Tag person here...");
                        tagItem.setToolTipText("For somebody whose face wasn't detected. Dragging a box around them does the same.");
                        tagItem.addActionListener(event -> tagPersonAt(e.getPoint()));
                        menu.add(tagItem);
                        menu.addSeparator();
                    }
                    menu.add(createCopyImageItem());
                    menu.show(_photoLabel, e.getX(), e.getY());
                }
            }
        });

        _photoLabel.addMouseMotionListener(new MouseMotionAdapter()
        {
            @Override
            public void mouseDragged(MouseEvent e)
            {
                drawBoxTo(e.getPoint());
            }
        });

        installFaceNavigationKeys(nextPhotoListener);
        installLoupe();

        AdminModel.getModel().addFaceListener(new FaceListener()
        {
            @Override
            public void facesChanged()
            {
                if (_displayedPhoto != null)
                {
                    showThumbnail(_displayedPhoto);
                }
            }
        });
    }

    /**
     * The face drawn under this point in the label, or null.
     * <p>
     * The icon is centred in the label, so the click has to be shifted by the letterboxing before it means anything
     * in image coordinates.
     */
    private PhotoFace findFaceAt(java.awt.Point point)
    {
        // The zoom sits on top of other faces, so a click on it means the face it's showing, not whatever's beneath
        FaceBox selected = findSelectedBox();
        Rectangle zoom = selected == null ? null : getZoomBounds(selected);
        if (zoom != null && zoom.contains(point))
        {
            return selected.face();
        }

        Point origin = getImageOrigin();
        if (origin == null || _faceBoxes.isEmpty())
        {
            return null;
        }
        int imageX = point.x - origin.x;
        int imageY = point.y - origin.y;

        for (FaceBox box : _faceBoxes)
        {
            if (box.bounds().contains(imageX, imageY))
            {
                return box.face();
            }
        }
        return null;
    }

    /** How far the mouse has to move, in logical pixels, before a press counts as drawing a box and not a click. */
    private static final int BOX_DRAG_THRESHOLD = 6;

    /** The smallest box worth looking in, in logical pixels on each side. */
    private static final int MINIMUM_BOX_SIZE = 8;

    /** The size of a box placed by right-clicking a photo with no faces to go by, as a fraction of its short edge. */
    private static final float DEFAULT_BOX_FRACTION = 0.12f;

    /** Whether a box can be started here: on the photo, not on the zoom over it, and not with one still unnamed. */
    private boolean canDrawBoxAt(Point point)
    {
        Point origin = getImageOrigin();
        if (origin == null || _displayedPhoto == null || _displayedPhoto.getPhotoId() == null || _namingDrawnBox)
        {
            return false;
        }
        FaceBox selected = findSelectedBox();
        Rectangle zoom = selected == null ? null : getZoomBounds(selected);
        if (zoom != null && zoom.contains(point))
        {
            return false;
        }
        Icon icon = _photoLabel.getIcon();
        return new Rectangle(origin.x, origin.y, icon.getIconWidth(), icon.getIconHeight()).contains(point);
    }

    private void drawBoxTo(Point point)
    {
        if (_dragStart == null || _drawnBox == null && _dragStart.distance(point) < BOX_DRAG_THRESHOLD)
        {
            return;
        }
        Rectangle box = new Rectangle(_dragStart);
        box.add(point);
        _drawnBox = toPhotoFractions(box);
        _photoLabel.repaint();
    }

    /** Turns a rectangle in the label into fractions of the photo, cut off at its edges. Null if there's no photo. */
    private Rectangle2D.Float toPhotoFractions(Rectangle box)
    {
        Point origin = getImageOrigin();
        if (origin == null)
        {
            return null;
        }
        float width = _photoLabel.getIcon().getIconWidth();
        float height = _photoLabel.getIcon().getIconHeight();
        float left = Math.max(0, Math.min((box.x - origin.x) / width, 1));
        float top = Math.max(0, Math.min((box.y - origin.y) / height, 1));
        float right = Math.max(0, Math.min((box.x + box.width - origin.x) / width, 1));
        float bottom = Math.max(0, Math.min((box.y + box.height - origin.y) / height, 1));
        return new Rectangle2D.Float(left, top, right - left, bottom - top);
    }

    private void finishDrawingBox()
    {
        _dragStart = null;
        Icon icon = _photoLabel.getIcon();
        if (_drawnBox == null || icon == null)
        {
            _drawnBox = null;
            return;
        }
        if (_drawnBox.width * icon.getIconWidth() < MINIMUM_BOX_SIZE || _drawnBox.height * icon.getIconHeight() < MINIMUM_BOX_SIZE)
        {
            clearDrawnBox();
            return;
        }
        lookInDrawnBox();
    }

    /** The same as drawing a box, with one the size of the other faces in the photo placed around a point. */
    private void tagPersonAt(Point point)
    {
        // Asked again because the photo can have changed while the menu was up
        if (!canDrawBoxAt(point))
        {
            return;
        }
        Icon icon = _photoLabel.getIcon();
        int width = Math.round(Math.min(icon.getIconWidth(), icon.getIconHeight()) * DEFAULT_BOX_FRACTION);
        int height = width;
        if (!_faceBoxes.isEmpty())
        {
            java.util.List<Rectangle> sizes = new java.util.ArrayList<>();
            for (FaceBox box : _faceBoxes)
            {
                sizes.add(box.bounds());
            }
            sizes.sort(java.util.Comparator.comparingInt(bounds -> bounds.width * bounds.height));
            Rectangle median = sizes.get(sizes.size() / 2);
            width = Math.max(MINIMUM_BOX_SIZE, median.width);
            height = Math.max(MINIMUM_BOX_SIZE, median.height);
        }
        _drawnBox = toPhotoFractions(new Rectangle(point.x - width / 2, point.y - height / 2, width, height));
        lookInDrawnBox();
    }

    private void clearDrawnBox()
    {
        _drawnBox = null;
        _dragStart = null;
        _namingDrawnBox = false;
        _photoLabel.repaint();
    }

    /**
     * Looks for a face in the box just drawn, in the background because it reads the full-size original, and then
     * asks who it is. Moving to another photo in the meantime abandons it.
     */
    private void lookInDrawnBox()
    {
        PeopleService peopleService = AdminFrame.getFrame().getPeopleService();
        String missing = peopleService.describeMissingConfiguration();
        if (missing != null)
        {
            clearDrawnBox();
            JOptionPane.showMessageDialog(this, missing, "People category not configured", JOptionPane.WARNING_MESSAGE);
            return;
        }

        final Photo photo = _displayedPhoto;
        final Rectangle2D.Float box = _drawnBox;
        _namingDrawnBox = true;
        _photoLabel.repaint();
        Thread thread = new Thread(() -> {
            DrawnBoxLookup.Result result = null;
            RuntimeException failure = null;
            try
            {
                result = new DrawnBoxLookup(AdminFrame.getFrame().getFaceOperations(), peopleService)
                        .look(photo, box.x, box.y, box.width, box.height);
            }
            catch (RuntimeException e)
            {
                failure = e;
            }
            final DrawnBoxLookup.Result found = result;
            final RuntimeException failed = failure;
            SwingUtilities.invokeLater(() -> {
                // By identity: a different box means the photo changed and another was drawn since
                if (_drawnBox != box)
                {
                    return;
                }
                if (failed != null)
                {
                    clearDrawnBox();
                    handleException(failed);
                    return;
                }
                nameDrawnBox(photo, box, found);
            });
        }, "Drawn box lookup");
        thread.setDaemon(true);
        thread.start();
    }

    private void nameDrawnBox(Photo photo, Rectangle2D.Float box, DrawnBoxLookup.Result result)
    {
        if (result.existing() != null)
        {
            clearDrawnBox();
            selectFace(result.existing());
            assignFace(result.existing());
            return;
        }

        PeopleService peopleService = AdminFrame.getFrame().getPeopleService();
        try
        {
            if ((result.face() == null || !result.face().isClear())
                    && !AdminFrame.getFrame().getFaceOperations().isEmbeddingOptional())
            {
                JOptionPane.showMessageDialog(this, "There's no clear face in that box, and this database can't store " +
                                "one without.\nRun src/main/resources/sql/faces-schema.sql against it, then try again.",
                        "Database needs updating", JOptionPane.WARNING_MESSAGE);
                return;
            }

            if (result.face() != null)
            {
                // Shows what was found, which is also what will be saved
                _drawnBox = new Rectangle2D.Float(result.face().x(), result.face().y(), result.face().w(), result.face().h());
                _photoLabel.repaint();
            }
            FaceNameCombo combo = new FaceNameCombo(result.people());
            if (result.bestMatch() != null)
            {
                combo.setTypedName(result.bestMatch().getDescription());
            }
            String name = combo.showDialog(this, "Tag person", describeDrawnBox(result));
            Category person = name == null ? null : FaceNameCombo.resolvePerson(name, peopleService, this);
            if (person == null || !photo.equals(_displayedPhoto))
            {
                return;
            }

            // Flushed first for the same reason as in assignFaceTo
            saveCurrentPhoto();
            PhotoFace saved = peopleService.addDrawnFace(photo.getPhotoId(), box.x, box.y, box.width, box.height,
                    result.face(), person);
            keepPhotoInStepWithTags(photo, java.util.List.of(person));
            selectFace(saved);
            _zoomDismissed = true;
            // Otherwise there'd be nothing to show that it worked
            _showFacesCheckBox.setSelected(true);
            AdminModel.getModel().fireCategoryChanged(person);
            refreshAfterFaceChange();
        }
        catch (RuntimeException e)
        {
            handleException(e);
        }
        finally
        {
            clearDrawnBox();
        }
    }

    private static String describeDrawnBox(DrawnBoxLookup.Result result)
    {
        if (result.face() == null)
        {
            return "No face found here, so this won't affect matching. Who is it?";
        }
        String guess = result.bestMatch() == null ? ""
                : String.format(" Best guess: %s (%.2f).", result.bestMatch().getDescription(), result.bestScore());
        return result.face().isClear()
                ? "Found a clear face." + guess + " Who is it?"
                : "Found an unclear face, so this won't affect matching." + guess + " Who is it?";
    }

    /**
     * Where the top left of the displayed image sits in the label, or null if there's no image. Face boxes are in
     * image coordinates, so everything that turns one into a point on screen - hit testing and the selection ring -
     * goes through here.
     */
    private Point getImageOrigin()
    {
        Icon icon = _photoLabel.getIcon();
        if (icon == null)
        {
            return null;
        }
        return new Point((_photoLabel.getWidth() - icon.getIconWidth()) / 2,
                (_photoLabel.getHeight() - icon.getIconHeight()) / 2);
    }

    /**
     * Binds the keyboard onto the face overlay: F2 anywhere in the window starts, the arrow keys move between faces,
     * and Enter opens the menu that used to need a right-click.
     * <p>
     * F2 is bound on the window rather than on the preview because the preview is the one thing on this screen that
     * never had focus - the point of the keystroke is to get there from the caption, the category list or the photo
     * list without reaching for the mouse.
     */
    private void installFaceNavigationKeys(KeyListener nextPhotoListener)
    {
        getInputMap(WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(KeyEvent.VK_F2, 0), "navigateFaces");
        getActionMap().put("navigateFaces", new AbstractAction()
        {
            @Override
            public void actionPerformed(ActionEvent e)
            {
                beginFaceNavigation();
            }
        });

        _photoLabel.setFocusable(true);
        // So that a run of photos can still be worked through - F4 saves and moves on - without leaving the overlay
        _photoLabel.addKeyListener(nextPhotoListener);
        // The ring is drawn solid or dashed depending on where focus is, so it has to be redrawn when that changes
        _photoLabel.addFocusListener(new FocusAdapter()
        {
            @Override
            public void focusGained(FocusEvent e)
            {
                // The preview is in the tab cycle now that it takes focus, and a focused preview with nothing
                // ringed would look like nothing had happened, so arriving here always lands on a face
                if (findSelectedBox() == null)
                {
                    selectFace(chooseStartingFace());
                }
                _photoLabel.repaint();
            }

            @Override
            public void focusLost(FocusEvent e)
            {
                _photoLabel.repaint();
            }
        });

        bindFaceKey(KeyStroke.getKeyStroke(KeyEvent.VK_LEFT, 0), "faceLeft", () -> moveSelection(KeyEvent.VK_LEFT));
        bindFaceKey(KeyStroke.getKeyStroke(KeyEvent.VK_RIGHT, 0), "faceRight", () -> moveSelection(KeyEvent.VK_RIGHT));
        bindFaceKey(KeyStroke.getKeyStroke(KeyEvent.VK_UP, 0), "faceUp", () -> moveSelection(KeyEvent.VK_UP));
        bindFaceKey(KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, 0), "faceDown", () -> moveSelection(KeyEvent.VK_DOWN));

        // Enter and Space are what a list would do; the other two are the platform's own context-menu keystrokes
        bindFaceKey(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "faceMenu", this::showMenuForSelectedFace);
        bindFaceKey(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), "faceMenuSpace", this::showMenuForSelectedFace);
        bindFaceKey(KeyStroke.getKeyStroke(KeyEvent.VK_CONTEXT_MENU, 0), "faceMenuKey", this::showMenuForSelectedFace);
        bindFaceKey(KeyStroke.getKeyStroke(KeyEvent.VK_F10, InputEvent.SHIFT_DOWN_MASK), "faceMenuShiftF10",
                this::showMenuForSelectedFace);

        bindFaceKey(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "endFaceNavigation", this::endFaceNavigation);
    }

    private void bindFaceKey(KeyStroke keyStroke, String name, Runnable action)
    {
        _photoLabel.getInputMap(JComponent.WHEN_FOCUSED).put(keyStroke, name);
        _photoLabel.getActionMap().put(name, new AbstractAction()
        {
            @Override
            public void actionPerformed(ActionEvent e)
            {
                action.run();
            }
        });
    }

    /** The loupe's diameter, in logical pixels, when the preview has room for it. */
    private static final int LOUPE_DIAMETER = 320;

    /** The least the loupe magnifies the preview by; any less and it isn't worth having in the way. */
    private static final double MIN_LOUPE_ZOOM = 1.5;

    /** The most it magnifies the original by, in screen pixels per original pixel. */
    private static final double MAX_LOUPE_SCALE = 8.0;

    /** How much one notch of the scroll wheel changes the magnification by. */
    private static final double LOUPE_WHEEL_STEP = 1.15;

    /** Room left around the lens for its shadow and outline when repainting just the part of the label it covers. */
    private static final int LOUPE_PAINT_MARGIN = 8;

    /**
     * Holding Option over the preview brings up a magnifier centred on the pointer, cut from the full-size original
     * rather than the resized copy the preview shows; the scroll wheel changes how far in it goes.
     * <p>
     * Option was chosen because it does nothing on its own in any of the fields focus is usually in - the caption,
     * the category list - so the loupe works without first clicking on the photo, and a click would have meant a
     * face. Key events only go to the focused component, so a key dispatcher watches for Option instead; the mouse
     * events' own modifier state then corrects anything missed, like a release that happened in another window.
     */
    private void installLoupe()
    {
        MouseAdapter mouse = new MouseAdapter()
        {
            @Override
            public void mouseEntered(MouseEvent e)
            {
                moveLoupe(e.getPoint(), e.isAltDown());
            }

            @Override
            public void mouseMoved(MouseEvent e)
            {
                moveLoupe(e.getPoint(), e.isAltDown());
            }

            @Override
            public void mouseDragged(MouseEvent e)
            {
                moveLoupe(e.getPoint(), e.isAltDown());
            }

            @Override
            public void mouseExited(MouseEvent e)
            {
                moveLoupe(null, false);
            }

            @Override
            public void mouseWheelMoved(MouseWheelEvent e)
            {
                if (_loupeActive)
                {
                    adjustLoupeScale(Math.pow(LOUPE_WHEEL_STEP, -e.getPreciseWheelRotation()));
                }
                else
                {
                    // A component with a wheel listener swallows the wheel for everything above it, so pass it on
                    Container parent = _photoLabel.getParent();
                    if (parent != null)
                    {
                        parent.dispatchEvent(SwingUtilities.convertMouseEvent(_photoLabel, e, parent));
                    }
                }
            }
        };
        _photoLabel.addMouseListener(mouse);
        _photoLabel.addMouseMotionListener(mouse);
        _photoLabel.addMouseWheelListener(mouse);

        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(e -> {
            if (e.getKeyCode() == KeyEvent.VK_ALT)
            {
                if (e.getID() == KeyEvent.KEY_PRESSED && _loupePoint != null && _photoLabel.isShowing())
                {
                    setLoupeActive(true);
                }
                else if (e.getID() == KeyEvent.KEY_RELEASED)
                {
                    setLoupeActive(false);
                }
            }
            // Never consumed: Option still means whatever else it means to the focused component
            return false;
        });
    }

    private void moveLoupe(Point point, boolean altDown)
    {
        Point old = _loupePoint;
        _loupePoint = point;
        if (_loupeActive && altDown && point != null)
        {
            repaintLoupe(old);
            repaintLoupe(point);
        }
        else
        {
            // Turning off repaints where the lens is now, which isn't where it was drawn if the pointer moved too
            if (_loupeActive)
            {
                repaintLoupe(old);
            }
            setLoupeActive(altDown && point != null);
        }
    }

    private void setLoupeActive(boolean active)
    {
        if (active && (_displayedPhoto == null || _photoLabel.getIcon() == null))
        {
            active = false;
        }
        if (active == _loupeActive)
        {
            return;
        }
        _loupeActive = active;
        if (active)
        {
            ensureOriginalLoaded();
        }
        // The lens is the pointer while it's up; an arrow in the middle of it would cover what it's there to show
        _photoLabel.setCursor(active ? getBlankCursor() : null);
        repaintLoupe(_loupePoint);
    }

    private void adjustLoupeScale(double factor)
    {
        Icon icon = _photoLabel.getIcon();
        if (icon == null)
        {
            return;
        }
        // The floor is in terms of the preview, so it's turned into a scale here; the ceiling wins on a photo so
        // small that the two cross
        double minScale = MIN_LOUPE_ZOOM / getActualPixelsZoom(icon);
        _loupeScale = Math.min(MAX_LOUPE_SCALE, Math.max(minScale, _loupeScale * factor));
        repaintLoupe(_loupePoint);
    }

    /** Starts reading the displayed photo's original in the background, unless it's already loaded or loading. */
    private void ensureOriginalLoaded()
    {
        final Photo photo = _displayedPhoto;
        if (photo == null || photo.equals(_originalFor))
        {
            return;
        }
        _originalFor = photo;
        Thread thread = new Thread(() -> {
            BufferedImage image = null;
            try
            {
                File file = new File(PhotoOperations.getPhotoOperations().toURI(photo.getOriginalDimensions().getURI()));
                image = ImageIO.read(file);
            }
            catch (IOException | RuntimeException e)
            {
                // Not worth a dialog: the loupe carries on from the resized copy, and says so
                System.err.println("Couldn't read the original of " + photo.getFilename() + " for the loupe: " + e);
            }
            final BufferedImage loaded = image;
            SwingUtilities.invokeLater(() -> {
                // Ignore a load that finished after the photo changed
                if (photo.equals(_originalFor))
                {
                    _original = loaded;
                    _originalFailed = loaded == null;
                    repaintLoupe(_loupePoint);
                }
            });
        }, "Loupe original loader");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * How much the preview has to be magnified for the original to show at actual pixels - one pixel of the
     * original per pixel of the screen.
     */
    private double getActualPixelsZoom(Icon icon)
    {
        int originalWidth = _displayedPhoto == null ? 0 : _displayedPhoto.getWidth();
        if (originalWidth <= 0 && _previewSource != null)
        {
            originalWidth = _previewSource.getWidth();
        }
        double deviceScale = HiDpi.getDeviceScale(_photoLabel);
        return originalWidth / (icon.getIconWidth() * deviceScale);
    }

    /** How much the loupe magnifies the preview by right now. */
    private double getLoupeZoom(Icon icon)
    {
        return Math.max(MIN_LOUPE_ZOOM, _loupeScale * getActualPixelsZoom(icon));
    }

    private int getLoupeDiameter()
    {
        int room = (int) (Math.min(_photoLabel.getWidth(), _photoLabel.getHeight()) * 0.6);
        return Math.max(120, Math.min(LOUPE_DIAMETER, room));
    }

    private void repaintLoupe(Point point)
    {
        if (point == null)
        {
            return;
        }
        int diameter = getLoupeDiameter();
        Rectangle bounds = new Rectangle(point.x - diameter / 2, point.y - diameter / 2, diameter, diameter);
        bounds.grow(LOUPE_PAINT_MARGIN, LOUPE_PAINT_MARGIN);
        _photoLabel.repaint(bounds);
    }

    private static Cursor _blankCursor = null;

    private static Cursor getBlankCursor()
    {
        if (_blankCursor == null)
        {
            BufferedImage empty = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
            _blankCursor = Toolkit.getDefaultToolkit().createCustomCursor(empty, new Point(0, 0), "blank");
        }
        return _blankCursor;
    }

    /**
     * Moves the keyboard onto the preview and picks a face to start from.
     * <p>
     * Switching the overlay on is part of the keystroke rather than a precondition for it: asking for the faces with
     * them hidden means the same thing as asking to see them, and the selection is made once the redraw lands.
     */
    private void beginFaceNavigation()
    {
        if (_displayedPhoto == null)
        {
            return;
        }
        if (!_photoLabel.isFocusOwner())
        {
            _focusBeforeFaceNavigation = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
        }

        if (!_showFacesCheckBox.isSelected())
        {
            _selectFaceWhenLoaded = true;
            _showFacesCheckBox.setSelected(true);
            showThumbnail(_displayedPhoto);
            return;
        }

        if (_faceBoxes.isEmpty())
        {
            Toolkit.getDefaultToolkit().beep();
            return;
        }
        _photoLabel.requestFocusInWindow();
        if (findSelectedBox() == null)
        {
            selectFace(chooseStartingFace());
        }
        else
        {
            _photoLabel.repaint();
        }
    }

    /** Gives focus back to whatever the F2 was pressed from, and takes the ring off the preview. */
    private void endFaceNavigation()
    {
        _selectedFaceId = null;
        _photoLabel.repaint();
        Component previous = _focusBeforeFaceNavigation;
        _focusBeforeFaceNavigation = null;
        if (previous != null && previous.isShowing())
        {
            previous.requestFocusInWindow();
        }
    }

    /**
     * The face to land on when navigation starts: the first one that still needs a decision, in reading order,
     * falling back to the first face on the photo.
     * <p>
     * Confirmed and ignored faces are already settled, so starting on one would mean arrowing past it every time.
     */
    private PhotoFace chooseStartingFace()
    {
        java.util.List<FaceBox> ordered = inReadingOrder();
        for (FaceBox box : ordered)
        {
            PhotoFace face = box.face();
            if (!face.isIgnored() && !face.isConfirmed())
            {
                return face;
            }
        }
        return ordered.isEmpty() ? null : ordered.get(0).face();
    }

    /**
     * Takes the ring and the zoom off, for a click on the photo away from any face. Focus stays on the preview, so
     * the arrow keys pick up again from the first undecided face.
     */
    private void clearFaceSelection()
    {
        selectFace(null);
    }

    /** Puts the keyboard on this face and draws it as selected. Pass null to clear. */
    private void selectFace(PhotoFace face)
    {
        _selectedFaceId = face == null ? null : face.getFaceId();
        _zoomDismissed = false;
        _photoLabel.repaint();
    }

    /** The box for the selected face in the current layout, or null if there isn't one any more. */
    private FaceBox findSelectedBox()
    {
        if (_selectedFaceId == null)
        {
            return null;
        }
        for (FaceBox box : _faceBoxes)
        {
            if (_selectedFaceId.equals(box.face().getFaceId()))
            {
                return box;
            }
        }
        return null;
    }

    /**
     * Puts the keyboard back on the right face once a redraw has replaced the boxes.
     * <p>
     * Every face change redraws the preview, so without this, naming a face would drop the selection and the next
     * arrow key would start over. Moving to another photo while the preview has focus lands on that photo's first
     * undecided face, so that a run of photos can be worked through without pressing F2 again each time.
     */
    private void restoreFaceSelection()
    {
        boolean startRequested = _selectFaceWhenLoaded;
        _selectFaceWhenLoaded = false;

        if (findSelectedBox() == null)
        {
            _selectedFaceId = null;
            if (startRequested || _photoLabel.isFocusOwner())
            {
                PhotoFace face = chooseStartingFace();
                _selectedFaceId = face == null ? null : face.getFaceId();
            }
        }
        if (startRequested)
        {
            if (_faceBoxes.isEmpty())
            {
                Toolkit.getDefaultToolkit().beep();
            }
            else
            {
                _photoLabel.requestFocusInWindow();
            }
        }
        _photoLabel.repaint();
    }

    /**
     * Moves the selection to the nearest face in the direction pressed.
     * <p>
     * Nearest is measured from box centre to box centre, with sideways distance counted double, so that left and
     * right prefer the next face along a row of people rather than one that happens to be a little closer but well
     * above or below. Left and right fall back to the next face in reading order when there's nothing further out in
     * that direction, which is what makes every face reachable however they're arranged.
     */
    private void moveSelection(int keyCode)
    {
        if (_faceBoxes.isEmpty())
        {
            return;
        }
        FaceBox from = findSelectedBox();
        if (from == null)
        {
            selectFace(chooseStartingFace());
            return;
        }

        Point origin = centreOf(from);
        FaceBox best = null;
        long bestScore = Long.MAX_VALUE;
        for (FaceBox box : _faceBoxes)
        {
            if (box == from)
            {
                continue;
            }
            Point candidate = centreOf(box);
            long alongAxis;
            long acrossAxis;
            switch (keyCode)
            {
                case KeyEvent.VK_LEFT -> { alongAxis = origin.x - candidate.x; acrossAxis = Math.abs(candidate.y - origin.y); }
                case KeyEvent.VK_RIGHT -> { alongAxis = candidate.x - origin.x; acrossAxis = Math.abs(candidate.y - origin.y); }
                case KeyEvent.VK_UP -> { alongAxis = origin.y - candidate.y; acrossAxis = Math.abs(candidate.x - origin.x); }
                default -> { alongAxis = candidate.y - origin.y; acrossAxis = Math.abs(candidate.x - origin.x); }
            }
            if (alongAxis <= 0)
            {
                continue;
            }
            long score = alongAxis + 2 * acrossAxis;
            if (score < bestScore)
            {
                bestScore = score;
                best = box;
            }
        }

        if (best == null && (keyCode == KeyEvent.VK_LEFT || keyCode == KeyEvent.VK_RIGHT))
        {
            best = stepInReadingOrder(from, keyCode == KeyEvent.VK_RIGHT ? 1 : -1);
        }
        if (best != null)
        {
            selectFace(best.face());
        }
    }

    /** The face one place along in reading order, wrapping round at the ends. */
    private FaceBox stepInReadingOrder(FaceBox from, int step)
    {
        java.util.List<FaceBox> ordered = inReadingOrder();
        int index = ordered.indexOf(from);
        if (index < 0)
        {
            return null;
        }
        int next = (index + step + ordered.size()) % ordered.size();
        return ordered.get(next);
    }

    /** The faces sorted top to bottom, then left to right. */
    private java.util.List<FaceBox> inReadingOrder()
    {
        java.util.List<FaceBox> ordered = new java.util.ArrayList<>(_faceBoxes);
        ordered.sort(java.util.Comparator.<FaceBox>comparingInt(box -> centreOf(box).y)
                .thenComparingInt(box -> centreOf(box).x));
        return ordered;
    }

    private static Point centreOf(FaceBox box)
    {
        Rectangle bounds = box.bounds();
        return new Point(bounds.x + bounds.width / 2, bounds.y + bounds.height / 2);
    }

    /** Opens the face menu on the selected face - the keyboard's way in to what right-clicking offers. */
    private void showMenuForSelectedFace()
    {
        FaceBox box = findSelectedBox();
        Point origin = getImageOrigin();
        if (box == null || origin == null)
        {
            return;
        }
        // Just below the box, where a menu opened by a right-click inside it would have appeared
        showFaceMenu(box.face(), origin.x + box.bounds().x, origin.y + box.bounds().y + box.bounds().height);
    }

    /**
     * Copies the photo to the clipboard as the resized copy the preview was scaled from - 1400 or 2100 pixels on
     * the long edge, without the face outlines, which were only ever drawn onto the preview.
     */
    private JMenuItem createCopyImageItem()
    {
        JMenuItem item = new JMenuItem("Copy Image");
        item.addActionListener(e -> {
            BufferedImage image = _previewSource;
            if (image == null)
            {
                return;
            }
            try
            {
                ByteArrayOutputStream png = new ByteArrayOutputStream();
                ImageIO.write(image, "png", png);
                Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new PngSelection(png.toByteArray()), null);
            }
            catch (IOException | IllegalStateException ex)
            {
                handleException(ex);
            }
        });
        return item;
    }

    /**
     * A PNG on the clipboard, handed over as encoded bytes rather than as a java.awt.Image.
     * <p>
     * DataFlavor.imageFlavor is what you'd reach for, and on macOS it's broken: the JDK writes TIFF bytes under the
     * pasteboard's PNG type, so anything that believes the label - Google Docs, any browser - rejects the paste as
     * an invalid image, and some apps fall back to a posterized conversion. Offering only real PNG bytes under the
     * native PNG type fixes that, and macOS derives correct JPEG and TIFF versions from it for apps that want those.
     */
    private record PngSelection(byte[] png) implements java.awt.datatransfer.Transferable
    {
        private static final java.awt.datatransfer.DataFlavor PNG_FLAVOR = createPngFlavor();

        private static java.awt.datatransfer.DataFlavor createPngFlavor()
        {
            // An InputStream flavor reaches the pasteboard as the bytes it supplies, untouched, once it's mapped
            // onto the native type
            java.awt.datatransfer.DataFlavor flavor = new java.awt.datatransfer.DataFlavor("image/png;class=java.io.InputStream", "PNG image");
            if (java.awt.datatransfer.SystemFlavorMap.getDefaultFlavorMap() instanceof java.awt.datatransfer.SystemFlavorMap map)
            {
                map.addUnencodedNativeForFlavor(flavor, "PNG");
                map.addFlavorForUnencodedNative("PNG", flavor);
            }
            return flavor;
        }

        @Override
        public java.awt.datatransfer.DataFlavor[] getTransferDataFlavors()
        {
            return new java.awt.datatransfer.DataFlavor[]{PNG_FLAVOR};
        }

        @Override
        public boolean isDataFlavorSupported(java.awt.datatransfer.DataFlavor flavor)
        {
            return PNG_FLAVOR.equals(flavor);
        }

        @Override
        public Object getTransferData(java.awt.datatransfer.DataFlavor flavor)
                throws java.awt.datatransfer.UnsupportedFlavorException
        {
            if (!isDataFlavorSupported(flavor))
            {
                throw new java.awt.datatransfer.UnsupportedFlavorException(flavor);
            }
            // A fresh stream each time, since the system may ask more than once
            return new ByteArrayInputStream(png);
        }
    }

    /**
     * Shows the face menu at a point in the label, from a click or from the keyboard.
     * <p>
     * The popup takes focus while it's up, so it's handed back to the preview afterwards - otherwise choosing an
     * item with the keyboard would end face navigation as a side effect of using it.
     */
    private void showFaceMenu(PhotoFace face, int x, int y)
    {
        JPopupMenu menu = buildFaceMenu(face);
        if (_previewSource != null)
        {
            menu.addSeparator();
            menu.add(createCopyImageItem());
        }
        menu.addPopupMenuListener(new javax.swing.event.PopupMenuListener()
        {
            @Override
            public void popupMenuWillBecomeVisible(javax.swing.event.PopupMenuEvent e)
            {
                _faceInteractionActive = true;
                _photoLabel.repaint();
            }

            @Override
            public void popupMenuWillBecomeInvisible(javax.swing.event.PopupMenuEvent e)
            {
                _faceInteractionActive = false;
                _photoLabel.repaint();
                SwingUtilities.invokeLater(() -> _photoLabel.requestFocusInWindow());
            }

            @Override
            public void popupMenuCanceled(javax.swing.event.PopupMenuEvent e)
            {
                // Clicking outside a menu closes it, and on some look and feels the click is used up doing so and
                // never reaches the preview. Act on it here so one click on bare photo clears everything; Escape
                // cancels too, but it isn't a mouse event, so it leaves the selection alone.
                if (EventQueue.getCurrentEvent() instanceof MouseEvent mouse && mouse.getID() == MouseEvent.MOUSE_PRESSED)
                {
                    Point point = SwingUtilities.convertPoint(mouse.getComponent(), mouse.getPoint(), _photoLabel);
                    if (_photoLabel.contains(point) && findFaceAt(point) == null)
                    {
                        SwingUtilities.invokeLater(PhotoInfoPanel.this::clearFaceSelection);
                    }
                }
            }
        });
        menu.show(_photoLabel, x, y);
    }

    /**
     * Returns the element of the selection that the user most recently clicked or arrowed onto, falling back to the
     * first one. The list has already been merged, so we look up the equal element rather than using the model's
     * reference directly.
     */
    private Photo findLeadPhoto(java.util.List<Photo> photos)
    {
        Photo leadPhoto = AdminModel.getModel().getLeadPhoto();
        int index = leadPhoto == null ? -1 : photos.indexOf(leadPhoto);
        return index >= 0 ? photos.get(index) : photos.get(0);
    }

    /**
     * Loads and displays the given photo in the background. Pass null to clear the image. Must be called on the EDT.
     */
    private void showThumbnail(final Photo photo)
    {
        final int generation = ++_thumbnailGeneration;
        if (photo == null || !photo.equals(_displayedPhoto))
        {
            // A different photo, so the face the keyboard was on has gone with it. The same photo redrawn - after a
            // resize, or after a face was named - keeps the selection, which is re-resolved once the boxes are back.
            _selectedFaceId = null;
            _zoomDismissed = false;
            clearDrawnBox();
            _original = null;
            _originalFor = null;
            _originalFailed = false;
        }
        _displayedPhoto = photo;
        _faceBoxes = java.util.List.of();
        setProposedFaces(java.util.List.of());

        if (photo == null)
        {
            _photoLabel.setIcon(null);
            _cleanPreview = null;
            _previewSource = null;
            return;
        }

        final boolean showFaces = _showFacesCheckBox.isSelected();
        // Both are read here because the EDT owns them, and the worker below needs to know how many device pixels
        // the label really covers before it decides how big to render. Before the first layout there's no size to
        // read, so start from the preferred one and let the resize listener re-render at the real one.
        Dimension size = _photoLabel.getSize();
        final Dimension labelSize = size.width > 0 && size.height > 0 ? size : _photoLabel.getPreferredSize();
        final double deviceScale = HiDpi.getDeviceScale(_photoLabel);

        Runnable r = () -> {
            Icon thumbnail = null;
            BufferedImage clean = null;
            BufferedImage source = null;
            java.util.List<FaceBox> boxes = java.util.List.of();
            // Loaded whether or not the overlay is switched on, because the accept button has to know about the
            // proposals either way - otherwise turning "Show faces" off would quietly hide what there is to accept.
            java.util.List<PhotoFace> faces = loadFaces(photo);
            java.util.List<PhotoFace> proposals = findProposedFaces(faces);
            try
            {
                photo.ensureAllResized();
                Preview preview = createPreview(photo, labelSize, deviceScale);
                BufferedImage scaled = preview.image();
                Dimension logicalSize = preview.logicalSize();
                clean = scaled;
                source = preview.source();
                if (showFaces)
                {
                    // Laid out in logical pixels so that a click maps straight back onto a box, then drawn through
                    // a scaled transform so the outlines and names come out at the panel's real resolution.
                    boxes = layOutFaces(faces, logicalSize.width, logicalSize.height);
                    if (!boxes.isEmpty())
                    {
                        // Drawn onto a copy, so the untouched one is still there to show the selected face from
                        scaled = copyOf(clean);
                        drawFaceBoxes(scaled, boxes, (double) scaled.getWidth() / logicalSize.width);
                    }
                }
                thumbnail = HiDpi.createIcon(scaled, logicalSize.width, logicalSize.height);
            }
            catch (IOException | PhotoManipulationException e)
            {
                handleException(e);
            }

            final Icon icon = thumbnail;
            final BufferedImage loadedClean = clean;
            final BufferedImage loadedSource = source;
            final java.util.List<FaceBox> loadedBoxes = boxes;
            SwingUtilities.invokeLater(() -> {
                // Ignore a load that finished after the selection moved on
                if (generation == _thumbnailGeneration)
                {
                    _photoLabel.setIcon(icon);
                    _cleanPreview = loadedClean;
                    _previewSource = loadedSource;
                    _faceBoxes = loadedBoxes;
                    setProposedFaces(proposals);
                    restoreFaceSelection();
                }
            });
        };
        new Thread(r).start();
    }

    /**
     * The faces on this photo, or nothing at all if face data isn't available - the tables are created by hand, so
     * a missing schema has to leave the rest of this panel working.
     */
    private java.util.List<PhotoFace> loadFaces(Photo photo)
    {
        if (photo.getPhotoId() == null)
        {
            return java.util.List.of();
        }
        try
        {
            return AdminFrame.getFrame().getFaceOperations().getFacesForPhoto(photo.getPhotoId());
        }
        catch (RuntimeException e)
        {
            return java.util.List.of();
        }
    }

    /** The proposals among these faces: somebody has been matched, but no human has confirmed it. */
    private java.util.List<PhotoFace> findProposedFaces(java.util.List<PhotoFace> faces)
    {
        java.util.List<PhotoFace> proposals = new java.util.ArrayList<>();
        for (PhotoFace face : faces)
        {
            if (face.getPersonCategory() != null && !face.isConfirmed() && !face.isIgnored())
            {
                proposals.add(face);
            }
        }
        return proposals;
    }

    /** Points the accept button at this photo's proposals, with the count on it so the offer is visible. */
    private void setProposedFaces(java.util.List<PhotoFace> proposals)
    {
        _proposedFaces = proposals;
        int count = proposals.size();
        _acceptFacesButton.setEnabled(count > 0);
        _acceptFacesButton.setText(count == 0
                ? "Accept face matches"
                : "Accept " + count + " face match" + (count == 1 ? "" : "es"));
    }

    /**
     * Saves the pending edits, then confirms every proposal on the displayed photo in one go, each as whoever it was
     * proposed as.
     * <p>
     * A photo's worth of matches is the natural unit to accept: propagation allows one person per photo, so the
     * proposals here are for different people who were all at the same moment, and the evidence for all of them is
     * the overlay directly above the button. What it saves is a right-click and a menu item per face.
     * <p>
     * Saving is part of the same call so that F4 - save and move on - can accept as it goes without saving twice.
     */
    void saveAndAcceptProposedFaces()
    {
        java.util.List<PhotoFace> proposals = _proposedFaces;
        Photo photo = _displayedPhoto;

        // Confirming tags the photo, so flush whatever's pending in this panel first rather than having the
        // category list reloaded out from under unsaved edits.
        saveCurrentPhoto();
        if (proposals.isEmpty() || photo == null)
        {
            return;
        }

        AdminFrame.getFrame().getPeopleService().assignProposedFaces(proposals);

        java.util.List<Category> people = new java.util.ArrayList<>();
        for (PhotoFace face : proposals)
        {
            people.add(face.getPersonCategory());
        }
        keepPhotoInStepWithTags(photo, people);
        for (Category person : people)
        {
            AdminModel.getModel().fireCategoryChanged(person);
        }
        refreshAfterFaceChange();
    }

    /** Turns each face's normalized box into pixel coordinates in the displayed image. */
    private java.util.List<FaceBox> layOutFaces(java.util.List<PhotoFace> faces, int width, int height)
    {
        java.util.List<FaceBox> boxes = new java.util.ArrayList<>();
        for (PhotoFace face : faces)
        {
            int x = Math.round(face.getX() * width);
            int y = Math.round(face.getY() * height);
            int faceWidth = Math.max(1, Math.round(face.getW() * width));
            int faceHeight = Math.max(1, Math.round(face.getH() * height));
            boxes.add(new FaceBox(face, new Rectangle(x, y, faceWidth, faceHeight)));
        }
        return boxes;
    }

    /**
     * Outlines every face on the preview: named and confirmed in green, proposed in amber, unmatched in red with a
     * question mark, and the ones marked as nobody in grey. Doubles as a check on detection quality while editing
     * photos normally.
     * <p>
     * Ignored faces are drawn rather than hidden because this is the only place they still appear, and so the only
     * place the decision can be taken back.
     * <p>
     * In a crowded group shot there's rarely room above every face for its name, and a name dropped straight above
     * one face lands on the face behind it. So every outline goes down first, and then each name is placed wherever
     * around its own box covers the least of the other faces and the names already placed.
     */
    private void drawFaceBoxes(BufferedImage image, java.util.List<FaceBox> boxes, double overlayScale)
    {
        Graphics2D graphics = image.createGraphics();
        try
        {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            graphics.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
            // The boxes are in logical pixels, so everything below - including the stroke width and the font - is
            // written as though the image were that size and comes out at full resolution instead of being blown up.
            graphics.scale(overlayScale, overlayScale);
            graphics.setFont(graphics.getFont().deriveFont(Font.BOLD, 12f));
            FontMetrics metrics = graphics.getFontMetrics();

            for (FaceBox box : boxes)
            {
                drawFaceOutline(graphics, box);
            }

            java.util.List<String> labels = new java.util.ArrayList<>();
            for (FaceBox box : boxes)
            {
                labels.add(faceLabel(box.face()));
            }
            int logicalWidth = (int) Math.round(image.getWidth() / overlayScale);
            int logicalHeight = (int) Math.round(image.getHeight() / overlayScale);
            java.util.List<Rectangle> placements = placeLabels(boxes, labels, metrics, logicalWidth, logicalHeight);

            for (int i = 0; i < boxes.size(); i++)
            {
                Rectangle tag = placements.get(i);
                graphics.setColor(faceColor(boxes.get(i).face()));
                graphics.fillRect(tag.x, tag.y, tag.width, tag.height);
                graphics.setColor(Color.BLACK);
                graphics.drawString(labels.get(i), tag.x + 3, tag.y + metrics.getAscent());
            }
        }
        finally
        {
            graphics.dispose();
        }
    }

    /** One face's outline, in the colour that says how settled it is. */
    private static void drawFaceOutline(Graphics2D graphics, FaceBox box)
    {
        Rectangle bounds = box.bounds();
        // In logical units, so this is 3 device pixels of crisp line on a retina screen rather than 2 fat ones
        // Dashed when there's no usable face in it, so it was drawn by hand and plays no part in matching
        graphics.setStroke(box.face().isRecognisable()
                ? new BasicStroke(1.5f)
                : new BasicStroke(1.5f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, new float[]{5f, 4f}, 0f));
        graphics.setColor(faceColor(box.face()));
        graphics.drawRect(bounds.x, bounds.y, bounds.width, bounds.height);
    }

    private static Color faceColor(PhotoFace face)
    {
        if (face.isIgnored())
        {
            return new Color(150, 150, 150);
        }
        if (face.getPersonCategory() == null)
        {
            return new Color(220, 60, 60);
        }
        return face.isConfirmed() ? new Color(60, 190, 90) : new Color(240, 180, 40);
    }

    private static String faceLabel(PhotoFace face)
    {
        if (face.isIgnored())
        {
            return "nobody";
        }
        if (face.getPersonCategory() == null)
        {
            return "?";
        }
        if (face.isConfirmed())
        {
            return face.getPersonCategory().getDescription();
        }
        return face.getPersonCategory().getDescription() +
                (face.getMatchScore() == null ? "?" : String.format(" %.2f?", face.getMatchScore()));
    }

    /**
     * Chooses where each face's name goes: above or below its box at either end or the middle, or beside it,
     * whichever covers the least. Covering another face costs the most, since hiding a face is what makes the
     * overlay useless; covering a name already placed costs a little less; covering its own face is cheapest, and
     * only happens when it's pushed there by the edge of the photo. Ties go to the earlier position in the list, so
     * an uncrowded face gets its name above it on the left, as it always did.
     * <p>
     * Names are settled from the top of the photo down. It's greedy rather than optimal, but the face boxes are all
     * known from the start, so it's only names avoiding names that depends on the order.
     */
    private static java.util.List<Rectangle> placeLabels(java.util.List<FaceBox> boxes, java.util.List<String> labels,
                                                         FontMetrics metrics, int width, int height)
    {
        int textHeight = metrics.getHeight();
        Rectangle[] placed = new Rectangle[boxes.size()];
        java.util.List<Integer> order = new java.util.ArrayList<>();
        for (int i = 0; i < boxes.size(); i++)
        {
            order.add(i);
        }
        order.sort(java.util.Comparator.comparingInt(i -> boxes.get(i).bounds().y));

        java.util.List<Rectangle> taken = new java.util.ArrayList<>();
        for (int index : order)
        {
            Rectangle b = boxes.get(index).bounds();
            int textWidth = metrics.stringWidth(labels.get(index)) + 6;
            int above = b.y - textHeight - 1;
            int below = b.y + b.height + 1;
            int left = b.x;
            int right = b.x + b.width - textWidth;
            int middle = b.x + (b.width - textWidth) / 2;
            int[][] candidates = {
                    {left, above}, {right, above}, {middle, above},
                    {left, below}, {right, below}, {middle, below},
                    {b.x + b.width + 2, b.y}, {b.x - textWidth - 2, b.y},
                    {b.x + b.width + 2, b.y + b.height - textHeight}, {b.x - textWidth - 2, b.y + b.height - textHeight},
            };

            Rectangle best = null;
            long bestCost = Long.MAX_VALUE;
            for (int k = 0; k < candidates.length; k++)
            {
                int x = Math.max(0, Math.min(candidates[k][0], width - textWidth));
                int y = Math.max(0, Math.min(candidates[k][1], height - textHeight));
                Rectangle tag = new Rectangle(x, y, textWidth, textHeight);

                long cost = k;
                for (int j = 0; j < boxes.size(); j++)
                {
                    // Grown by the stroke, so that sitting on top of another face's outline counts as covering it
                    Rectangle face = new Rectangle(boxes.get(j).bounds());
                    face.grow(1, 1);
                    cost += (j == index ? 4L : 20L) * overlapArea(tag, face);
                }
                for (Rectangle other : taken)
                {
                    cost += 10L * overlapArea(tag, other);
                }
                if (cost < bestCost)
                {
                    bestCost = cost;
                    best = tag;
                }
            }
            placed[index] = best;
            taken.add(best);
        }
        return java.util.Arrays.asList(placed);
    }

    private static long overlapArea(Rectangle a, Rectangle b)
    {
        Rectangle overlap = a.intersection(b);
        return overlap.isEmpty() ? 0 : (long) overlap.width * overlap.height;
    }

    /** How far past the face's own box the zoom reaches on each side, as a fraction of the box. */
    private static final float ZOOM_MARGIN = 0.35f;

    /** The long edge of the zoom, in logical pixels. */
    private static final int ZOOM_SIZE = 200;

    /** The part of the source image the zoom on this face shows: the box, and a bit around it for context. */
    private static Rectangle getZoomSourceRect(PhotoFace face, BufferedImage source)
    {
        int imageWidth = source.getWidth();
        int imageHeight = source.getHeight();
        // Normalized against the original, and every resized variant is a uniform scale of it
        float marginX = face.getW() * ZOOM_MARGIN;
        float marginY = face.getH() * ZOOM_MARGIN;
        int left = Math.max(0, Math.round((face.getX() - marginX) * imageWidth));
        int top = Math.max(0, Math.round((face.getY() - marginY) * imageHeight));
        int right = Math.min(imageWidth, Math.round((face.getX() + face.getW() + marginX) * imageWidth));
        int bottom = Math.min(imageHeight, Math.round((face.getY() + face.getH() + marginY) * imageHeight));
        return new Rectangle(left, top, Math.max(1, right - left), Math.max(1, bottom - top));
    }

    /** The zoom's picture size in logical pixels, keeping the shape of the region it shows. */
    private static Dimension getZoomImageSize(Rectangle sourceRect, int maxSize)
    {
        double scale = (double) maxSize / Math.max(sourceRect.width, sourceRect.height);
        return new Dimension(Math.max(1, (int) Math.round(sourceRect.width * scale)),
                Math.max(1, (int) Math.round(sourceRect.height * scale)));
    }

    /**
     * Where the zoom on the selected face goes in the label, including the name strip under it, or null if it
     * shouldn't be shown.
     * <p>
     * It goes beside the face - right if there's room, then left, below, above - so that it never covers the face
     * it's a zoom of. It's left off when the face is already about as big on screen as the zoom would make it, and
     * once the face has been named, and whenever the preview doesn't have focus, so that a face left selected doesn't keep a panel over the photo
     * while the caption is being typed. A menu or dialog about the face counts as having focus.
     */
    private Rectangle getZoomBounds(FaceBox box)
    {
        Point origin = getImageOrigin();
        if (origin == null || _previewSource == null || _zoomDismissed
                || !(_photoLabel.isFocusOwner() || _faceInteractionActive))
        {
            return null;
        }
        Rectangle sourceRect = getZoomSourceRect(box.face(), _previewSource);
        int maxSize = Math.min(ZOOM_SIZE, Math.min(_photoLabel.getWidth(), _photoLabel.getHeight()) / 2);
        Dimension image = getZoomImageSize(sourceRect, maxSize);
        Rectangle bounds = box.bounds();
        if (bounds.width * (1 + 2 * ZOOM_MARGIN) >= image.width * 0.75)
        {
            return null;
        }

        int captionHeight = _photoLabel.getFontMetrics(getZoomCaptionFont()).getHeight() + 2;
        int width = image.width;
        int height = image.height + captionHeight;
        int gap = 10;
        Rectangle face = new Rectangle(origin.x + bounds.x, origin.y + bounds.y, bounds.width, bounds.height);
        int centreX = face.x + (face.width - width) / 2;
        int centreY = face.y + (face.height - height) / 2;
        int[][] candidates = {
                {face.x + face.width + gap, centreY},
                {face.x - gap - width, centreY},
                {centreX, face.y + face.height + gap},
                {centreX, face.y - gap - height},
        };

        Rectangle visible = new Rectangle(0, 0, _photoLabel.getWidth(), _photoLabel.getHeight());
        Rectangle fallback = null;
        for (int[] candidate : candidates)
        {
            int x = Math.max(4, Math.min(candidate[0], visible.width - width - 4));
            int y = Math.max(4, Math.min(candidate[1], visible.height - height - 4));
            Rectangle zoom = new Rectangle(x, y, width, height);
            Rectangle ring = new Rectangle(face);
            ring.grow(5, 5);
            if (!zoom.intersects(ring))
            {
                return zoom;
            }
            if (fallback == null)
            {
                fallback = zoom;
            }
        }
        return fallback;
    }

    private Font getZoomCaptionFont()
    {
        return _photoLabel.getFont().deriveFont(Font.BOLD, 12f);
    }

    /**
     * Asks who a clicked face is and confirms the answer.
     * <p>
     * This is the path for somebody who appears in two photos and will never form a cluster, and the way to seed a
     * person who came out of the feasibility check with no solo photos.
     */
    private void assignFace(PhotoFace face)
    {
        PeopleService peopleService = AdminFrame.getFrame().getPeopleService();
        String missing = peopleService.describeMissingConfiguration();
        if (missing != null)
        {
            JOptionPane.showMessageDialog(this, missing, "People category not configured", JOptionPane.WARNING_MESSAGE);
            return;
        }

        FaceNameCombo combo = new FaceNameCombo(peopleService.getAllPeople());
        if (face.getPersonCategory() != null)
        {
            combo.setTypedName(face.getPersonCategory().getDescription());
        }

        String name;
        _faceInteractionActive = true;
        _photoLabel.repaint();
        try
        {
            name = combo.showDialog(this, "Assign face", "Who is this?");
        }
        finally
        {
            _faceInteractionActive = false;
            _photoLabel.repaint();
        }
        if (name == null)
        {
            return;
        }

        Category person = FaceNameCombo.resolvePerson(name, peopleService, this);
        if (person == null)
        {
            return;
        }
        assignFaceTo(face, person);
    }

    /**
     * Confirms this face as this person, recording a rejection first if it had been proposed as somebody else so
     * that the next propagation round doesn't offer the same wrong answer again.
     */
    private void assignFaceTo(PhotoFace face, Category person)
    {
        Category previous = face.getPersonCategory();
        if (previous != null && !previous.getCategoryId().equals(person.getCategoryId()))
        {
            AdminFrame.getFrame().getFaceOperations().rejectFace(face, previous.getCategoryId());
        }

        // Confirming tags the photo, so flush whatever's pending in this panel first rather than having the
        // category list reloaded out from under unsaved edits.
        saveCurrentPhoto();
        AdminFrame.getFrame().getPeopleService().assignFace(face, person);
        keepSelectionInStepWithTag(person);
        _zoomDismissed = true;
        _photoLabel.repaint();

        AdminModel.getModel().fireCategoryChanged(person);
        refreshAfterFaceChange();
    }

    /** Records that this face is not who it was matched to, sending it back to the unknown pool. */
    private void rejectFaceAssignment(PhotoFace face)
    {
        Category previous = face.getPersonCategory();
        if (previous == null)
        {
            return;
        }
        AdminFrame.getFrame().getFaceOperations().rejectFace(face, previous.getCategoryId());
        refreshAfterFaceChange();
    }

    /**
     * Marks this face as nobody, so that no person is ever proposed for it again.
     * <p>
     * The click-to-name overlay is where the faces that are never anyone are most obvious - the poster behind the
     * birthday cake, the stranger three rows back - so it's where saying so belongs.
     */
    private void setFaceIgnored(PhotoFace face, boolean ignored)
    {
        if (ignored)
        {
            AdminFrame.getFrame().getFaceOperations().ignoreFaces(java.util.List.of(face.getFaceId()));
        }
        else
        {
            AdminFrame.getFrame().getFaceOperations().unignoreFaces(java.util.List.of(face.getFaceId()));
        }
        refreshAfterFaceChange();
    }

    /**
     * Brings the category list back in line with what was just written, then lets the face-changed event redraw the
     * overlay. Redrawing isn't done here as well, because that would re-read and re-scale the 1400px preview twice.
     */
    private void refreshAfterFaceChange()
    {
        Photo photo = _displayedPhoto;
        if (photo != null)
        {
            _categoryListModel.setCategories(new TreeSet<>(AdminFrame.getFrame().getPhotoOperations().getInitializedCategories(photo, true)));
            _originalCategories = new TreeSet<>(_categoryListModel.getCategories());
        }
        AdminModel.getModel().fireFacesChanged();
    }

    /**
     * The right-click menu for a face on the preview, mirroring the review grid's: confirm or reject what was
     * proposed, or name the face outright.
     * <p>
     * The one-click names come from the people already tagged on this photo who don't yet have a face here - which
     * is the most useful list there is at this point, since the photo's own category list is the ground truth
     * sitting a few pixels away.
     */
    private JPopupMenu buildFaceMenu(PhotoFace face)
    {
        JPopupMenu menu = new JPopupMenu();
        Category current = face.getPersonCategory();

        if (!face.isRecognisable())
        {
            // Rejecting and ignoring are instructions to the matcher, which never looks at these
            JMenuItem deleteItem = new JMenuItem("Delete this box");
            deleteItem.setToolTipText("Removes the box. The photo stays tagged; take the category off as well if that's wrong.");
            deleteItem.addActionListener(e -> {
                AdminFrame.getFrame().getFaceOperations().deleteBox(face.getFaceId());
                refreshAfterFaceChange();
            });
            menu.add(deleteItem);
            menu.addSeparator();
            addNamingItems(menu, face);
            return menu;
        }

        if (current != null && !face.isConfirmed())
        {
            JMenuItem confirmItem = new JMenuItem("Yes, this is " + current.getDescription());
            confirmItem.addActionListener(e -> assignFaceTo(face, current));
            menu.add(confirmItem);
        }
        if (current != null)
        {
            JMenuItem rejectItem = new JMenuItem("No, this isn't " + current.getDescription());
            rejectItem.addActionListener(e -> rejectFaceAssignment(face));
            menu.add(rejectItem);
        }
        if (face.isIgnored())
        {
            JMenuItem unignoreItem = new JMenuItem("This is somebody after all");
            unignoreItem.setToolTipText("Puts this face back in the pool, so matching considers it again");
            unignoreItem.addActionListener(e -> setFaceIgnored(face, false));
            menu.add(unignoreItem);
        }
        else
        {
            JMenuItem ignoreItem = new JMenuItem("This is nobody - never match it");
            ignoreItem.setToolTipText("A poster, a stranger in the background, or a bad detection. It stops being " +
                    "proposed as anyone at all.");
            ignoreItem.addActionListener(e -> setFaceIgnored(face, true));
            menu.add(ignoreItem);
        }
        if (menu.getComponentCount() > 0)
        {
            menu.addSeparator();
        }
        addNamingItems(menu, face);
        return menu;
    }

    private void addNamingItems(JPopupMenu menu, PhotoFace face)
    {
        for (Category candidate : getTaggedPeopleWithoutAFace(face))
        {
            JMenuItem item = new JMenuItem("This is " + candidate.getDescription());
            item.setToolTipText("Tagged on this photo, with no face matched to them yet");
            item.addActionListener(e -> assignFaceTo(face, candidate));
            menu.add(item);
        }

        JMenuItem otherItem = new JMenuItem("This is someone else...");
        otherItem.addActionListener(e -> assignFace(face));
        menu.add(otherItem);
    }

    /**
     * The person categories on this photo that no confirmed face has claimed yet.
     * <p>
     * Everything needed is already on screen: the photo's categories are in the list model and every face is in
     * {@link #_faceBoxes}, so this costs one query for the People subtree rather than anything per face. People
     * already <em>confirmed</em> on another face here are excluded by the one-person-per-photo rule; unconfirmed
     * proposals are not, since correcting those is the point.
     */
    private java.util.List<Category> getTaggedPeopleWithoutAFace(PhotoFace face)
    {
        java.util.Set<Integer> personIds = AdminFrame.getFrame().getPeopleService().getPersonCategoryIds();

        java.util.Set<Integer> spokenFor = new java.util.HashSet<>();
        for (FaceBox box : _faceBoxes)
        {
            PhotoFace other = box.face();
            if (!other.getFaceId().equals(face.getFaceId()) && other.isConfirmed() && other.getPersonCategory() != null)
            {
                spokenFor.add(other.getPersonCategory().getCategoryId());
            }
        }

        Category current = face.getPersonCategory();
        java.util.List<Category> result = new java.util.ArrayList<>();
        for (Category category : _categoryListModel.getCategories())
        {
            Integer categoryId = category.getCategoryId();
            if (!personIds.contains(categoryId) || spokenFor.contains(categoryId))
            {
                continue;
            }
            if (current != null && current.getCategoryId().equals(categoryId))
            {
                continue;
            }
            result.add(category);
        }
        result.sort(java.util.Comparator.comparing(Category::getDescription, String.CASE_INSENSITIVE_ORDER));
        return result;
    }

    /**
     * Adds the newly tagged person to the in-memory copies of the selected photos.
     * <p>
     * Confirming a face writes the category link straight to the database, which leaves the detached Photo objects
     * this panel is holding one category out of date. The next selection change saves them, and merging a detached
     * photo whose categories collection is initialized but stale makes Hibernate re-synchronize the join table
     * against it - quietly deleting the link that was just written. That's the second-merge hazard
     * {@link PhotoOperations#updatePhotoCategories} warns about, reached the long way round.
     */
    private void keepSelectionInStepWithTag(Category person)
    {
        for (Photo selectedPhoto : AdminModel.getModel().getCurrentPhotos())
        {
            try
            {
                selectedPhoto.getCategories(true).add(person);
            }
            catch (RuntimeException ignored)
            {
                // An uninitialized collection can't go stale - merge leaves those alone - so there's nothing to fix
            }
        }
    }

    /**
     * The same fix-up as {@link #keepSelectionInStepWithTag}, for a batch of people, and only on the photo the tags
     * were actually written to.
     * <p>
     * Scoped to that one photo on purpose: accepting a photo's worth of matches can name several people at once, and
     * adding them to the other selected photos' collections would have the next merge write those tags to photos
     * those people aren't in.
     */
    private void keepPhotoInStepWithTags(Photo tagged, java.util.Collection<Category> people)
    {
        for (Photo selectedPhoto : AdminModel.getModel().getCurrentPhotos())
        {
            if (!selectedPhoto.equals(tagged))
            {
                continue;
            }
            try
            {
                selectedPhoto.getCategories(true).addAll(people);
            }
            catch (RuntimeException ignored)
            {
                // An uninitialized collection can't go stale - merge leaves those alone - so there's nothing to fix
            }
        }
    }

    /** A face and where it was drawn, so a click on the preview can be resolved back to it. */
    private record FaceBox(PhotoFace face, Rectangle bounds)
    {
    }

    /**
     * The preview, with the selected face drawn over the top of the photo.
     * <p>
     * The coloured outlines are painted into the image itself, on the background thread that scales it, because
     * they only change when the faces do. The selection is painted here instead: it moves with every arrow key, and
     * re-rendering the preview for that would mean decoding and rescaling a JPEG per keystroke.
     * <p>
     * Three things go on for the selected face: its own box is redrawn from the clean copy of the preview so no
     * neighbour's name sits across it, the ring goes round it, and a zoom beside it shows the face larger with a
     * little of what's around it.
     */
    private class PreviewLabel extends JLabel
    {
        @Override
        protected void paintComponent(Graphics g)
        {
            super.paintComponent(g);

            Point origin = getImageOrigin();
            if (origin == null)
            {
                return;
            }
            FaceBox box = findSelectedBox();
            if (box != null)
            {
                paintSelection(g, box, origin);
            }
            if (_drawnBox != null)
            {
                paintDrawnBox(g, origin);
            }
            // Last, so it's over the zoom and the names as well as the photo
            if (_loupeActive)
            {
                drawLoupe(g, origin);
            }
        }

        private void paintDrawnBox(Graphics g, Point origin)
        {
            Graphics2D graphics = (Graphics2D) g.create();
            try
            {
                Rectangle bounds = new Rectangle(
                        origin.x + Math.round(_drawnBox.x * getIcon().getIconWidth()),
                        origin.y + Math.round(_drawnBox.y * getIcon().getIconHeight()),
                        Math.round(_drawnBox.width * getIcon().getIconWidth()),
                        Math.round(_drawnBox.height * getIcon().getIconHeight()));
                // Dark underneath, light on top, as for the selection ring
                graphics.setStroke(new BasicStroke(3f));
                graphics.setColor(new Color(0, 0, 0, 130));
                graphics.draw(bounds);
                graphics.setStroke(new BasicStroke(1.5f));
                graphics.setColor(Color.WHITE);
                graphics.draw(bounds);
            }
            finally
            {
                graphics.dispose();
            }
        }

        private void paintSelection(Graphics g, FaceBox box, Point origin)
        {
            Graphics2D graphics = (Graphics2D) g.create();
            try
            {
                graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                Rectangle bounds = box.bounds();

                revealFace(graphics, box, origin);

                // Outside the face's own outline, so that the colour saying who this is stays readable
                int x = origin.x + bounds.x - 3;
                int y = origin.y + bounds.y - 3;
                int width = bounds.width + 6;
                int height = bounds.height + 6;

                boolean focused = isFocusOwner();
                // Dark underneath, light on top: a plain white ring disappears against a bright photo
                graphics.setStroke(new BasicStroke(focused ? 4f : 3f));
                graphics.setColor(new Color(0, 0, 0, 130));
                graphics.drawRect(x, y, width, height);
                graphics.setStroke(focused
                        ? new BasicStroke(2f)
                        : new BasicStroke(2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, new float[]{4f, 4f}, 0f));
                graphics.setColor(Color.WHITE);
                graphics.drawRect(x, y, width, height);

                drawZoom(graphics, box);
            }
            finally
            {
                graphics.dispose();
            }
        }

        /**
         * The magnifier, centred on the pointer. It's cut from the original when that's loaded and from the resized
         * copy until then, which is the same picture with less in it - coordinates are taken as fractions of the
         * image so either works. Whatever of the lens falls past the photo's edge is left dark.
         */
        private void drawLoupe(Graphics g, Point origin)
        {
            Point point = _loupePoint;
            Icon icon = getIcon();
            BufferedImage source = _original != null ? _original : _previewSource;
            if (point == null || icon == null || source == null || icon.getIconWidth() <= 0 || icon.getIconHeight() <= 0)
            {
                return;
            }

            int diameter = getLoupeDiameter();
            double zoom = getLoupeZoom(icon);
            // Source pixels per logical pixel of the lens
            double perPixel = source.getWidth() / (icon.getIconWidth() * zoom);
            double centreX = (point.x - origin.x) / (double) icon.getIconWidth() * source.getWidth();
            double centreY = (point.y - origin.y) / (double) icon.getIconHeight() * source.getHeight();
            double half = diameter / 2.0 * perPixel;

            double left = point.x - diameter / 2.0;
            double top = point.y - diameter / 2.0;
            Ellipse2D lens = new Ellipse2D.Double(left, top, diameter, diameter);

            Graphics2D graphics = (Graphics2D) g.create();
            try
            {
                graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);

                graphics.setColor(new Color(0, 0, 0, 90));
                graphics.fill(new Ellipse2D.Double(left + 3, top + 3, diameter, diameter));
                graphics.setColor(new Color(30, 30, 30));
                graphics.fill(lens);

                // Only the part of the source under the lens is drawn - a sub-image shares the original's pixels, so
                // this costs nothing - and it's placed with an exact transform: rounding its corners to whole source
                // pixels would shift the picture by several screen pixels at high magnification.
                int sourceLeft = (int) Math.max(0, Math.floor(centreX - half) - 1);
                int sourceTop = (int) Math.max(0, Math.floor(centreY - half) - 1);
                int sourceRight = (int) Math.min(source.getWidth(), Math.ceil(centreX + half) + 1);
                int sourceBottom = (int) Math.min(source.getHeight(), Math.ceil(centreY + half) + 1);
                if (sourceRight > sourceLeft && sourceBottom > sourceTop)
                {
                    double scale = 1 / perPixel;
                    AffineTransform placement = new AffineTransform();
                    placement.translate(left + (sourceLeft - (centreX - half)) * scale,
                            top + (sourceTop - (centreY - half)) * scale);
                    placement.scale(scale, scale);

                    Shape clip = graphics.getClip();
                    graphics.clip(lens);
                    graphics.drawImage(source.getSubimage(sourceLeft, sourceTop,
                            sourceRight - sourceLeft, sourceBottom - sourceTop), placement, null);
                    graphics.setClip(clip);
                }

                // Dark underneath, light on top, as for the selection ring, so the rim shows on any photo
                graphics.setStroke(new BasicStroke(4f));
                graphics.setColor(new Color(0, 0, 0, 130));
                graphics.draw(lens);
                graphics.setStroke(new BasicStroke(2f));
                graphics.setColor(Color.WHITE);
                graphics.draw(lens);

                drawLoupeCaption(graphics, point, diameter, icon);
            }
            finally
            {
                graphics.dispose();
            }
        }

        /** The magnification, and whether the full-size original is what's being shown yet. */
        private void drawLoupeCaption(Graphics2D graphics, Point point, int diameter, Icon icon)
        {
            String caption = Math.round(getLoupeZoom(icon) / getActualPixelsZoom(icon) * 100) + "%";
            if (_original == null)
            {
                caption += _originalFailed ? " · original unavailable" : " · loading full size…";
            }
            Font font = getFont().deriveFont(Font.PLAIN, 11f);
            FontMetrics metrics = getFontMetrics(font);
            int width = metrics.stringWidth(caption) + 12;
            int height = metrics.getHeight() + 2;
            int x = point.x - width / 2;
            int y = point.y + diameter / 2 - height - 10;

            graphics.setColor(new Color(0, 0, 0, 150));
            graphics.fillRoundRect(x, y, width, height, height, height);
            graphics.setFont(font);
            graphics.setColor(Color.WHITE);
            graphics.drawString(caption, x + 6, y + 1 + metrics.getAscent());
        }

        /** Puts the selected face back as it is in the photo, over whatever names were drawn across it. */
        private void revealFace(Graphics2D graphics, FaceBox box, Point origin)
        {
            BufferedImage clean = _cleanPreview;
            Icon icon = getIcon();
            if (clean == null || icon == null || icon.getIconWidth() <= 0)
            {
                return;
            }
            Rectangle region = new Rectangle(box.bounds());
            region.grow(2, 2);
            region = region.intersection(new Rectangle(0, 0, icon.getIconWidth(), icon.getIconHeight()));
            if (region.isEmpty())
            {
                return;
            }
            double scale = (double) clean.getWidth() / icon.getIconWidth();
            graphics.drawImage(clean,
                    origin.x + region.x, origin.y + region.y,
                    origin.x + region.x + region.width, origin.y + region.y + region.height,
                    (int) Math.round(region.x * scale), (int) Math.round(region.y * scale),
                    (int) Math.round((region.x + region.width) * scale),
                    (int) Math.round((region.y + region.height) * scale), null);

            Graphics2D outline = (Graphics2D) graphics.create();
            try
            {
                outline.translate(origin.x, origin.y);
                drawFaceOutline(outline, box);
            }
            finally
            {
                outline.dispose();
            }
        }

        /**
         * The face, enlarged, beside itself: cut from the resized image the preview came from rather than from the
         * preview, so a face that's thirty pixels across on screen still has detail to show. The detected box is
         * drawn in it, faintly, so that it's clear which face in a tight cluster this is.
         */
        private void drawZoom(Graphics2D graphics, FaceBox box)
        {
            Rectangle zoom = getZoomBounds(box);
            BufferedImage source = _previewSource;
            if (zoom == null || source == null)
            {
                return;
            }
            PhotoFace face = box.face();
            Rectangle sourceRect = getZoomSourceRect(face, source);
            Font font = getZoomCaptionFont();
            FontMetrics metrics = getFontMetrics(font);
            int captionHeight = metrics.getHeight() + 2;
            int imageHeight = zoom.height - captionHeight;
            Color color = faceColor(face);

            graphics.setColor(new Color(0, 0, 0, 90));
            graphics.fillRect(zoom.x + 3, zoom.y + 3, zoom.width, zoom.height);

            graphics.drawImage(source, zoom.x, zoom.y, zoom.x + zoom.width, zoom.y + imageHeight,
                    sourceRect.x, sourceRect.y, sourceRect.x + sourceRect.width, sourceRect.y + sourceRect.height,
                    null);

            double scaleX = (double) zoom.width / sourceRect.width;
            double scaleY = (double) imageHeight / sourceRect.height;
            int faceX = zoom.x + (int) Math.round((face.getX() * source.getWidth() - sourceRect.x) * scaleX);
            int faceY = zoom.y + (int) Math.round((face.getY() * source.getHeight() - sourceRect.y) * scaleY);
            int faceWidth = (int) Math.round(face.getW() * source.getWidth() * scaleX);
            int faceHeight = (int) Math.round(face.getH() * source.getHeight() * scaleY);
            graphics.setStroke(new BasicStroke(1f));
            graphics.setColor(new Color(color.getRed(), color.getGreen(), color.getBlue(), 140));
            graphics.drawRect(faceX, faceY, faceWidth, faceHeight);

            graphics.setColor(color);
            graphics.fillRect(zoom.x, zoom.y + imageHeight, zoom.width, captionHeight);
            graphics.setStroke(new BasicStroke(2f));
            graphics.drawRect(zoom.x, zoom.y, zoom.width, zoom.height);

            String caption = faceLabel(face);
            int available = zoom.width - 8;
            if (metrics.stringWidth(caption) > available)
            {
                while (caption.length() > 1 && metrics.stringWidth(caption + "…") > available)
                {
                    caption = caption.substring(0, caption.length() - 1);
                }
                caption = caption + "…";
            }
            graphics.setFont(font);
            graphics.setColor(Color.BLACK);
            graphics.drawString(caption, zoom.x + 4, zoom.y + imageHeight + 1 + metrics.getAscent());
        }
    }

    public void saveCurrentPhoto()
    {
        saveCurrentPhoto(AdminModel.getModel().getCurrentPhotos());
    }

    private void saveCurrentPhoto(java.util.List<Photo> photos)
    {
        photos.replaceAll(object -> PhotoOperations.getPhotoOperations().merge(object));

        try
        {
            if (!_photographerPanel.isMixed())
            {
                for (Photo photo : photos)
                {
                    photo.setPhotographer(_photographerPanel.getSelected());
                }
            }

            if (photos.size() == 1)
            {
                photos.get(0).setCaption(_captionTextArea.getText());
                photos.get(0).setPrivate(_privateCheckBox.isSelected());
                if (_categoryListModel.isChanged())
                {
                    photos.get(0).setCategories(_categoryListModel.getCategories());
                }
                for (Photo photo : photos)
                {
                    AdminModel.getModel().savePhoto(photo, _categoryListModel.isChanged());
                }
            }
            else if (photos.size() > 1)
            {
                // Compute the category delta relative to the categories common to all selected photos.
                java.util.List<Category> toAdd = new java.util.ArrayList<>();
                for (Category category : _categoryListModel.getCategories())
                {
                    if (!_originalCategories.contains(category))
                    {
                        toAdd.add(category);
                    }
                }
                java.util.List<Category> toRemove = new java.util.ArrayList<>();
                for (Category category : _originalCategories)
                {
                    if (!_categoryListModel.getCategories().contains(category))
                    {
                        toRemove.add(category);
                    }
                }

                // Apply the delta and persist each photo in a single transaction on one managed instance.
                // Doing this here (rather than mutating the join table and then merging the detached photo
                // again via savePhoto) avoids a second merge that would revert these category changes.
                for (int i = 0; i < photos.size(); i++)
                {
                    Photo saved = AdminFrame.getFrame().getPhotoOperations().updatePhotoCategories(photos.get(i), toAdd, toRemove);
                    photos.set(i, saved);
                    AdminModel.getModel().firePhotoChanged(saved, _categoryListModel.isChanged());
                }

                _originalCategories = new TreeSet<>(_categoryListModel.getCategories());
            }
        }
        catch (SystemException | PhotoNotFoundException ex)
        {
            handleException(ex);
        }
    }


    /**
     * The rendered preview, along with the size it will occupy on screen. The image itself is at the display's
     * device resolution, which on a retina monitor is bigger than the logical size by the backing scale factor.
     */
    private record Preview(BufferedImage image, Dimension logicalSize, BufferedImage source) {}

    /**
     * Reads a resized copy of the photo and scales it to fill the preview at the monitor's real resolution.
     * <p>
     * The image is deliberately rendered larger than the space it occupies: a label 700 points wide on a retina
     * screen is 1400 pixels of glass, and handing Swing a 700 pixel image just makes the compositor blow it up.
     * Returns a BufferedImage rather than an Icon so that face boxes can be painted onto it before it's shown.
     */
    private Preview createPreview(Photo photo, Dimension labelSize, double deviceScale) throws IOException
    {
        // The source has to have at least as many pixels as the screen will show, or the extra resolution is
        // wasted upscaling. ensureAllResized has already written both of these out.
        int wanted = (int) Math.ceil(Math.max(labelSize.width, labelSize.height) * deviceScale);
        Resolution res = wanted > Photo.RETINA_DEFAULT_MAX_DIMENSION ? photo.getLargeRetinaDimensions() : photo.getRetinaDimensions();
        BufferedImage img = ImageIO.read(new File(PhotoOperations.getPhotoOperations().toURI(res.getURI())));

        Dimension imageSize = new Dimension(img.getWidth(), img.getHeight());
        Dimension logical = getScaledDimension(imageSize, labelSize);
        // A label that hasn't been laid out yet has no size, and everything below divides by this
        logical.width = Math.max(1, logical.width);
        logical.height = Math.max(1, logical.height);

        // Render at device resolution, but never resample beyond what the source actually holds - past that point
        // the icon just draws the native pixels into a larger box, which is no worse than before.
        int width = Math.min(imageSize.width, HiDpi.toDevicePixels(logical.width, deviceScale));
        int height = Math.min(imageSize.height, HiDpi.toDevicePixels(logical.height, deviceScale));
        return new Preview(resample(img, width, height), logical, img);
    }

    /**
     * Scales an image down with reasonable quality.
     * <p>
     * Halving repeatedly before the last step keeps a big reduction from aliasing, which a single bicubic pass on
     * its own would do; it's also much faster than Image.SCALE_SMOOTH on images this size.
     */
    private static BufferedImage resample(BufferedImage img, int targetWidth, int targetHeight)
    {
        BufferedImage current = img;
        int width = img.getWidth();
        int height = img.getHeight();

        while (width > targetWidth * 2 && height > targetHeight * 2)
        {
            width /= 2;
            height /= 2;
            current = drawResized(current, width, height);
        }
        return drawResized(current, targetWidth, targetHeight);
    }

    private static BufferedImage copyOf(BufferedImage img)
    {
        return drawResized(img, img.getWidth(), img.getHeight());
    }

    private static BufferedImage drawResized(BufferedImage img, int width, int height)
    {
        BufferedImage scaled = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = scaled.createGraphics();
        try
        {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            graphics.drawImage(img, 0, 0, width, height, null);
        }
        finally
        {
            graphics.dispose();
        }
        return scaled;
    }


    public static Dimension getScaledDimension(Dimension imgSize, Dimension boundary) {

        int original_width = imgSize.width;
        int original_height = imgSize.height;
        int bound_width = boundary.width;
        int bound_height = boundary.height;
        int new_width = original_width;
        int new_height = original_height;

        // first check if we need to scale width
        if (original_width > bound_width) {
            //scale width to fit
            new_width = bound_width;
            //scale height to maintain aspect ratio
            new_height = (new_width * original_height) / original_width;
        }

        // then check if we need to scale even with the new height
        if (new_height > bound_height) {
            //scale height to fit instead
            new_height = bound_height;
            //scale width to maintain aspect ratio
            new_width = (new_height * original_width) / original_height;
        }

        return new Dimension(new_width, new_height);
    }

    public void reload() throws SystemException
    {
        _photographerPanel.reload();
    }

}