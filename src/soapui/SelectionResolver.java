package soapui;

import burp.api.montoya.MontoyaApi;
import burp.api.montoya.http.message.HttpHeader;
import burp.api.montoya.http.message.HttpRequestResponse;
import burp.api.montoya.ui.contextmenu.ContextMenuEvent;
import burp.api.montoya.ui.contextmenu.InvocationType;

import javax.swing.JTree;
import javax.swing.SwingUtilities;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.TreePath;
import java.awt.Component;
import java.awt.Container;
import java.awt.Frame;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.InputEvent;
import java.awt.event.MouseEvent;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Resolves the site-map branch selected by the user.
 *
 * Montoya's ContextMenuEvent.selectedRequestResponses() is empty when a
 * directory node is selected. Burp's site-map tree is a Swing JTree, so we
 * inspect the tree that triggered the context menu, read the selected path,
 * and ask the internal node objects for their URL.
 */
final class SelectionResolver
{
    private final MontoyaApi api;

    SelectionResolver(MontoyaApi api)
    {
        this.api = api;
    }

    Resolution resolve(ContextMenuEvent event)
    {
        StringBuilder diagnostics = new StringBuilder();
        List<HttpRequestResponse> selected = dedupe(event.selectedRequestResponses());
        boolean siteMapTree = event.isFrom(InvocationType.SITE_MAP_TREE);

        diagnostics.append("selectedRequestResponses=").append(selected.size()).append('\n');
        diagnostics.append("siteMapTreeInvocation=").append(siteMapTree).append('\n');

        // On a site-map tree click, the selected rows are not the same thing
        // as the clicked row. Right-clicking a directory while a request is
        // selected used to return that one stale request. Resolve the tree
        // node under the mouse instead; only use the selection when the tree
        // itself cannot be read.
        if (!siteMapTree)
        {
            return new Resolution(selected, List.of(), diagnostics.toString());
        }

        InputEvent inputEvent = event.inputEvent();
        diagnostics.append("inputEvent=")
                .append(inputEvent == null ? "null" : inputEvent.getClass().getName())
                .append(" source=")
                .append(inputEvent == null || inputEvent.getSource() == null ? "null" : inputEvent.getSource().getClass().getName())
                .append('\n');

        JTree tree = findSiteMapTree(event);
        diagnostics.append("siteMapTree=").append(tree == null ? "null" : tree.getClass().getName()).append('\n');
        if (tree == null)
        {
            diagnostics.append("tree not found; using selectedRequestResponses=")
                    .append(selected.size()).append('\n');
            return new Resolution(selected, List.of(), diagnostics.toString());
        }

        List<TreePath> paths = clickedPaths(tree, inputEvent, diagnostics);
        diagnostics.append("clickedPaths=").append(paths.size()).append('\n');
        if (paths.isEmpty())
        {
            diagnostics.append("no clicked path; using selectedRequestResponses=")
                    .append(selected.size()).append('\n');
            return new Resolution(selected, List.of(), diagnostics.toString());
        }

        List<String> prefixes = new ArrayList<>();
        boolean allLeaves = true;
        for (TreePath path : paths)
        {
            int children = childCount(path.getLastPathComponent());
            boolean leaf = children == 0;
            if (!leaf)
            {
                allLeaves = false;
            }

            diagnostics.append("path=").append(path)
                    .append(" children=").append(children)
                    .append(" leaf=").append(leaf).append('\n');
            for (Object element : path.getPath())
            {
                Object value = unwrap(element);
                diagnostics.append("  node=")
                        .append(element == null ? "null" : element.getClass().getName())
                        .append(" value=")
                        .append(value == null ? "null" : value.getClass().getName())
                        .append(" label=")
                        .append(labelOf(element))
                        .append(" url=")
                        .append(nodeUrl(element))
                        .append('\n');
            }

            String url = urlForPath(path);
            diagnostics.append("  resolved=").append(url).append('\n');
            if (url != null)
            {
                String prefix = stripQueryAndFragment(url);
                if (!prefix.isEmpty())
                {
                    prefixes.add(prefix);
                }
            }
        }

        prefixes = normalizePrefixes(prefixes);
        diagnostics.append("prefixes=").append(prefixes).append('\n');

        // Gather the exact URLs of every request leaf below the clicked
        // node(s). This avoids relying on how a folder node reports its own
        // URL and works without expanding the tree first.
        List<String> leafUrls = new ArrayList<>();
        for (TreePath path : paths)
        {
            leafUrls.addAll(descendantUrls(path));
        }
        leafUrls = new ArrayList<>(new LinkedHashSet<>(leafUrls));
        diagnostics.append("leafUrls=").append(leafUrls.size()).append('\n');
        if (!leafUrls.isEmpty())
        {
            diagnostics.append("leafSample=")
                    .append(leafUrls.subList(0, Math.min(5, leafUrls.size())))
                    .append('\n');
        }

        List<HttpRequestResponse> items = leafUrls.isEmpty() ? List.of() : byUrls(leafUrls);
        diagnostics.append("exactMatches=").append(items.size()).append('\n');
        if (items.isEmpty() && !prefixes.isEmpty())
        {
            items = byPrefixes(prefixes);
            diagnostics.append("prefixMatches=").append(items.size()).append('\n');
        }

        if (items.isEmpty())
        {
            if (!allLeaves)
            {
                // A directory must never fall back to a stale request
                // selection; the interactive prefix dialog is better than
                // silently exporting the wrong one request.
                diagnostics.append("directory click produced no matches; ignoring selectedRequestResponses=")
                        .append(selected.size()).append('\n');
            }
            else if (!selected.isEmpty())
            {
                diagnostics.append("request click produced no tree match; using selectedRequestResponses=")
                        .append(selected.size()).append('\n');
                items = selected;
            }
        }

        diagnostics.append("siteMapItems=").append(items.size()).append('\n');
        return new Resolution(items, prefixes, diagnostics.toString());
    }

