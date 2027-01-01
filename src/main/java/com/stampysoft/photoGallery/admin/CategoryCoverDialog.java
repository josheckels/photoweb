package com.stampysoft.photoGallery.admin;

import com.stampysoft.gui.HiDpi;
import com.stampysoft.photoGallery.Category;
import com.stampysoft.photoGallery.Photo;
import com.stampysoft.photoGallery.PhotoOperations;

import javax.imageio.ImageIO;
import javax.swing.*;
import javax.swing.table.AbstractTableModel;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Works through the public categories that have no cover an anonymous visitor can see, offering each one's public
 * photos to choose from. Choosing saves straight away and moves on to the next category.
 */
public class CategoryCoverDialog extends JDialog
{
    /** The longest side of a thumbnail, in logical pixels. */
    private static final int THUMBNAIL_SIZE = 180;
    private static final int CELL_PADDING = 8;

    private final PhotoOperations _photoOperations = AdminFrame.getFrame().getPhotoOperations();

    private final BrokenCoverTableModel _tableModel;
    private final JTable _table;
    private final DefaultListModel<Photo> _photoModel = new DefaultListModel<>();
    private final JList<Photo> _photoList = new JList<>(_photoModel);
    private final JLabel _photosLabel = new JLabel(" ");
    private final JLabel _remainingLabel = new JLabel();
    private final JButton _useButton = new JButton("Use as Cover");

    /** The category whose photos are showing or loading, so that a slow load can tell it has been overtaken. */
    private Category _category;

