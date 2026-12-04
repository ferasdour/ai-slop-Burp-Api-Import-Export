package soapui;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses Postman collections in both modern v2.1 ("item") and legacy v1
 * ("requests") form. Supporting v1 matters because SoapUI's bundled Postman
 * plugin only understands v1.
 */
public final class PostmanCollectionImporter
{
    public record Result(List<ImportedRequest> requests, List<String> warnings)
    {
    }

    private static final Pattern VARIABLE = Pattern.compile("\\{\\{\\s*([^{}]+?)\\s*}}");

    private PostmanCollectionImporter()
    {
    }

    public static Result parse(Path file) throws Exception
    {
        return parse(Files.readString(file, StandardCharsets.UTF_8));
    }

    public static Result parse(String json) throws Exception
    {
        Object parsed = JsonParser.parse(json);
        if (!(parsed instanceof Map<?, ?> rawRoot))
        {
            throw new IllegalArgumentException("Postman collection must be a JSON object");
        }

        Map<String, Object> root = stringMap(rawRoot);
        Map<String, String> variables = collectionVariables(root);
        List<ImportedRequest> requests = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        // Prefer v2.1 items when both shapes are present, so hybrid files do
        // not import every request twice.
        if (root.get("item") instanceof List<?> items)
        {
            collectItems(items, variables, root.get("auth"), requests, warnings);
        }
        else if (root.get("requests") instanceof List<?> legacyRequests)
        {
            for (Object value : legacyRequests)
            {
                if (value instanceof Map<?, ?> request)
                {
                    ImportedRequest imported = parseV1Request(stringMap(request), variables, warnings);
                    if (imported != null)
                    {
                        requests.add(imported);
                    }
                }
            }
        }
        else
        {
            warnings.add("The JSON file contains neither Postman v2.1 'item' nor v1 'requests' arrays.");
        }

        return new Result(requests, warnings);
    }

    // ------------------------------------------------------------------
    // v2.1
    // ------------------------------------------------------------------

    private static void collectItems(List<?> items, Map<String, String> variables,
                                     Object inheritedAuth, List<ImportedRequest> requests,
                                     List<String> warnings)
    {
        for (Object value : items)
        {
            if (!(value instanceof Map<?, ?> rawItem))
            {
                continue;
            }

            Map<String, Object> item = stringMap(rawItem);
            Object itemAuth = resolveAuth(item.get("auth"), inheritedAuth);
            if (item.get("request") instanceof Map<?, ?> rawRequest)
            {
                ImportedRequest imported = parseV2Request(
                        item, stringMap(rawRequest), variables, itemAuth, warnings);
                if (imported != null)
                {
                    requests.add(imported);
                }
            }
            else if (item.get("item") instanceof List<?> children)
            {
                collectItems(children, variables, itemAuth, requests, warnings);
            }
        }
    }

    private static ImportedRequest parseV2Request(Map<String, Object> item,
                                                  Map<String, Object> request,
                                                  Map<String, String> variables,
                                                  Object inheritedAuth,
                                                  List<String> warnings)
    {
        String method = text(request.get("method"), "GET").toUpperCase(Locale.ROOT);
        String url = v2Url(request.get("url"), variables);
        if (url.isEmpty())
        {
            warnings.add("Skipped a Postman request without a usable URL: "
                    + text(item.get("name"), method));
            return null;
        }

        List<ImportedRequest.Header> headers = v2Headers(request.get("header"), variables);
        String body = v2Body(request.get("body"), headers, variables, warnings);
        url = applyAuth(request.get("auth"), inheritedAuth, headers, url, variables);

        String name = text(item.get("name"), method + " " + pathOf(url));
        return new ImportedRequest(name, method, url, headers, body);
    }

    private static String v2Url(Object value, Map<String, String> variables)
    {
        if (value instanceof String string)
        {
            return normalizeUrl(substitute(string, variables));
        }
        if (!(value instanceof Map<?, ?> rawUrl))
        {
            return "";
        }

        Map<String, Object> url = stringMap(rawUrl);
        String raw = text(url.get("raw"), "");
        if (!raw.isEmpty())
        {
            return normalizeUrl(substitute(raw, variables));
        }

        String protocol = text(url.get("protocol"), "https");
        String host = host(url.get("host"));
        if (host.indexOf(':') >= 0 && !host.startsWith("["))
        {
            host = "[" + host + "]";
        }
        String port = text(url.get("port"), "");
        String path = path(url.get("path"));
        String query = query(url.get("query"));

        StringBuilder built = new StringBuilder();
        built.append(protocol).append("://").append(host);
        if (!port.isEmpty())
        {
            built.append(':').append(port);
        }
        if (!path.isEmpty())
        {
            built.append(path.startsWith("/") ? path : "/" + path);
        }
        if (!query.isEmpty())
        {
            built.append('?').append(query);
        }
        return normalizeUrl(substitute(built.toString(), variables));
    }