    List<HttpRequestResponse> allSiteMapItems()
    {
        return dedupe(api.siteMap().requestResponses());
    }

    List<HttpRequestResponse> byPrefix(String prefix)
    {
        return byPrefixes(normalizePrefixes(List.of(prefix)));
    }

    /**
     * Best-effort prefix suggestion for the manual fallback dialog.
     */
    String guessPrefix()
    {
        try
        {
            List<HttpRequestResponse> all = api.siteMap().requestResponses();
            if (all.isEmpty())
            {
                return "";
            }
            LinkedHashSet<String> origins = new LinkedHashSet<>();
            for (HttpRequestResponse item : all)
            {
                origins.add(originOf(item.request().url()));
            }
            return origins.size() == 1 ? origins.iterator().next() : "";
        }
        catch (Throwable ignored)
        {
            return "";
        }
    }

    // ------------------------------------------------------------------
    // Tree discovery and selection
    // ------------------------------------------------------------------

    private JTree findSiteMapTree(ContextMenuEvent event)
    {
        InputEvent inputEvent = event.inputEvent();
        if (inputEvent != null && inputEvent.getSource() instanceof Component source)
        {
            JTree tree = enclosingTree(source);
            if (tree != null)
            {
                return tree;
            }
        }

        Frame frame = api.userInterface().swingUtils().suiteFrame();
        if (frame == null)
        {
            return null;
        }

        List<JTree> trees = new ArrayList<>();
        collectTrees(frame, trees);

        for (JTree tree : trees)
        {
            if (isSiteMapTree(tree))
            {
                return tree;
            }
        }

        // Last resort: find the tree under the mouse.
        if (inputEvent instanceof MouseEvent mouseEvent && mouseEvent.getSource() instanceof Component source)
        {
            try
            {
                Point screen = new Point(mouseEvent.getPoint());
                SwingUtilities.convertPointToScreen(screen, source);
                for (JTree tree : trees)
                {
                    Point location = tree.getLocationOnScreen();
                    if (new Rectangle(location, tree.getSize()).contains(screen))
                    {
                        return tree;
                    }
                }
            }
            catch (Throwable ignored)
            {
                // Component not showing; give up.
            }
        }
        return null;
    }

    private static JTree enclosingTree(Component component)
    {
        Component current = component;
        while (current != null)
        {
            if (current instanceof JTree tree)
            {
                return tree;
            }
            current = current.getParent();
        }
        return null;
    }

    private static void collectTrees(Component component, List<JTree> trees)
    {
        if (component instanceof JTree tree)
        {
            trees.add(tree);
        }
        if (component instanceof Container container)
        {
            for (Component child : container.getComponents())
            {
                collectTrees(child, trees);
            }
        }
    }