    /** The current category's thumbnails by photo id. A null value is one that's loading, or couldn't be read. */
    private volatile Map<Integer, Icon> _thumbnails = new HashMap<>();
    private final ExecutorService _thumbnailLoader = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "Cover thumbnail loader");
        thread.setDaemon(true);
        return thread;
    });

    /** Opens the dialog, or just says so if there's nothing to fix. */
    public static void show(Frame owner)
    {
        List<PhotoOperations.BrokenCover> broken = AdminFrame.getFrame().getPhotoOperations().getBrokenCovers();
        if (broken.isEmpty())
        {
            JOptionPane.showMessageDialog(owner, "Every public category has a cover the public can see.",
                    "Fix Category Covers", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        new CategoryCoverDialog(owner, broken).setVisible(true);
    }

    CategoryCoverDialog(Frame owner, List<PhotoOperations.BrokenCover> broken)
    {
        super(owner, "Fix Category Covers", true);
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);

        _tableModel = new BrokenCoverTableModel(broken);
        _table = new JTable(_tableModel);
        _table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        _table.getColumnModel().getColumn(0).setPreferredWidth(260);
        _table.getColumnModel().getColumn(1).setPreferredWidth(90);
        _table.getColumnModel().getColumn(2).setPreferredWidth(120);
        _table.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting())
            {
                loadPhotos();
            }
        });

        _photoList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        _photoList.setLayoutOrientation(JList.HORIZONTAL_WRAP);
        _photoList.setVisibleRowCount(-1);
        _photoList.setFixedCellWidth(THUMBNAIL_SIZE + 2 * CELL_PADDING);
        _photoList.setFixedCellHeight(THUMBNAIL_SIZE + 2 * CELL_PADDING);
        _photoList.setCellRenderer(new ThumbnailRenderer());
        _photoList.addListSelectionListener(e -> _useButton.setEnabled(_photoList.getSelectedValue() != null));
        _photoList.addMouseListener(new MouseAdapter()
        {
            @Override
            public void mouseClicked(MouseEvent e)
            {
                int index = _photoList.locationToIndex(e.getPoint());
                // locationToIndex gives the nearest cell, even for a click in the empty space past the last one
                if (e.getClickCount() == 2 && SwingUtilities.isLeftMouseButton(e) && index >= 0
                        && _photoList.getCellBounds(index, index).contains(e.getPoint()))
                {
                    useSelectedPhoto();
                }
            }
        });
        bind(_photoList, JComponent.WHEN_FOCUSED, KeyEvent.VK_ENTER, this::useSelectedPhoto);
        bind(getRootPane(), JComponent.WHEN_IN_FOCUSED_WINDOW, KeyEvent.VK_ESCAPE, this::dispose);

        _useButton.setEnabled(false);
        _useButton.addActionListener(e -> useSelectedPhoto());
        JButton closeButton = new JButton("Close");
        closeButton.addActionListener(e -> dispose());

        JPanel photosPanel = new JPanel(new BorderLayout(0, 6));
        photosPanel.add(_photosLabel, BorderLayout.NORTH);
        photosPanel.add(new JScrollPane(_photoList, ScrollPaneConstants.VERTICAL_SCROLLBAR_ALWAYS,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER), BorderLayout.CENTER);

        JSplitPane splitPane = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, new JScrollPane(_table), photosPanel);
        splitPane.setDividerLocation(480);

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        buttons.add(_useButton);
        buttons.add(closeButton);
        JPanel bottom = new JPanel(new BorderLayout());
        bottom.add(_remainingLabel, BorderLayout.WEST);
        bottom.add(buttons, BorderLayout.EAST);

        JPanel content = new JPanel(new BorderLayout(0, 10));
        content.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
        content.add(splitPane, BorderLayout.CENTER);
        content.add(bottom, BorderLayout.SOUTH);
        setContentPane(content);

        setSize(1150, 700);
        setLocationRelativeTo(owner);

        refreshRemaining();
        _table.setRowSelectionInterval(0, 0);
    }

    @Override
    public void dispose()
    {
        _thumbnailLoader.shutdownNow();
        super.dispose();
    }

    private static void bind(JComponent component, int condition, int keyCode, Runnable action)
    {
        String name = "cover-" + keyCode;
        component.getInputMap(condition).put(KeyStroke.getKeyStroke(keyCode, 0), name);
        component.getActionMap().put(name, new AbstractAction()
        {
            @Override
            public void actionPerformed(ActionEvent e)
            {
                action.run();
            }
        });
    }

    private void refreshRemaining()
    {
        int count = _tableModel.getRowCount();
        _remainingLabel.setText(count == 0 ? "All fixed. Publish the database to update the live site."
                : count + (count == 1 ? " category" : " categories") + " without a visible cover");
    }

    private void loadPhotos()
    {
        int row = _table.getSelectedRow();
        final Category category = row < 0 ? null : _tableModel.getRow(row).category();
        _category = category;
        _photoModel.clear();
        _thumbnails = new HashMap<>();
        _photosLabel.setText(category == null ? " " : "Loading...");
        if (category == null)
        {
            return;
        }

        new SwingWorker<PhotoOperations.CoverCandidates, Void>()
        {
            @Override
            protected PhotoOperations.CoverCandidates doInBackground()
            {
                return _photoOperations.getCoverCandidates(category);
            }

            @Override
            protected void done()
            {
                if (_category != category || !isDisplayable())
                {
                    return;
                }
                try
                {
                    showPhotos(get());
                }
                catch (InterruptedException | ExecutionException e)
                {
                    e.printStackTrace();
                    _photosLabel.setText("Couldn't load the photos: " + e.getMessage());
                }
            }
        }.execute();
    }

    private void showPhotos(PhotoOperations.CoverCandidates candidates)
    {
        List<Photo> photos = candidates.photos();
        _photoModel.addAll(photos);
        if (photos.isEmpty())
        {
            _photosLabel.setText("No public photos here or in its public sub-categories. Consider making the category private.");
            return;
        }
        String count = photos.size() + (photos.size() == 1 ? " public photo" : " public photos");
        _photosLabel.setText(candidates.fromSubcategories()
                ? "None of its own photos are public. Showing " + count + " from its sub-categories."
                : count + ". Double-click one, or press Enter, to use it.");
        _photoList.setSelectedIndex(0);
        _photoList.ensureIndexIsVisible(0);
    }

    private void useSelectedPhoto()
    {
        Photo photo = _photoList.getSelectedValue();
        int row = _table.getSelectedRow();
        if (photo == null || row < 0)
        {
            return;
        }
        try
        {
            AdminModel.getModel().setDefaultPhoto(_tableModel.getRow(row).category(), photo);
        }
        catch (RuntimeException e)
        {
            e.printStackTrace();
            JOptionPane.showMessageDialog(this, "Couldn't save the cover: " + e.getMessage(),
                    "Fix Category Covers", JOptionPane.ERROR_MESSAGE);
            return;
        }

        // Clears the selection, and with it the photos, so the next category always counts as a new selection
        _table.clearSelection();
        _tableModel.remove(row);
        refreshRemaining();
        if (_tableModel.getRowCount() > 0)
        {
            int next = Math.min(row, _tableModel.getRowCount() - 1);
            _table.setRowSelectionInterval(next, next);
            _table.scrollRectToVisible(_table.getCellRect(next, 0, true));
            // So that the keyboard can go straight on, wherever the last choice was made from
            _photoList.requestFocusInWindow();
        }
    }

    /** The photo's thumbnail, or null while it loads. Called by the renderer, so only visible photos are ever read. */
    private Icon getThumbnail(Photo photo)
    {
        final Integer photoId = photo.getPhotoId();
        final Map<Integer, Icon> thumbnails = _thumbnails;
        if (!thumbnails.containsKey(photoId) && !_thumbnailLoader.isShutdown())
        {
            thumbnails.put(photoId, null);
            final double deviceScale = HiDpi.getDeviceScale(this);
            _thumbnailLoader.execute(() -> {
                // Another category has been chosen since this was queued
                if (_thumbnails != thumbnails)
                {
                    return;
                }
                Icon icon = readThumbnail(photo, deviceScale);
                SwingUtilities.invokeLater(() -> {
                    thumbnails.put(photoId, icon);
                    _photoList.repaint();
                });
            });
        }
        return thumbnails.get(photoId);
    }

    private Icon readThumbnail(Photo photo, double deviceScale)
    {
        try
        {
            String uri = (deviceScale > 1 ? photo.getRetinaThumbnailDimensions() : photo.getThumbnailDimensions()).getURI();
            BufferedImage image = ImageIO.read(new File(_photoOperations.toURI(uri)));
            if (image == null)
            {
                return null;
            }
            double scale = (double) THUMBNAIL_SIZE / Math.max(image.getWidth(), image.getHeight());
            return HiDpi.createIcon(image, (int) Math.round(image.getWidth() * scale), (int) Math.round(image.getHeight() * scale));
        }
        catch (IOException | RuntimeException e)
        {
            // The filename is drawn instead, which is still enough to choose by
            System.err.println("Couldn't read the thumbnail of " + photo.getFilename() + ": " + e);
            return null;
        }
    }

    private class ThumbnailRenderer extends DefaultListCellRenderer
    {
        @Override
        public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean selected, boolean focused)
        {
            super.getListCellRendererComponent(list, value, index, selected, focused);
            Photo photo = (Photo) value;
            Icon icon = getThumbnail(photo);
            setHorizontalAlignment(CENTER);
            setIcon(icon);
            setText(icon == null ? photo.getFilename() : null);
            String caption = photo.getCaption();
            setToolTipText(caption == null || caption.isBlank() ? photo.getFilename() : photo.getFilename() + " - " + caption);
            return this;
        }
    }

    private static class BrokenCoverTableModel extends AbstractTableModel
    {
        private static final String[] COLUMNS = {"Category", "Date", "Problem"};

        private final List<PhotoOperations.BrokenCover> _rows;
        private final DateFormat _dateFormat = DateFormat.getDateInstance(DateFormat.MEDIUM);

        private BrokenCoverTableModel(List<PhotoOperations.BrokenCover> rows)
        {
            _rows = new ArrayList<>(rows);
        }

        private PhotoOperations.BrokenCover getRow(int row)
        {
            return _rows.get(row);
        }

        private void remove(int row)
        {
            _rows.remove(row);
            fireTableRowsDeleted(row, row);
        }

        @Override
        public int getRowCount()
        {
            return _rows.size();
        }

        @Override
        public int getColumnCount()
        {
            return COLUMNS.length;
        }

        @Override
        public String getColumnName(int column)
        {
            return COLUMNS[column];
        }

        @Override
        public Object getValueAt(int row, int column)
        {
            PhotoOperations.BrokenCover broken = _rows.get(row);
            return switch (column)
            {
                // Category.toString() is the full path
                case 0 -> broken.category().toString();
                case 1 -> _dateFormat.format(broken.category().getCreatedOn());
                default -> broken.problem().getLabel();
            };
        }
    }
}
