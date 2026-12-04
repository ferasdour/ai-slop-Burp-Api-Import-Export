package soapui;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Builds a Postman Collection v2.1 JSON document from captured requests.
 *
 * The collection is grouped by origin, then by the first path segment, so a
 * large site-map export stays navigable. Every request uses its captured
 * absolute URL, headers, and raw body.
 */
public final class PostmanCollectionBuilder
{
    private static final String SCHEMA_21 =
            "https://schema.getpostman.com/json/collection/v2.1.0/collection.json";

    /**
     * Headers that Postman (or its HTTP client) must generate itself.
     */
    private static final Set<String> SKIP_HEADERS = Set.of(
            "host",
            "content-length",
            "connection",
            "proxy-connection",
            "transfer-encoding",
            "expect",
            "upgrade",
            "http2-settings",
            "accept-encoding"
    );

    public String build(String collectionName, List<Sample> samples)
    {
        Map<String, Object> root = new LinkedHashMap<>();

        Map<String, Object> info = new LinkedHashMap<>();
        info.put("_postman_id", UUID.randomUUID().toString());
        info.put("name", collectionName);
        info.put("description", "Generated from the Burp Suite site map");
        info.put("schema", SCHEMA_21);
        root.put("info", info);

        Map<String, List<Sample>> byOrigin = new TreeMap<>();
        for (Sample sample : samples)
        {
            byOrigin.computeIfAbsent(sample.origin, key -> new ArrayList<>()).add(sample);
        }

        List<Object> collectionItems = new ArrayList<>();
        for (Map.Entry<String, List<Sample>> origin : byOrigin.entrySet())
        {
            Map<String, Object> folder = new LinkedHashMap<>();
            folder.put("name", origin.getKey());
            folder.put("description", "Burp site-map requests for " + origin.getKey());
            folder.put("item", buildOriginItems(origin.getValue()));
            collectionItems.add(folder);
        }

        root.put("item", collectionItems);
        return Json.write(root);
    }

    private List<Object> buildOriginItems(List<Sample> samples)
    {
        Map<String, List<Sample>> byFolder = new TreeMap<>();
        for (Sample sample : samples)
        {
            byFolder.computeIfAbsent(firstSegment(sample.path), key -> new ArrayList<>()).add(sample);
        }

        List<Object> items = new ArrayList<>();

        List<Sample> rootSamples = byFolder.remove("");
        if (rootSamples != null)
        {
            items.addAll(buildRequestItems(rootSamples));
        }

        for (Map.Entry<String, List<Sample>> entry : byFolder.entrySet())
        {
            Map<String, Object> folder = new LinkedHashMap<>();
            folder.put("name", "/" + entry.getKey());
            folder.put("description", "Requests under /" + entry.getKey());
            folder.put("item", buildRequestItems(entry.getValue()));
            items.add(folder);
        }

        return items;
    }

    private List<Object> buildRequestItems(List<Sample> samples)
    {
        List<Object> items = new ArrayList<>();
        Set<String> usedNames = new HashSet<>();
        for (Sample sample : samples)
        {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", uniqueName(requestName(sample), usedNames));
            item.put("request", buildRequest(sample));
            item.put("response", new ArrayList<>());
            items.add(item);
        }
        return items;
    }

    private Map<String, Object> buildRequest(Sample sample)
    {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("method", sample.method);

        List<Object> headers = new ArrayList<>();
        for (Map.Entry<String, String> header : sample.headers.entrySet())
        {
            String name = header.getKey();
            if (name == null || name.isEmpty() || SKIP_HEADERS.contains(name.toLowerCase()))
            {
                continue;
            }

            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("key", name);
            entry.put("value", header.getValue() == null ? "" : header.getValue());
            entry.put("type", "text");
            headers.add(entry);
        }
        request.put("header", headers);

        String url = sample.url;
        if (url == null || url.isEmpty())
        {
            url = sample.origin + sample.path
                    + (sample.query.isEmpty() ? "" : "?" + sample.query);
        }
        request.put("url", url);

        if (sample.body != null && !sample.body.isEmpty())
        {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("mode", "raw");
            body.put("raw", sample.body);

            Map<String, Object> rawOptions = new LinkedHashMap<>();
            rawOptions.put("language", bodyLanguage(sample));
            Map<String, Object> options = new LinkedHashMap<>();
            options.put("raw", rawOptions);
            body.put("options", options);

            request.put("body", body);
        }

        return request;
    }

    // ------------------------------------------------------------------
    // Naming and grouping
    // ------------------------------------------------------------------

    private static String firstSegment(String path)
    {
        if (path == null)
        {
            return "";
        }

        String value = path;
        while (value.startsWith("/"))
        {
            value = value.substring(1);
        }
        if (value.isEmpty())
        {
            return "";
        }

        int slash = value.indexOf('/');
        String segment = slash >= 0 ? value.substring(0, slash) : value;
        try
        {
            segment = URLDecoder.decode(segment, StandardCharsets.UTF_8);
        }
        catch (IllegalArgumentException ignored)
        {
            // Keep the raw segment if it is not valid percent-encoding.
        }
        return segment;
    }

    private static String requestName(Sample sample)
    {
        StringBuilder name = new StringBuilder(sample.method).append(' ').append(sample.path);
        String query = sample.query == null ? "" : sample.query;
        if (!query.isEmpty())
        {
            String suffix = query.length() > 80 ? query.substring(0, 80) + "..." : query;
            name.append(" ?").append(suffix);
        }
        return name.toString();
    }

    private static String uniqueName(String name, Set<String> used)
    {
        String candidate = name;
        int counter = 2;
        while (!used.add(candidate))
        {
            candidate = name + " (" + counter++ + ")";
        }
        return candidate;
    }

    private static String bodyLanguage(Sample sample)
    {
        String contentType = "";
        for (Map.Entry<String, String> header : sample.headers.entrySet())
        {
            if ("content-type".equalsIgnoreCase(header.getKey()))
            {
                contentType = header.getValue() == null ? "" : header.getValue().toLowerCase();
                break;
            }
        }

        if (contentType.contains("json"))
        {
            return "json";
        }
        if (contentType.contains("xml"))
        {
            return "xml";
        }
        if (contentType.contains("html"))
        {
            return "html";
        }
        if (contentType.contains("javascript"))
        {
            return "javascript";
        }
        return "text";
    }
}