    private static String host(Object value)
    {
        if (value instanceof List<?> parts)
        {
            List<String> strings = new ArrayList<>();
            for (Object part : parts)
            {
                strings.add(text(part, ""));
            }
            return String.join(".", strings);
        }
        return text(value, "");
    }

    private static String path(Object value)
    {
        if (value instanceof List<?> parts)
        {
            List<String> strings = new ArrayList<>();
            for (Object part : parts)
            {
                strings.add(text(part, ""));
            }
            return "/" + String.join("/", strings);
        }
        return text(value, "");
    }

    private static String query(Object value)
    {
        if (!(value instanceof List<?> entries))
        {
            return "";
        }

        StringBuilder query = new StringBuilder();
        for (Object entry : entries)
        {
            if (!(entry instanceof Map<?, ?> rawEntry))
            {
                continue;
            }
            Map<String, Object> parameter = stringMap(rawEntry);
            if (Boolean.TRUE.equals(parameter.get("disabled")))
            {
                continue;
            }
            String key = text(parameter.get("key"), "");
            if (key.isEmpty())
            {
                continue;
            }
            if (query.length() > 0)
            {
                query.append('&');
            }
            query.append(key);
            Object parameterValue = parameter.get("value");
            if (parameterValue != null && !"null".equals(String.valueOf(parameterValue)))
            {
                query.append('=').append(text(parameterValue, ""));
            }
        }
        return query.toString();
    }

    private static List<ImportedRequest.Header> v2Headers(Object value,
                                                          Map<String, String> variables)
    {
        List<ImportedRequest.Header> headers = new ArrayList<>();
        if (!(value instanceof List<?> entries))
        {
            return headers;
        }

        for (Object entry : entries)
        {
            if (!(entry instanceof Map<?, ?> rawEntry))
            {
                continue;
            }
            Map<String, Object> header = stringMap(rawEntry);
            if (Boolean.TRUE.equals(header.get("disabled")))
            {
                continue;
            }
            String name = text(header.get("key"), "");
            if (name.isEmpty())
            {
                continue;
            }
            String headerValue = substitute(text(header.get("value"), ""), variables);
            headers.add(new ImportedRequest.Header(name, headerValue));
        }
        return headers;
    }

    private static String v2Body(Object value, List<ImportedRequest.Header> headers,
                                 Map<String, String> variables, List<String> warnings)
    {
        if (!(value instanceof Map<?, ?> rawBody))
        {
            return "";
        }

        Map<String, Object> body = stringMap(rawBody);
        String mode = text(body.get("mode"), "").toLowerCase(Locale.ROOT);
        switch (mode)
        {
            case "raw":
                return substitute(text(body.get("raw"), ""), variables);

            case "urlencoded":
            {
                String encoded = encodeForm(body.get("urlencoded"), variables);
                ensureHeader(headers, "Content-Type", "application/x-www-form-urlencoded");
                return encoded;
            }

            case "graphql":
            {
                Map<String, Object> graphql = new LinkedHashMap<>();
                Object graphqlValue = body.get("graphql");
                Object variablesValue = body.get("variables");
                if (graphqlValue instanceof Map<?, ?> rawGraphql)
                {
                    Map<String, Object> graphqlBody = stringMap(rawGraphql);
                    graphql.put("query",
                            substitute(text(graphqlBody.get("query"), ""), variables));
                    variablesValue = graphqlBody.get("variables");
                }
                else
                {
                    graphql.put("query",
                            substitute(text(graphqlValue, ""), variables));
                }

                Object graphqlVariables = graphqlVariables(variablesValue, variables);
                if (graphqlVariables != null)
                {
                    graphql.put("variables", graphqlVariables);
                }
                ensureHeader(headers, "Content-Type", "application/json");
                return Json.write(graphql);
            }

            case "formdata":
            {
                warnings.add("Postman form-data bodies are not fully supported; "
                        + "text fields were imported as a form body.");
                String encoded = encodeForm(body.get("formdata"), variables);
                ensureHeader(headers, "Content-Type", "application/x-www-form-urlencoded");
                return encoded;
            }

            case "file":
                warnings.add("Postman file bodies cannot be imported into Burp as text.");
                return "";

            default:
                return substitute(text(body.get("raw"), ""), variables);
        }
    }

