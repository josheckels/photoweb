/*
 * CategoryTreeNode.java
 *
 * Created on April 14, 2002, 4:38 PM
 */

package com.stampysoft.photoGallery.admin;

import com.stampysoft.photoGallery.Category;
import com.stampysoft.photoGallery.Photo;
import com.stampysoft.photoGallery.Visibility;
import com.stampysoft.photoGallery.CategoryNotFoundException;
import com.stampysoft.util.IteratorBackedEnumeration;
import com.stampysoft.util.SystemException;

import javax.swing.tree.MutableTreeNode;
import javax.swing.tree.TreeNode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Enumeration;
import java.util.List;

/**
 * @author josh
 */
//@Component
public class CategoryTreeNode implements MutableTreeNode
{

    private final CategoryTreeNode _parent;
    private Category _category;
    private List<CategoryTreeNode> _children;

    public CategoryTreeNode(CategoryTreeNode parent, Category category)
    {
        _parent = parent;
        _category = category;
    }

    protected synchronized List<CategoryTreeNode> loadChildren()
    {
        if (_children == null)
        {
            Collection<Category> categories;
            if (_category == null)
            {
                categories = AdminFrame.getFrame().getPhotoOperations().getRootCategories(Visibility.OWNER);
            }
            else
            {
                categories = AdminFrame.getFrame().getPhotoOperations().getInitializedChildCategories(_category);
            }
            _children = new ArrayList<>();
            if (categories != null)
            {
                java.util.List<Category> sorted = new java.util.ArrayList<>(categories);
                sorted.sort(java.util.Comparator.comparing(Category::getDescription, String.CASE_INSENSITIVE_ORDER));
                for (Category category : sorted)
                {
                    _children.add(new CategoryTreeNode(this, category));
                }
            }
        }
        return _children;
    }

    /**
     * Gives every loaded copy of this category the new cover. The tree holds its own instances, and
     * {@link #setPrivate} and friends save them whole, so one left with the old cover would put it back.
     */
    synchronized void applyDefaultPhoto(Category category, Photo photo)
    {
        if (_category != null && _category.equals(category))
        {
            _category.setDefaultPhoto(photo);
        }
        if (_children != null)
        {
            for (CategoryTreeNode child : _children)
            {
                child.applyDefaultPhoto(category, photo);
            }
        }
    }

    public Enumeration<CategoryTreeNode> children()
    {
        loadChildren();
        return new IteratorBackedEnumeration(_children.iterator());
    }

    public boolean getAllowsChildren()
    {
        return true;
    }

    public TreeNode getChildAt(int index)
    {
        return loadChildren().get(index);
    }

    public int getChildCount()
    {
        return loadChildren().size();
    }

    public int getIndex(TreeNode treeNode)
    {
        return loadChildren().indexOf(treeNode);
    }

    public TreeNode getParent()
    {
        return _parent;
    }

    public boolean isLeaf()
    {
        return loadChildren().isEmpty();
    }

    public String toString()
    {
        if (_category == null)
        {
            return "<ROOT>";
        }
        return _category.getDescription();
    }

    public Category getCategory()
    {
        return _category;
    }

    public void insert(MutableTreeNode mutableTreeNode, int param)
    {
        throw new UnsupportedOperationException();
    }

    public void remove(MutableTreeNode mutableTreeNode)
    {
        _children.remove(mutableTreeNode);
    }

    public void remove(int index)
    {
        throw new UnsupportedOperationException();
    }

    public void removeFromParent()
    {
        throw new UnsupportedOperationException();
    }

    public void setPrivate(boolean b)
    {
        _category.setPrivate(b);
        AdminModel.getModel().saveCategory(_category);
    }

    /** See PRIVACY.md: hides every photo tagged with this person from anonymous visitors, not the category itself. */
    public void setOptOut(boolean b)
    {
        _category.setOptOut(b);
        AdminModel.getModel().saveCategory(_category);
    }

    public void setShareToken(String shareToken)
    {
        _category.setShareToken(shareToken);
        AdminModel.getModel().saveCategory(_category);
    }

    public void delete()
    {
        _parent.remove(this);
        try
        {
            AdminModel.getModel().deleteCategory(_category);
        }
        catch (SystemException | CategoryNotFoundException e)
        {
            e.printStackTrace();
        }
    }

    public void add(CategoryTreeNode treeNode)
    {
        _children.add(treeNode);
    }

    public void setParent(MutableTreeNode mutableTreeNode)
    {
        throw new UnsupportedOperationException();
    }

    public void setUserObject(Object obj)
    {
        _category = (Category) obj;
        AdminModel.getModel().saveCategory(_category);
    }

}