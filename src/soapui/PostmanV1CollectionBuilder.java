package soapui;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Builds a legacy Postman Collection v1 document.
 *
 * SoapUI's bundled Postman plugin (readyapi-postman-1.0.1) only reads the v1
 * shape: a top-level "requests" array whose entries have "url", "method",
 * "headers", and "rawModeData". A modern v2.1 collection has "item" instead,
 * which is why SoapUI reports:
 *
 *   JSONObject["requests"] is not a JSONArray
 *
 * This builder produces the v1 shape so SoapUI can import the collection.
 * The v2.1 builder remains the right choice for Postman and Newman.
 */
public final class PostmanV1CollectionBuilder
{
    /** Headers that Postman (or its HTTP client) must generate itself. */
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
        String collectionId = UUID.randomUUID().toString();

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("id", collectionId);
        root.put("name", collectionName);
        root.put("description", "Generated from the Burp Suite site map");
        root.put("order", new ArrayList<>());
        root.put("folders", new ArrayList<>());

        List<Object> requests = new ArrayList<>();
        for (Sample sample : samples)
        {
            requests.add(buildRequest(sample, collectionId));
        }
        root.put("requests", requests);

        return Json.write(root);
    }

    private Map<String, Object> buildRequest(Sample sample, String collectionId)
    {
        String body = sample.body == null ? "" : sample.body;

        Map<String, Object> request = new LinkedHashMap<>();
        request.put("id", UUID.randomUUID().toString());
        request.put("name", requestName(sample));
        request.put("description", "");
        request.put("collectionId", collectionId);
        request.put("method", sample.method);
        String url = sample.url;
        if (url == null || url.isEmpty())
        {
            url = sample.origin + sample.path
                    + (sample.query.isEmpty() ? "" : "?" + sample.query);
        }
        request.put("url", url);
        request.put("headers", headerBlock(sample.headers));
        request.put("data", "");
        request.put("dataMode", "raw");
        request.put("rawModeData", body);
        request.put("preRequestScript", "");
        request.put("tests", "");
        request.put("responses", new ArrayList<>());
        return request;
    }

    private static String headerBlock(Map<String, String> headers)
    {
        StringBuilder block = new StringBuilder();
        if (headers == null)
        {
            return "";
        }

        for (Map.Entry<String, String> header : headers.entrySet())
        {
            String name = header.getKey();
            if (name == null || name.isEmpty() || SKIP_HEADERS.contains(name.toLowerCase()))
            {
                continue;
            }

            String value = header.getValue() == null ? "" : header.getValue();
            value = value.replace('\r', ' ').replace('\n', ' ');
            if (block.length() > 0)
            {
                block.append('\n');
            }
            block.append(name).append(": ").append(value);
        }
        return block.toString();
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
}