    /**
     * Postman stores GraphQL variables either as a JSON object or as a JSON
     * string. A real GraphQL request needs an object, so parse the string form
     * when possible and keep the original text if it is not valid JSON.
     */
    private static Object graphqlVariables(Object value, Map<String, String> variables)
    {
        if (value == null)
        {
            return null;
        }
        if (value instanceof Map<?, ?> map)
        {
            String json = substitute(Json.write(map), variables);
            try
            {
                return JsonParser.parse(json);
            }
            catch (RuntimeException ignored)
            {
                return json;
            }
        }
        if (value instanceof String string)
        {
            String substituted = substitute(string, variables);
            if (substituted.isBlank())
            {
                return null;
            }
            try
            {
                Object parsed = JsonParser.parse(substituted);
                return parsed instanceof Map<?, ?> || parsed instanceof List<?>
                        ? parsed
                        : substituted;
            }
            catch (RuntimeException ignored)
            {
                return substituted;
            }
        }
        return value;
    }

    private static String encodeForm(Object value, Map<String, String> variables)
    {
        if (!(value instanceof List<?> entries))
        {
            return "";
        }

        StringBuilder form = new StringBuilder();
        for (Object entry : entries)
        {
            if (!(entry instanceof Map<?, ?> rawEntry))
            {
                continue;
            }
            Map<String, Object> field = stringMap(rawEntry);
            if (Boolean.TRUE.equals(field.get("disabled")))
            {
                continue;
            }
            String key = text(field.get("key"), "");
            if (key.isEmpty())
            {
                continue;
            }
            if (form.length() > 0)
            {
                form.append('&');
            }
            form.append(encode(key)).append('=')
                    .append(encode(substitute(text(field.get("value"), ""), variables)));
        }
        return form.toString();
    }

    // ------------------------------------------------------------------
    // v1
    // ------------------------------------------------------------------

    private static ImportedRequest parseV1Request(Map<String, Object> request,
                                                  Map<String, String> variables,
                                                  List<String> warnings)
    {
        String url = normalizeUrl(substitute(text(request.get("url"), ""), variables));
        if (url.isEmpty())
        {
            warnings.add("Skipped a Postman v1 request without a URL: "
                    + text(request.get("name"), ""));
            return null;
        }

        String method = text(request.get("method"), "GET").toUpperCase(Locale.ROOT);
        String name = text(request.get("name"), method + " " + pathOf(url));
        String body = substitute(text(request.get("rawModeData"), ""), variables);

        List<ImportedRequest.Header> headers = new ArrayList<>();
        String headerBlock = text(request.get("headers"), "");
        for (String line : headerBlock.split("\\r?\\n"))
        {
            int colon = line.indexOf(':');
            if (colon <= 0)
            {
                continue;
            }
            String headerName = line.substring(0, colon).trim();
            String headerValue = line.substring(colon + 1).trim();
            if (!headerName.isEmpty())
            {
                headers.add(new ImportedRequest.Header(
                        headerName, substitute(headerValue, variables)));
            }
        }

        return new ImportedRequest(name, method, url, headers, body);
    }

    // ------------------------------------------------------------------
    // Auth
    // ------------------------------------------------------------------

    /**
     * Applies Postman's auth inheritance rules: a concrete auth block wins,
     * "inherit" keeps the parent block, and "noauth" explicitly clears it.
     */
    private static Object resolveAuth(Object candidate, Object inherited)
    {
        if (candidate instanceof Map<?, ?> rawAuth)
        {
            String type = text(stringMap(rawAuth).get("type"), "");
            if ("noauth".equalsIgnoreCase(type))
            {
                return null;
            }
            if (!type.isEmpty() && !"inherit".equalsIgnoreCase(type))
            {
                return candidate;
            }
        }
        return inherited;
    }

