package soapui;

import java.util.List;

/**
 * A request parsed from an exported SoapUI project or Postman collection.
 * This is deliberately independent of the Montoya API so the parsers can be
 * unit-tested outside Burp.
 */
public final class ImportedRequest
{
    public record Header(String name, String value)
    {
    }

    public final String name;
    public final String method;
    public final String url;
    public final List<Header> headers;
    public final String body;

    public ImportedRequest(String name, String method, String url,
                           List<Header> headers, String body)
    {
        this.name = name == null ? "" : name;
        this.method = method == null || method.isBlank() ? "GET" : method.trim();
        this.url = url == null ? "" : url.trim();
        this.headers = headers == null ? List.of() : List.copyOf(headers);
        this.body = body == null ? "" : body;
    }

    public String header(String headerName)
    {
        if (headerName == null)
        {
            return null;
        }
        for (Header header : headers)
        {
            if (header.name() != null && header.name().equalsIgnoreCase(headerName))
            {
                return header.value();
            }
        }
        return null;
    }
}