    private static boolean isSiteMapTree(JTree tree)
    {
        if (tree == null || tree.getModel() == null)
        {
            return false;
        }
        if ("burp.Zhmq".equals(tree.getClass().getName()))
        {
            return true;
        }

        Object root = tree.getModel().getRoot();
        if (looksLikeSiteMapNode(root))
        {
            return true;
        }
        if (root instanceof javax.swing.tree.TreeNode node)
        {
            for (int i = 0; i < Math.min(3, node.getChildCount()); i++)
            {
                if (looksLikeSiteMapNode(node.getChildAt(i)))
                {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean looksLikeSiteMapNode(Object node)
    {
        if (node == null)
        {
            return false;
        }
        String className = node.getClass().getName();
        if ("burp.Z_s6".equals(className) || "burp.Zqpd".equals(className))
        {
            return true;
        }
        if (node instanceof DefaultMutableTreeNode defaultNode)
        {
            Object userObject = defaultNode.getUserObject();
            if (userObject == null)
            {
                return false;
            }
            String userClass = userObject.getClass().getName();
            return "burp.Z_s6".equals(userClass) || "burp.Zqpd".equals(userClass);
        }
        return false;
    }

    private static List<TreePath> clickedPaths(JTree tree, InputEvent inputEvent, StringBuilder diagnostics)
    {
        if (inputEvent instanceof MouseEvent mouseEvent)
        {
            try
            {
                Component source = mouseEvent.getComponent();
                Point point = source == null
                        ? mouseEvent.getPoint()
                        : SwingUtilities.convertPoint(source, mouseEvent.getPoint(), tree);
                diagnostics.append("mousePoint=").append(point.x).append(',').append(point.y).append('\n');
                TreePath path = tree.getPathForLocation(point.x, point.y);
                diagnostics.append("mousePath=").append(path).append('\n');
                if (path != null)
                {
                    // If several rows are selected and the user right-clicks
                    // one of them, export the whole selection.
                    TreePath[] selectedPaths = tree.getSelectionPaths();
                    if (selectedPaths != null && selectedPaths.length > 1)
                    {
                        for (TreePath selected : selectedPaths)
                        {
                            if (selected != null && selected.equals(path))
                            {
                                return Arrays.asList(selectedPaths);
                            }
                        }
                    }
                    return List.of(path);
                }
            }
            catch (Throwable t)
            {
                diagnostics.append("mousePath error=").append(t).append('\n');
            }
        }

        TreePath[] selectedPaths = tree.getSelectionPaths();
        if (selectedPaths != null && selectedPaths.length > 0)
        {
            diagnostics.append("using selection paths=").append(selectedPaths.length).append('\n');
            return Arrays.asList(selectedPaths);
        }
        TreePath selectedPath = tree.getSelectionPath();
        return selectedPath == null ? List.of() : List.of(selectedPath);
    }

    // ------------------------------------------------------------------
    // Descendant request leaves
    // ------------------------------------------------------------------

    /**
     * Walks the clicked Swing subtree and returns the URL of every leaf node.
     * Site-map leaves are individual requests.
     */
    private static List<String> descendantUrls(TreePath path)
    {
        LinkedHashSet<String> urls = new LinkedHashSet<>();
        if (path != null)
        {
            collectLeafUrls(path.getLastPathComponent(), urls, 0);
        }
        return new ArrayList<>(urls);
    }

    private static void collectLeafUrls(Object node, Collection<String> urls, int depth)
    {
        if (node == null || depth > 128)
        {
            return;
        }

        int children = childCount(node);
        if (children == 0)
        {
            String url = nodeUrl(node);
            if (isHttpUrl(url))
            {
                urls.add(url);
            }
            return;
        }

        for (int i = 0; i < children; i++)
        {
            collectLeafUrls(childAt(node, i), urls, depth + 1);
        }
    }

    private static int childCount(Object node)
    {
        if (node instanceof javax.swing.tree.TreeNode treeNode)
        {
            try
            {
                return treeNode.getChildCount();
            }
            catch (Throwable ignored)
            {
                return 0;
            }
        }
        return 0;
    }

    private static Object childAt(Object node, int index)
    {
        if (node instanceof javax.swing.tree.TreeNode treeNode)
        {
            try
            {
                return treeNode.getChildAt(index);
            }
            catch (Throwable ignored)
            {
                return null;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Internal site-map node inspection
    // ------------------------------------------------------------------

    private static String urlForPath(TreePath path)
    {
        if (path == null)
        {
            return null;
        }

        Object[] elements = path.getPath();
        String leafUrl = elements.length == 0 ? null : nodeUrl(elements[elements.length - 1]);
        if (leafUrl != null)
        {
            return leafUrl;
        }

        int baseIndex = -1;
        String base = null;
        for (int i = 0; i < elements.length; i++)
        {
            String url = nodeUrl(elements[i]);
            if (url != null)
            {
                base = url;
                baseIndex = i;
            }
        }
        if (base == null)
        {
            return null;
        }

        // The clicked folder may have no URL of its own. Rebuild the missing
        // part from every label between the nearest URL-bearing ancestor and
        // the clicked node (for example host "example.com" -> "api" -> "v1").
        StringBuilder resolved = new StringBuilder(
                stripTrailingSlash(stripQueryAndFragment(base)));
        for (int i = baseIndex + 1; i < elements.length; i++)
        {
            String label = labelOf(elements[i]);
            if (label == null || label.isEmpty())
            {
                continue;
            }
            if (label.startsWith("/"))
            {
                if (!(resolved.length() > 0 && resolved.charAt(resolved.length() - 1) == '/'))
                {
                    resolved.append('/');
                }
                resolved.append(label.substring(1));
            }
            else if (label.matches("[A-Za-z0-9._~!$&'()*+,;=:@%-]+"))
            {
                resolved.append('/').append(label);
            }
        }
        return resolved.toString();
    }

    static String nodeUrl(Object node)
    {
        Object data = nodeData(node);

        String url = asUrl(Reflect.call(data, "ZI"));
        if (url != null)
        {
            return url;
        }

        url = asUrl(Reflect.call(data, "Zo"));
        if (url != null)
        {
            return url;
        }

        Object urlOwner = Reflect.field(data, "ZU");
        url = asUrl(Reflect.call(urlOwner, "ZOf"));
        if (url != null)
        {
            return url;
        }

        Object value = unwrap(node);
        url = asUrl(value);
        if (url != null)
        {
            return url;
        }
        return asUrl(node);
    }

    /**
     * Returns the site-map data object for a tree node. Two shapes exist:
     * the node itself is the data object, or the node wraps it and exposes
     * it through Zd(). Zqpd also has a boolean Zd(), so a Boolean return
     * value must not be mistaken for the wrapped object.
     */
    private static Object nodeData(Object node)
    {
        Object value = unwrap(node);
        if (value == null)
        {
            return null;
        }

        Object wrapped = Reflect.call(value, "Zd");
        if (wrapped != null && !(wrapped instanceof Boolean))
        {
            return wrapped;
        }
        return value;
    }

    private static Object unwrap(Object node)
    {
        if (node instanceof DefaultMutableTreeNode defaultNode)
        {
            return defaultNode.getUserObject();
        }
        return node;
    }

    private static String labelOf(Object node)
    {
        Object data = nodeData(node);
        String label = Reflect.string(data, "Zo");
        if (label != null)
        {
            return label;
        }
        Object value = unwrap(node);
        return value == null ? null : String.valueOf(value);
    }

    private static String asUrl(Object value)
    {
        if (value == null)
        {
            return null;
        }
        String text = String.valueOf(value);
        return isHttpUrl(text) ? text : null;
    }

    private static boolean isHttpUrl(String value)
    {
        if (value == null)
        {
            return false;
        }
        String lower = value.toLowerCase(Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://");
    }

    // ------------------------------------------------------------------
    // Prefix matching
    // ------------------------------------------------------------------

    private List<HttpRequestResponse> byUrls(Collection<String> urls)
    {
        LinkedHashSet<String> wanted = new LinkedHashSet<>();
        for (String url : urls)
        {
            wanted.add(normalizeUrl(url));
        }
        if (wanted.isEmpty())
        {
            return List.of();
        }

        List<HttpRequestResponse> result = new ArrayList<>();
        for (HttpRequestResponse item : api.siteMap().requestResponses())
        {
            String url = item.request().url();
            if (url != null && wanted.contains(normalizeUrl(url)))
            {
                result.add(item);
            }
        }
        return dedupe(result);
    }

    private List<HttpRequestResponse> byPrefixes(List<String> prefixes)
    {
        List<HttpRequestResponse> result = new ArrayList<>();
        for (HttpRequestResponse item : api.siteMap().requestResponses())
        {
            String url = item.request().url();
            if (matches(url, prefixes))
            {
                result.add(item);
            }
        }
        return dedupe(result);
    }

    private static boolean matches(String url, List<String> prefixes)
    {
        if (url == null)
        {
            return false;
        }
        for (String prefix : prefixes)
        {
            if (url.equals(prefix)
                    || url.startsWith(prefix + "?")
                    || url.startsWith(prefix + "/")
                    || (prefix.endsWith("/") && url.startsWith(prefix)))
            {
                return true;
            }
        }
        return false;
    }

    private static List<String> normalizePrefixes(Collection<String> raw)
    {
        LinkedHashSet<String> prefixes = new LinkedHashSet<>();
        for (String value : raw)
        {
            if (value == null)
            {
                continue;
            }
            String prefix = stripQueryAndFragment(value.trim());
            while (prefix.endsWith("/") && prefix.length() > 8)
            {
                prefix = prefix.substring(0, prefix.length() - 1);
            }
            if (prefix.isEmpty())
            {
                continue;
            }
            prefixes.add(prefix);
            addPortVariants(prefix, prefixes);
        }
        return new ArrayList<>(prefixes);
    }

    private static void addPortVariants(String prefix, Collection<String> prefixes)
    {
        try
        {
            URI uri = URI.create(prefix);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null)
            {
                return;
            }
            int port = uri.getPort();
            String path = uri.getRawPath() == null ? "" : uri.getRawPath();
            if (port == -1)
            {
                int defaultPort = "https".equalsIgnoreCase(scheme) ? 443 : 80;
                prefixes.add(scheme + "://" + host + ":" + defaultPort + path);
            }
            else if (("https".equalsIgnoreCase(scheme) && port == 443)
                    || ("http".equalsIgnoreCase(scheme) && port == 80))
            {
                prefixes.add(scheme + "://" + host + path);
            }
        }
        catch (Throwable ignored)
        {
            // Not a parseable URI; keep the original prefix.
        }
    }

    /**
     * Canonical form for comparing a tree leaf URL with a Montoya request
     * URL: lowercase scheme/host, drop default ports and fragments, and keep
     * the query exactly as captured.
     */
    private static String normalizeUrl(String value)
    {
        if (value == null)
        {
            return "";
        }
        String url = value.trim();
        int fragment = url.indexOf('#');
        if (fragment >= 0)
        {
            url = url.substring(0, fragment);
        }
        try
        {
            URI uri = URI.create(url);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null)
            {
                return url;
            }
            scheme = scheme.toLowerCase(Locale.ROOT);
            host = host.toLowerCase(Locale.ROOT);
            int port = uri.getPort();
            boolean defaultPort = ("https".equals(scheme) && (port == -1 || port == 443))
                    || ("http".equals(scheme) && (port == -1 || port == 80));
            String path = uri.getRawPath() == null || uri.getRawPath().isEmpty()
                    ? "/"
                    : uri.getRawPath();
            String query = uri.getRawQuery();
            return scheme + "://" + host + (defaultPort ? "" : ":" + port) + path
                    + (query == null ? "" : "?" + query);
        }
        catch (Throwable ignored)
        {
            return url;
        }
    }

    private static String stripQueryAndFragment(String value)
    {
        if (value == null)
        {
            return "";
        }
        int cut = value.length();
        int query = value.indexOf('?');
        if (query >= 0)
        {
            cut = Math.min(cut, query);
        }
        int fragment = value.indexOf('#');
        if (fragment >= 0)
        {
            cut = Math.min(cut, fragment);
        }
        return value.substring(0, cut);
    }

    private static String stripTrailingSlash(String value)
    {
        String result = value;
        while (result.endsWith("/") && result.length() > 8)
        {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

    private static String originOf(String url)
    {
        try
        {
            URI uri = URI.create(url);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null)
            {
                return url;
            }
            int port = uri.getPort();
            boolean defaultPort = ("https".equalsIgnoreCase(scheme) && (port == -1 || port == 443))
                    || ("http".equalsIgnoreCase(scheme) && (port == -1 || port == 80));
            return scheme + "://" + host + (defaultPort ? "" : ":" + port);
        }
        catch (Throwable ignored)
        {
            return url;
        }
    }

    private static List<HttpRequestResponse> dedupe(List<HttpRequestResponse> items)
    {
        Map<String, HttpRequestResponse> unique = new LinkedHashMap<>();
        for (HttpRequestResponse item : items)
        {
            unique.putIfAbsent(keyOf(item), item);
        }
        return new ArrayList<>(unique.values());
    }

    private static String keyOf(HttpRequestResponse item)
    {
        try
        {
            StringBuilder key = new StringBuilder();
            key.append(item.request().method()).append(' ').append(item.request().url());
            for (HttpHeader header : item.request().headers())
            {
                key.append('\n').append(header.name()).append(':').append(header.value());
            }
            key.append('\n').append(item.request().bodyToString());
            return key.toString();
        }
        catch (Throwable ignored)
        {
            return String.valueOf(System.identityHashCode(item));
        }
    }

    static final class Resolution
    {
        final List<HttpRequestResponse> items;
        final List<String> prefixes;
        final String diagnostics;

        Resolution(List<HttpRequestResponse> items, List<String> prefixes, String diagnostics)
        {
            this.items = items;
            this.prefixes = prefixes;
            this.diagnostics = diagnostics;
        }
    }
}