    private static String applyAuth(Object authValue, Object inheritedAuth,
                                    List<ImportedRequest.Header> headers,
                                    String url,
                                    Map<String, String> variables)
    {
        Object value = resolveAuth(authValue, inheritedAuth);
        if (!(value instanceof Map<?, ?> rawAuth))
        {
            return url;
        }

        Map<String, Object> auth = stringMap(rawAuth);
        String type = text(auth.get("type"), "").toLowerCase(Locale.ROOT);
        switch (type)
        {
            case "bearer":
            {
                String token = authValue(auth, "bearer", "token");
                if (!token.isEmpty() && header(headers, "Authorization") == null)
                {
                    headers.add(new ImportedRequest.Header(
                            "Authorization", "Bearer " + substitute(token, variables)));
                }
                break;
            }

            case "basic":
            {
                String username = substitute(
                        authValue(auth, "basic", "username"), variables);
                String password = substitute(
                        authValue(auth, "basic", "password"), variables);
                if ((!username.isEmpty() || !password.isEmpty())
                        && header(headers, "Authorization") == null)
                {
                    String credentials = username + ":" + password;
                    String encoded = Base64.getEncoder().encodeToString(
                            credentials.getBytes(StandardCharsets.UTF_8));
                    headers.add(new ImportedRequest.Header(
                            "Authorization", "Basic " + encoded));
                }
                break;
            }

            case "apikey":
            {
                String key = authValue(auth, "apikey", "key");
                String apiKey = authValue(auth, "apikey", "value");
                String in = authValue(auth, "apikey", "in");
                if (!key.isEmpty() && !apiKey.isEmpty())
                {
                    if ("query".equalsIgnoreCase(in))
                    {
                        url = appendQuery(url, key, substitute(apiKey, variables));
                    }
                    else if (header(headers, key) == null)
                    {
                        headers.add(new ImportedRequest.Header(
                                key, substitute(apiKey, variables)));
                    }
                }
                break;
            }

            default:
                break;
        }
        return url;
    }

    private static String authValue(Map<String, Object> auth, String type, String key)
    {
        Object value = auth.get(type);
        if (value instanceof List<?> entries)
        {
            for (Object entry : entries)
            {
                if (entry instanceof Map<?, ?> rawEntry)
                {
                    Map<String, Object> field = stringMap(rawEntry);
                    if (key.equalsIgnoreCase(text(field.get("key"), "")))
                    {
                        return text(field.get("value"), "");
                    }
                }
            }
        }
        else if (value instanceof Map<?, ?> rawMap)
        {
            return text(stringMap(rawMap).get(key), "");
        }
        return "";
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static Map<String, String> collectionVariables(Map<String, Object> root)
    {
        Map<String, String> variables = new LinkedHashMap<>();
        Object value = root.get("variable");
        if (value instanceof List<?> entries)
        {
            for (Object entry : entries)
            {
                if (entry instanceof Map<?, ?> rawEntry)
                {
                    Map<String, Object> variable = stringMap(rawEntry);
                    String key = text(variable.get("key"), "");
                    if (!key.isEmpty())
                    {
                        variables.put(key, text(variable.get("value"), ""));
                    }
                }
            }
        }
        return variables;
    }

    private static String substitute(String value, Map<String, String> variables)
    {
        if (value == null || value.isEmpty() || variables.isEmpty())
        {
            return value == null ? "" : value;
        }

        Matcher matcher = VARIABLE.matcher(value);
        StringBuffer result = new StringBuffer();
        while (matcher.find())
        {
            String replacement = variables.get(matcher.group(1));
            matcher.appendReplacement(result,
                    Matcher.quoteReplacement(replacement == null ? matcher.group(0) : replacement));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    private static String normalizeUrl(String value)
    {
        String url = value == null ? "" : value.trim();
        if (url.isEmpty() || url.startsWith("/"))
        {
            return url;
        }
        if (url.indexOf("://") < 0)
        {
            url = "https://" + url;
        }
        return url;
    }

    private static String appendQuery(String url, String key, String value)
    {
        String separator = url.indexOf('?') >= 0 ? "&" : "?";
        return url + separator + encode(key) + "=" + encode(value);
    }

    private static void ensureHeader(List<ImportedRequest.Header> headers, String name, String value)
    {
        if (header(headers, name) == null)
        {
            headers.add(new ImportedRequest.Header(name, value));
        }
    }

    private static String header(List<ImportedRequest.Header> headers, String name)
    {
        for (ImportedRequest.Header header : headers)
        {
            if (header.name() != null && header.name().equalsIgnoreCase(name))
            {
                return header.value();
            }
        }
        return null;
    }

    private static String encode(String value)
    {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8)
                .replace("+", "%20");
    }

    private static String pathOf(String url)
    {
        int scheme = url.indexOf("://");
        int start = scheme >= 0 ? url.indexOf('/', scheme + 3) : 0;
        if (start < 0)
        {
            return "/";
        }
        int question = url.indexOf('?', start);
        return question >= 0 ? url.substring(start, question) : url.substring(start);
    }

    private static String text(Object value, String fallback)
    {
        if (value == null)
        {
            return fallback;
        }
        String text = String.valueOf(value);
        return text.isEmpty() || "null".equals(text) ? fallback : text;
    }

    private static Map<String, Object> stringMap(Map<?, ?> map)
    {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet())
        {
            result.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return result;
    }
}
