package soapui;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A raw HTTP/1.1 request reconstructed from an imported project. Keeping this
 * separate from Montoya lets the URL/header/body logic be tested without Burp.
 */
public final class RawHttpRequest
{
    private static final Set<String> SKIP_HEADERS = Set.of(
            "host",
            "content-length",
            "connection",
            "proxy-connection",
            "transfer-encoding",
            "upgrade",
            "http2-settings"
    );

    /**
     * RFC 9110 token characters. Methods and header names must be tokens;
     * anything else could inject a second request line or header when the raw
     * bytes are handed to Burp.
     */
    private static final Pattern TOKEN = Pattern.compile("[!#$%&'*+\\-.^_`|~0-9A-Za-z]+");

    public final String method;
    public final String url;
    public final String host;
    public final int port;
    public final boolean secure;
    public final String target;
    public final List<ImportedRequest.Header> headers;
    public final String body;

    private RawHttpRequest(String method, String url, String host, int port,
                           boolean secure, String target,
                           List<ImportedRequest.Header> headers, String body)
    {
        this.method = method;
        this.url = url;
        this.host = host;
        this.port = port;
        this.secure = secure;
        this.target = target;
        this.headers = List.copyOf(headers);
        this.body = body;
    }

    public static RawHttpRequest from(ImportedRequest request)
    {
        String method = request.method == null ? "" : request.method.trim().toUpperCase(Locale.ROOT);
        if (!TOKEN.matcher(method).matches())
        {
            throw new IllegalArgumentException("Invalid HTTP method: " + request.method);
        }

        UrlParts parts = parseUrl(request.url);
        List<ImportedRequest.Header> headers = new ArrayList<>();

        for (ImportedRequest.Header header : request.headers)
        {
            if (header == null || header.name() == null)
            {
                continue;
            }
            String name = header.name().trim();
            if (name.isEmpty() || SKIP_HEADERS.contains(name.toLowerCase(Locale.ROOT)))
            {
                continue;
            }
            if (!TOKEN.matcher(name).matches())
            {
                throw new IllegalArgumentException("Invalid header name: " + name);
            }
            headers.add(new ImportedRequest.Header(name, sanitizeHeaderValue(header.value())));
        }

        String body = request.body == null ? "" : request.body;
        if (!body.isEmpty())
        {
            // Captured Content-Length is dropped above so it cannot go stale;
            // always regenerate it for the reconstructed body.
            headers.add(new ImportedRequest.Header(
                    "Content-Length", Integer.toString(body.getBytes(StandardCharsets.UTF_8).length)));
        }

        return new RawHttpRequest(
                method,
                request.url,
                parts.host,
                parts.port,
                parts.secure,
                parts.target,
                headers,
                body);
    }

