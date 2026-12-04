package soapui;

import burp.Z_s6;
import burp.Zpif;
import burp.Zqpd;

import javax.swing.tree.TreePath;
import java.lang.reflect.Method;
import java.util.List;

/**
 * Exercises the reflection-based node reading and descendant collection with
 * stand-ins that use the same obfuscated member names as Burp 2026.11.3.
 */
public final class ResolverUnitTest
{
    public static void main(String[] args) throws Exception
    {
        Z_s6 root = new Z_s6(new Zqpd("api", new Zpif("https://example.com/api")));
        root.add(new Z_s6(new Zqpd("users", new Zpif("https://example.com/api/users"))));

        Z_s6 users = (Z_s6) root.getChildAt(0);
        users.add(new Z_s6(new Zqpd("GET /api/users", new Zpif("https://example.com/api/users?page=2"))));
        users.add(new Z_s6(new Zqpd("POST /api/users", new Zpif("https://example.com/api/users"))));
        root.add(new Z_s6(new Zqpd("GET /api/health", new Zpif("https://example.com/api/health"))));

        assertEquals("https://example.com/api", SelectionResolver.nodeUrl(root), "folder URL");
        assertEquals("api", labelOf(root), "folder label");

        Zqpd direct = new Zqpd("api", new Zpif("https://example.com/api"));
        assertEquals("https://example.com/api", SelectionResolver.nodeUrl(direct), "direct data URL");
        assertEquals("api", labelOf(direct), "direct data label");

        javax.swing.tree.DefaultMutableTreeNode wrapper =
                new javax.swing.tree.DefaultMutableTreeNode(direct);
        assertEquals("https://example.com/api", SelectionResolver.nodeUrl(wrapper), "wrapped data URL");
        assertEquals("api", labelOf(wrapper), "wrapped data label");

        Method descendantUrls = SelectionResolver.class
                .getDeclaredMethod("descendantUrls", TreePath.class);
        descendantUrls.setAccessible(true);

        @SuppressWarnings("unchecked")
        List<String> urls = (List<String>) descendantUrls.invoke(
                null, new TreePath(new Object[]{root}));

        assertEquals(3, urls.size(), "leaf count");
        assertTrue(urls.contains("https://example.com/api/users?page=2"), "query URL");
        assertTrue(urls.contains("https://example.com/api/users"), "POST URL");
        assertTrue(urls.contains("https://example.com/api/health"), "health URL");

        Method normalize = SelectionResolver.class
                .getDeclaredMethod("normalizeUrl", String.class);
        normalize.setAccessible(true);
        assertEquals("http://example.com/a?b=1",
                normalize.invoke(null, "HTTP://Example.COM:80/a?b=1#frag"),
                "URL normalization");
        assertEquals("https://example.com/a",
                normalize.invoke(null, "https://example.com:443/a"),
                "default HTTPS port removal");

        // Folder nodes without their own URLs must be rebuilt from ancestor
        // URLs plus the labels of the missing path segments.
        Z_s6 hostNode = new Z_s6(new Zqpd("example.com", new Zpif("https://example.com")));
        Z_s6 apiNode = new Z_s6(new Zqpd("api", null));
        Z_s6 usersNode = new Z_s6(new Zqpd("users", null));
        hostNode.add(apiNode);
        apiNode.add(usersNode);

        Method urlForPath = SelectionResolver.class.getDeclaredMethod("urlForPath", TreePath.class);
        urlForPath.setAccessible(true);
        assertEquals("https://example.com/api/users",
                urlForPath.invoke(null, new TreePath(new Object[]{hostNode, apiNode, usersNode})),
                "reconstructed folder URL");

        System.out.println("OK: resolver reflection and leaf collection");
    }

    private static String labelOf(Object node) throws Exception
    {
        Method labelOf = SelectionResolver.class.getDeclaredMethod("labelOf", Object.class);
        labelOf.setAccessible(true);
        return (String) labelOf.invoke(null, node);
    }

    private static void assertEquals(Object expected, Object actual, String what)
    {
        if (!String.valueOf(expected).equals(String.valueOf(actual)))
        {
            throw new AssertionError(what + ": expected " + expected + " but was " + actual);
        }
    }

    private static void assertTrue(boolean condition, String what)
    {
        if (!condition)
        {
            throw new AssertionError(what);
        }
    }
}
