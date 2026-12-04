package burp;

import javax.swing.tree.TreeNode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/** Test stand-in for Burp's obfuscated site-map tree node. */
public final class Z_s6 implements TreeNode
{
    private final Zqpd data;
    private final List<TreeNode> children = new ArrayList<>();
    private TreeNode parent;

    public Z_s6(Zqpd data)
    {
        this.data = data;
    }

    public void add(Z_s6 child)
    {
        child.parent = this;
        children.add(child);
    }

    // Deliberately package-private, matching Burp's internal members.
    Zqpd Zd()
    {
        return data;
    }

    @Override
    public TreeNode getChildAt(int childIndex)
    {
        return children.get(childIndex);
    }

    @Override
    public int getChildCount()
    {
        return children.size();
    }

    @Override
    public TreeNode getParent()
    {
        return parent;
    }

    @Override
    public int getIndex(TreeNode node)
    {
        return children.indexOf(node);
    }

    @Override
    public boolean getAllowsChildren()
    {
        return true;
    }

    @Override
    public boolean isLeaf()
    {
        return children.isEmpty();
    }

    @Override
    public Enumeration<? extends TreeNode> children()
    {
        return Collections.enumeration(children);
    }
}