    private static String sanitizeHeaderValue(String value)
    {
        if (value == null || value.isEmpty())
        {
            return "";
        }

        StringBuilder sanitized = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++)
        {
            char c = value.charAt(i);
            if (c == '\t' || (c >= 0x20 && c != 0x7F))
            {
                sanitized.append(c);
            }
            else
            {
                // CR/LF/NUL and other control characters cannot appear in a
                // header value and could otherwise split the raw request.
                sanitized.append(' ');
            }
        }
        return sanitized.toString();
    }

    public String hostHeader()
    {
        String value = host.indexOf(':') >= 0 ? "[" + host + "]" : host;
        boolean defaultPort = (secure && port == 443) || (!secure && port == 80);
        return defaultPort ? value : value + ":" + port;
    }

    public String toRawString()
    {
        StringBuilder raw = new StringBuilder();
        raw.append(method).append(' ').append(target).append(" HTTP/1.1\r\n");
        raw.append("Host: ").append(hostHeader()).append("\r\n");
        for (ImportedRequest.Header header : headers)
        {
            raw.append(header.name()).append(": ").append(header.value()).append("\r\n");
        }
        raw.append("\r\n");
        if (!body.isEmpty())
        {
            raw.append(body);
        }
        return raw.toString();
    }

    public byte[] toByteArray()
    {
        return toRawString().getBytes(StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------
    // URL parsing
    // ------------------------------------------------------------------

    private static UrlParts parseUrl(String rawUrl)
    {
        String value = rawUrl == null ? "" : rawUrl.trim();
        if (value.isEmpty())
        {
            throw new IllegalArgumentException("Request has no URL");
        }

        String scheme = "https";
        String rest = value;
        int schemeEnd = value.indexOf("://");
        if (schemeEnd > 0)
        {
            scheme = value.substring(0, schemeEnd).toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme))
            {
                throw new IllegalArgumentException("Unsupported URL scheme: " + rawUrl);
            }
            rest = value.substring(schemeEnd + 3);
        }
        else if (value.startsWith("//"))
        {
            rest = value.substring(2);
        }

        int hash = rest.indexOf('#');
        if (hash >= 0)
        {
            rest = rest.substring(0, hash);
        }

        int split = rest.length();
        for (int i = 0; i < rest.length(); i++)
        {
            char c = rest.charAt(i);
            if (c == '/' || c == '?')
            {
                split = i;
                break;
            }
        }

        String authority = rest.substring(0, split);
        String pathAndQuery = rest.substring(split);

        int at = authority.lastIndexOf('@');
        if (at >= 0)
        {
            authority = authority.substring(at + 1);
        }
        if (authority.isEmpty())
        {
            throw new IllegalArgumentException("Request URL has no host: " + rawUrl);
        }

        String host;
        int port = -1;
        if (authority.startsWith("["))
        {
            int close = authority.indexOf(']');
            if (close < 0)
            {
                throw new IllegalArgumentException("Invalid IPv6 host: " + rawUrl);
            }
            host = authority.substring(1, close);
            if (close + 1 < authority.length())
            {
                if (authority.charAt(close + 1) != ':')
                {
                    throw new IllegalArgumentException("Invalid IPv6 host: " + rawUrl);
                }
                port = parsePort(authority.substring(close + 2), rawUrl);
            }
        }
        else
        {
            int colon = authority.lastIndexOf(':');
            if (colon >= 0 && authority.indexOf(':') == colon)
            {
                host = authority.substring(0, colon);
                port = parsePort(authority.substring(colon + 1), rawUrl);
            }
            else
            {
                host = authority;
            }
        }

        if (host.isEmpty())
        {
            throw new IllegalArgumentException("Request URL has no host: " + rawUrl);
        }
        for (int i = 0; i < host.length(); i++)
        {
            char c = host.charAt(i);
            if (c <= 0x20 || c == 0x7F || c == '{' || c == '}')
            {
                throw new IllegalArgumentException(
                        "Request URL has an unresolved or invalid host: " + rawUrl);
            }
        }

        boolean secure = !"http".equals(scheme);
        if (port < 0)
        {
            port = secure ? 443 : 80;
        }

        String path = pathAndQuery;
        String query = "";
        int question = pathAndQuery.indexOf('?');
        if (question >= 0)
        {
            path = pathAndQuery.substring(0, question);
            query = pathAndQuery.substring(question + 1);
        }
        if (path.isEmpty())
        {
            path = "/";
        }
        else if (!path.startsWith("/"))
        {
            path = "/" + path;
        }

        if (hasControlCharacter(path) || hasControlCharacter(query))
        {
            throw new IllegalArgumentException(
                    "Request URL contains control characters: " + rawUrl);
        }

        // A raw request line cannot contain spaces.
        path = path.replace(" ", "%20");
        query = query.replace(" ", "%20");

        String target = query.isEmpty() ? path : path + "?" + query;
        return new UrlParts(host, port, secure, target);
    }

    private static boolean hasControlCharacter(String value)
    {
        for (int i = 0; i < value.length(); i++)
        {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7F)
            {
                return true;
            }
        }
        return false;
    }

    private static int parsePort(String value, String rawUrl)
    {
        if (value.isEmpty())
        {
            return -1;
        }
        for (int i = 0; i < value.length(); i++)
        {
            char c = value.charAt(i);
            if (c < '0' || c > '9')
            {
                throw new IllegalArgumentException("Invalid port in URL: " + rawUrl);
            }
        }
        try
        {
            int port = Integer.parseInt(value);
            if (port < 1 || port > 65535)
            {
                throw new NumberFormatException("out of range");
            }
            return port;
        }
        catch (NumberFormatException e)
        {
            throw new IllegalArgumentException("Invalid port in URL: " + rawUrl);
        }
    }

    private record UrlParts(String host, int port, boolean secure, String target)
    {
    }
}
