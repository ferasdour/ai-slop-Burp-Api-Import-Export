package soapui;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A single HTTP request captured from Burp, reduced to the parts needed to
 * recreate it in SoapUI.
 */
public final class Sample
{
    public final String origin;   // e.g. https://example.com:8443
    public final String method;   // e.g. GET
    public final String path;     // e.g. /api/v1/users (no query)
    public final String query;    // raw query string, no leading '?', may be empty
    public final String body;     // request body as text, may be empty
    public final String url;      // full URL including query
    public final Map<String, String> headers;

    public Sample(String origin, String method, String path, String query, String body, Map<String, String> headers, String url)
    {
        this.origin = origin;
        this.method = method;
        this.path = path;
        this.query = query == null ? "" : query;
        this.body = body == null ? "" : body;
        this.url = url;
        this.headers = headers == null ? new LinkedHashMap<>() : new LinkedHashMap<>(headers);
    }
}
