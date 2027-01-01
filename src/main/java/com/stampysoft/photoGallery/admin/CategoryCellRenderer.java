/*
 * CategoryCellRenderer.java
 *
 * Created on April 16, 2002, 10:28 PM
 */

package com.stampysoft.photoGallery.admin;

import com.stampysoft.photoGallery.Category;
import com.stampysoft.photoGallery.CoverProblem;

import javax.swing.*;
import javax.swing.tree.DefaultTreeCellRenderer;
import java.awt.*;

/**
 * @author josh
 */
public class CategoryCellRenderer extends DefaultTreeCellRenderer
{

    /** Orange, dark enough to read on white and to tell apart from the red of a missing cover. */
    private static final Color HIDDEN_COVER_COLOR = new Color(0xD0, 0x6A, 0x00);

    public java.awt.Component getTreeCellRendererComponent(
        JTree tree, Object value, boolean selected, boolean expanded,
        boolean leaf, int row, boolean hasFocus)
    {

        JLabel label = (JLabel) super.getTreeCellRendererComponent(tree, value,
            selected, expanded, leaf, row, hasFocus);
        Category category = ((CategoryTreeNode) value).getCategory();
        // One renderer draws every row, so this has to be cleared as well as set
        label.setToolTipText(null);
        if (category != null && category.getDefaultPhoto() == null)
        {
            label.setForeground(Color.RED);
            label.setToolTipText(CoverProblem.NO_COVER.getExplanation());
        }
        else if (category != null && tree instanceof CategoryTree categoryTree)
        {
            CoverProblem problem = categoryTree.getHiddenCoverProblem(category);
            if (problem != null)
            {
                label.setForeground(HIDDEN_COVER_COLOR);
                label.setToolTipText(problem.getExplanation());
            }
        }
        label.setIcon(null);
        return label;
    }

}
