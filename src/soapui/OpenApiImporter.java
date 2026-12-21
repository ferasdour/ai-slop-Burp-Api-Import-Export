package soapui;

import java.io.ByteArrayOutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Imports OpenAPI 3.0/3.1 and Swagger 2.0 definitions (JSON) as sample
 * requests. Only local "#/..." references are resolved; external references
 * are never fetched.
 */
public final class OpenApiImporter
{
    public record Result(List<ImportedRequest> requests, List<String> warnings)
    {
    }

    private static final List<String> METHODS = List.of(
            "get", "post", "put", "patch", "delete", "head", "options", "trace");
    private static final Pattern PATH_VARIABLE = Pattern.compile("\\{([^{}]+)}");
    private static final String PLACEHOLDER_HOST = "http://localhost";
    private static final String MULTIPART_BOUNDARY = "----BurpSiteMapBoundary7MA4YWxkTrZu0gW";
    private static final int MAX_DEPTH = 32;

    private OpenApiImporter()
    {
    }

    /**
     * Returns true when the content is a JSON object with a top-level
     * "openapi" or "swagger" string. Malformed JSON returns false so the
     * caller's chosen parser can report the syntax error.
     */
    public static boolean looksLikeOpenApi(String content)
    {
        if (content == null)
        {
            return false;
        }
        String trimmed = stripBom(content).stripLeading();
        if (!trimmed.startsWith("{"))
        {
            return false;
        }
        try
        {
            Object parsed = JsonParser.parse(content);
            if (parsed instanceof Map<?, ?> root)
            {
                return root.get("openapi") instanceof String
                        || root.get("swagger") instanceof String;
            }
        }
        catch (RuntimeException ignored)
        {
            // Let the regular parser report syntax errors.
        }
        return false;
    }

    public static Result parse(Path file) throws Exception
    {
        return parse(Files.readString(file, StandardCharsets.UTF_8));
    }

    public static Result parse(String json) throws Exception
    {
        if (json == null || stripBom(json).isBlank())
        {
            throw new IllegalArgumentException("The file is empty.");
        }

        String trimmed = stripBom(json).stripLeading();
        if (!trimmed.startsWith("{"))
        {
            String lower = trimmed.toLowerCase(Locale.ROOT);
            if (lower.startsWith("openapi:") || lower.startsWith("swagger:")
                    || lower.startsWith("---"))
            {
                throw new IllegalArgumentException(
                        "OpenAPI YAML is not supported; convert the definition to JSON and import it again.");
            }
        }

        Object parsed = JsonParser.parse(json);
        if (!(parsed instanceof Map<?, ?> rawRoot))
        {
            throw new IllegalArgumentException(
                    "An OpenAPI/Swagger definition must be a JSON object.");
        }

        Map<String, Object> root = stringMap(rawRoot);
        if (root.get("openapi") instanceof String version)
        {
            if (!version.startsWith("3."))
            {
                throw new IllegalArgumentException("Unsupported OpenAPI version '" + version
                        + "'. Supported versions: OpenAPI 3.0/3.1 and Swagger 2.0.");
            }
            return new Parser(root, false).parse();
        }
        if (root.get("swagger") instanceof String version)
        {
            if (!"2.0".equals(version))
            {
                throw new IllegalArgumentException("Unsupported Swagger version '" + version
                        + "'. Supported versions: Swagger 2.0 and OpenAPI 3.0/3.1.");
            }
            return new Parser(root, true).parse();
        }

        String hint = root.containsKey("item") || root.containsKey("requests")
                ? " This looks like a Postman collection; use \"Import Postman collection...\" instead."
                : "";
        throw new IllegalArgumentException(
                "Not an OpenAPI/Swagger definition: missing \"openapi\" or \"swagger\" field." + hint);
    }

    // ------------------------------------------------------------------
    // Parser state
    // ------------------------------------------------------------------

    private static final class Parser
    {
        private final Map<String, Object> root;
        private final boolean swagger2;
        private final Set<String> warnings = new LinkedHashSet<>();
        private final Set<String> authSchemes = new LinkedHashSet<>();
        private final Set<String> pathVariableWarnings = new LinkedHashSet<>();
        private int compositionChoices;
        private boolean oauthUsed;
        private boolean skippedBodyTypeWarned;

        Parser(Map<String, Object> root, boolean swagger2)
        {
            this.root = root;
            this.swagger2 = swagger2;
        }

        Result parse()
        {
            List<ImportedRequest> requests = new ArrayList<>();
            Map<String, Object> paths = asMap(root.get("paths"));
            if (paths == null || paths.isEmpty())
            {
                warnings.add("The definition contains no paths.");
                return new Result(requests, List.copyOf(warnings));
            }

            Object rootServers = root.get("servers");
            for (Map.Entry<String, Object> entry : paths.entrySet())
            {
                String path = entry.getKey();
                Map<String, Object> pathItem = derefMap(entry.getValue());
                if (pathItem == null)
                {
                    continue;
                }
                Object pathParameters = pathItem.get("parameters");
                Object pathServers = pathItem.get("servers");
                for (String method : METHODS)
                {
                    Object operationValue = pathItem.get(method);
                    if (!(operationValue instanceof Map<?, ?> rawOperation))
                    {
                        continue;
                    }
                    ImportedRequest request = buildOperation(
                            path, method, stringMap(rawOperation),
                            pathParameters, pathServers, rootServers);
                    if (request != null)
                    {
                        requests.add(request);
                    }
                }
            }

            if (compositionChoices > 0)
            {
                warnings.add(compositionChoices + " schema(s) use oneOf/anyOf; sample bodies "
                        + "use the first alternative (merged with any common properties).");
            }
            if (oauthUsed)
            {
                warnings.add("OAuth2/OpenID Connect is not executed; placeholder bearer "
                        + "tokens were added.");
            }
            if (!authSchemes.isEmpty())
            {
                warnings.add("Placeholder authentication values were added for: "
                        + String.join(", ", authSchemes) + ". Replace them before sending.");
            }
            return new Result(requests, List.copyOf(warnings));
        }

        private ImportedRequest buildOperation(String path, String method,
                                               Map<String, Object> operation,
                                               Object pathParameters,
                                               Object pathServers,
                                               Object rootServers)
        {
            String baseUrl = swagger2
                    ? swaggerBaseUrl(operation)
                    : openApiBaseUrl(firstNonEmptyList(operation.get("servers"),
                            pathServers, rootServers));

            List<Map<String, Object>> parameters = mergeParameters(pathParameters,
                    operation.get("parameters"));

            Map<String, Object> pathSamples = new LinkedHashMap<>();
            List<String[]> queryPairs = new ArrayList<>();
            List<ImportedRequest.Header> headers = new ArrayList<>();
            List<String[]> cookies = new ArrayList<>();
            List<Map<String, Object>> formParameters = new ArrayList<>();
            Map<String, Object> bodyParameter = null;

            for (Map<String, Object> parameter : parameters)
            {
                String location = text(parameter.get("in"), "").toLowerCase(Locale.ROOT);
                String name = text(parameter.get("name"), "");
                if (swagger2 && "body".equals(location))
                {
                    bodyParameter = parameter;
                    continue;
                }
                if (swagger2 && "formdata".equals(location))
                {
                    formParameters.add(parameter);
                    continue;
                }
                if (name.isEmpty())
                {
                    continue;
                }

                Object sample = parameterSample(parameter);
                switch (location)
                {
                    case "path" -> pathSamples.put(name, sample);
                    case "query" -> appendQueryParameter(queryPairs, parameter, sample);
                    case "header" -> headers.add(new ImportedRequest.Header(
                            name, headerText(sample)));
                    case "cookie" -> cookies.add(new String[]{name, scalarText(sample)});
                    default ->
                    {
                        // Unknown parameter location; ignore.
                    }
                }
            }

            String resolvedPath = resolvePath(path, pathSamples);
            String url = joinUrl(baseUrl, resolvedPath);

            Body body;
            if (swagger2)
            {
                body = swaggerBody(operation, bodyParameter, formParameters);
            }
            else
            {
                body = openApiBody(operation);
            }
            if (!body.content.isEmpty() && !body.contentType.isEmpty())
            {
                ensureHeader(headers, "Content-Type", body.contentType);
            }

            applySecurity(operation, headers, queryPairs, cookies);

            if (!cookies.isEmpty())
            {
                StringBuilder cookieHeader = new StringBuilder();
                String existing = header(headers, "Cookie");
                if (existing != null)
                {
                    cookieHeader.append(existing);
                }
                for (String[] cookie : cookies)
                {
                    if (cookieHeader.length() > 0)
                    {
                        cookieHeader.append("; ");
                    }
                    cookieHeader.append(cookie[0]).append('=').append(cookie[1]);
                }
                if (existing != null)
                {
                    headers.removeIf(h -> h.name().equalsIgnoreCase("Cookie"));
                }
                headers.add(new ImportedRequest.Header("Cookie", cookieHeader.toString()));
            }

            if (!queryPairs.isEmpty())
            {
                StringBuilder query = new StringBuilder();
                for (String[] pair : queryPairs)
                {
                    if (query.length() > 0)
                    {
                        query.append('&');
                    }
                    query.append(pair[0]).append('=').append(pair[1]);
                }
                url = url + (url.indexOf('?') >= 0 ? "&" : "?") + query;
            }

            String name = text(operation.get("operationId"), "");
            if (name.isEmpty())
            {
                name = method.toUpperCase(Locale.ROOT) + " " + path;
            }
            return new ImportedRequest(name, method.toUpperCase(Locale.ROOT),
                    url, headers, body.content);
        }

        private List<Map<String, Object>> mergeParameters(Object pathParameters,
                                                          Object operationParameters)
        {
            Map<String, Map<String, Object>> merged = new LinkedHashMap<>();
            addParameters(merged, pathParameters);
            addParameters(merged, operationParameters);
            return new ArrayList<>(merged.values());
        }

        private void addParameters(Map<String, Map<String, Object>> merged, Object value)
        {
            if (!(value instanceof List<?> list))
            {
                return;
            }
            for (Object entry : list)
            {
                Map<String, Object> parameter = derefMap(entry);
                if (parameter == null)
                {
                    continue;
                }
                String name = text(parameter.get("name"), "");
                String location = text(parameter.get("in"), "").toLowerCase(Locale.ROOT);
                if (name.isEmpty() && !"body".equals(location))
                {
                    continue;
                }
                merged.put(location + "\u0000" + name, parameter);
            }
        }

        // ------------------------------------------------------------------
        // Servers and URLs
        // ------------------------------------------------------------------

        private String openApiBaseUrl(List<?> servers)
        {
            if (servers == null || servers.isEmpty())
            {
                warnings.add("No servers were defined; requests use placeholder host "
                        + PLACEHOLDER_HOST + ".");
                return PLACEHOLDER_HOST;
            }
            Map<String, Object> server = asMap(servers.get(0));
            String url = text(server == null ? null : server.get("url"), "");
            if (url.isEmpty())
            {
                warnings.add("The first server has no URL; requests use placeholder host "
                        + PLACEHOLDER_HOST + ".");
                return PLACEHOLDER_HOST;
            }

            Map<String, Object> variables = asMap(server.get("variables"));
            Matcher matcher = PATH_VARIABLE.matcher(url);
            StringBuffer substituted = new StringBuffer();
            while (matcher.find())
            {
                String name = matcher.group(1);
                String value = null;
                Map<String, Object> variable = variables == null ? null
                        : asMap(variables.get(name));
                if (variable != null)
                {
                    value = text(variable.get("default"), "");
                    if (value.isEmpty() && variable.get("enum") instanceof List<?> options
                            && !options.isEmpty())
                    {
                        value = text(options.get(0), "");
                    }
                }
                if (value == null || value.isEmpty())
                {
                    value = "value";
                    warnings.add("Server variable '" + name
                            + "' has no default; substituted 'value'.");
                }
                matcher.appendReplacement(substituted, Matcher.quoteReplacement(value));
            }
            matcher.appendTail(substituted);
            url = substituted.toString().trim();

            int cut = url.length();
            int query = url.indexOf('?');
            int fragment = url.indexOf('#');
            if (query >= 0)
            {
                cut = Math.min(cut, query);
            }
            if (fragment >= 0)
            {
                cut = Math.min(cut, fragment);
            }
            url = url.substring(0, cut);

            if (url.startsWith("//"))
            {
                url = "https:" + url;
            }
            if (!url.contains("://"))
            {
                warnings.add("Relative server URL '" + url + "' has no host; requests use "
                        + "placeholder host " + PLACEHOLDER_HOST + ".");
                if (!url.startsWith("/"))
                {
                    url = "/" + url;
                }
                url = PLACEHOLDER_HOST + url;
            }
            return trimTrailingSlash(url);
        }

        private String swaggerBaseUrl(Map<String, Object> operation)
        {
            String host = text(root.get("host"), "").trim();
            String basePath = text(root.get("basePath"), "").trim();
            Object schemesValue = operation.get("schemes");
            if (!(schemesValue instanceof List<?> list) || list.isEmpty())
            {
                schemesValue = root.get("schemes");
            }
            String scheme = "https";
            if (schemesValue instanceof List<?> list && !list.isEmpty())
            {
                scheme = text(list.get(0), "https").toLowerCase(Locale.ROOT);
            }
            if (basePath.isEmpty() || basePath.equals("/"))
            {
                basePath = "";
            }
            else if (!basePath.startsWith("/"))
            {
                basePath = "/" + basePath;
            }

            if (host.isEmpty())
            {
                warnings.add("Swagger host is missing; requests use placeholder host "
                        + PLACEHOLDER_HOST + ".");
                return trimTrailingSlash(PLACEHOLDER_HOST + basePath);
            }
            if (host.contains("://"))
            {
                return trimTrailingSlash(host + basePath);
            }
            return trimTrailingSlash(scheme + "://" + host + basePath);
        }

        private static String joinUrl(String base, String path)
        {
            String normalizedBase = base == null ? "" : base.trim();
            while (normalizedBase.endsWith("/"))
            {
                normalizedBase = normalizedBase.substring(0, normalizedBase.length() - 1);
            }
            String normalizedPath = path == null ? "" : path.trim();
            if (normalizedPath.isEmpty())
            {
                normalizedPath = "/";
            }
            else if (!normalizedPath.startsWith("/"))
            {
                normalizedPath = "/" + normalizedPath;
            }
            return normalizedBase.isEmpty() ? normalizedPath : normalizedBase + normalizedPath;
        }

        private static String trimTrailingSlash(String value)
        {
            String result = value == null ? "" : value;
            while (result.endsWith("/"))
            {
                result = result.substring(0, result.length() - 1);
            }
            return result;
        }

        private static List<?> firstNonEmptyList(Object... candidates)
        {
            for (Object candidate : candidates)
            {
                if (candidate instanceof List<?> list && !list.isEmpty())
                {
                    return list;
                }
            }
            return null;
        }

        private String resolvePath(String path, Map<String, Object> samples)
        {
            Matcher matcher = PATH_VARIABLE.matcher(path);
            StringBuffer resolved = new StringBuffer();
            while (matcher.find())
            {
                String name = matcher.group(1);
                String value;
                if (samples.containsKey(name) && samples.get(name) != null)
                {
                    value = scalarText(samples.get(name));
                }
                else
                {
                    value = "value";
                    String warning = samples.containsKey(name)
                            ? "Path parameter '" + name + "' has no example; using 'value'."
                            : "Path template variable '" + name
                                    + "' has no parameter definition; using 'value'.";
                    if (pathVariableWarnings.add(warning))
                    {
                        warnings.add(warning);
                    }
                }
                matcher.appendReplacement(resolved,
                        Matcher.quoteReplacement(encodePathSegment(value)));
            }
            matcher.appendTail(resolved);
            return resolved.toString();
        }

        // ------------------------------------------------------------------
        // Parameters
        // ------------------------------------------------------------------

        private Object parameterSample(Map<String, Object> parameter)
        {
            if (parameter.containsKey("x-example"))
            {
                return parameter.get("x-example");
            }
            if (parameter.containsKey("example"))
            {
                return parameter.get("example");
            }
            if (parameter.get("examples") instanceof Map<?, ?> examples)
            {
                for (Object entry : examples.values())
                {
                    Map<String, Object> example = derefMap(entry);
                    if (example != null && example.containsKey("value"))
                    {
                        return example.get("value");
                    }
                }
            }
            Map<String, Object> schema = asMap(parameter.get("schema"));
            if (schema == null && parameter.get("content") instanceof Map<?, ?> content
                    && !content.isEmpty())
            {
                String mediaType = chooseMediaType(stringMap(content));
                Map<String, Object> media = asMap(content.get(mediaType));
                return contentSample(media, null, false);
            }
            if (schema == null)
            {
                // Swagger 2 non-body parameters carry schema keywords directly.
                schema = parameter;
            }
            return sampleFromSchema(schema, false, new LinkedHashSet<>(), 0);
        }

        private void appendQueryParameter(List<String[]> pairs,
                                          Map<String, Object> parameter,
                                          Object value)
        {
            String name = text(parameter.get("name"), "");
            if (name.isEmpty())
            {
                return;
            }

            if (swagger2)
            {
                if (value instanceof List<?> list)
                {
                    String format = text(parameter.get("collectionFormat"), "csv")
                            .toLowerCase(Locale.ROOT);
                    switch (format)
                    {
                        case "multi" ->
                        {
                            for (Object item : list)
                            {
                                pairs.add(new String[]{encode(name), encode(scalarText(item))});
                            }
                            if (list.isEmpty())
                            {
                                pairs.add(new String[]{encode(name), ""});
                            }
                        }
                        case "ssv" -> pairs.add(new String[]{
                                encode(name), joinEncoded(list, "%20")});
                        case "tsv" -> pairs.add(new String[]{
                                encode(name), joinEncoded(list, "%09")});
                        case "pipes" -> pairs.add(new String[]{
                                encode(name), joinEncoded(list, "|")});
                        default -> pairs.add(new String[]{
                                encode(name), joinEncoded(list, ",")});
                    }
                    return;
                }
                pairs.add(new String[]{encode(name), encode(scalarText(value))});
                return;
            }

            String style = text(parameter.get("style"), "form").toLowerCase(Locale.ROOT);
            boolean explode = parameter.get("explode") instanceof Boolean b
                    ? b : "form".equals(style);

            if (value instanceof List<?> list)
            {
                if (list.isEmpty())
                {
                    pairs.add(new String[]{encode(name), ""});
                }
                else if ("spaceDelimited".equals(style) && !explode)
                {
                    pairs.add(new String[]{encode(name), joinEncoded(list, "%20")});
                }
                else if ("pipeDelimited".equals(style) && !explode)
                {
                    pairs.add(new String[]{encode(name), joinEncoded(list, "|")});
                }
                else if (explode)
                {
                    for (Object item : list)
                    {
                        pairs.add(new String[]{encode(name), encode(scalarText(item))});
                    }
                }
                else
                {
                    pairs.add(new String[]{encode(name), joinEncoded(list, ",")});
                }
            }
            else if (value instanceof Map<?, ?> map)
            {
                if ("deepObject".equals(style))
                {
                    for (Map.Entry<?, ?> entry : map.entrySet())
                    {
                        pairs.add(new String[]{
                                encode(name + "[" + entry.getKey() + "]"),
                                encode(scalarText(entry.getValue()))});
                    }
                }
                else if (explode)
                {
                    for (Map.Entry<?, ?> entry : map.entrySet())
                    {
                        pairs.add(new String[]{
                                encode(String.valueOf(entry.getKey())),
                                encode(scalarText(entry.getValue()))});
                    }
                }
                else
                {
                    List<String> values = new ArrayList<>();
                    for (Map.Entry<?, ?> entry : map.entrySet())
                    {
                        values.add(String.valueOf(entry.getKey()));
                        values.add(scalarText(entry.getValue()));
                    }
                    pairs.add(new String[]{encode(name), joinEncoded(values, ",")});
                }
            }
            else
            {
                pairs.add(new String[]{encode(name), encode(scalarText(value))});
            }
        }

        // ------------------------------------------------------------------
        // Request bodies
        // ------------------------------------------------------------------

        private Body openApiBody(Map<String, Object> operation)
        {
            Object requestBodyValue = operation.get("requestBody");
            if (requestBodyValue == null)
            {
                return Body.NONE;
            }
            Map<String, Object> requestBody = derefMap(requestBodyValue);
            if (requestBody == null)
            {
                return Body.NONE;
            }
            Map<String, Object> content = asMap(requestBody.get("content"));
            if (content == null || content.isEmpty())
            {
                return Body.NONE;
            }
            String mediaType = chooseMediaType(content);
            if (mediaType == null)
            {
                return Body.NONE;
            }
            Map<String, Object> media = asMap(content.get(mediaType));
            Map<String, Object> schema = media == null ? null : asMap(media.get("schema"));
            return buildContent(mediaType, media, schema);
        }

        private Body buildContent(String mediaType, Map<String, Object> media,
                                  Map<String, Object> schema)
        {
            String base = baseMediaType(mediaType);
            if (isJsonMediaType(base))
            {
                boolean[] fromMediaExample = {false};
                Object sample = contentSample(media, schema, true, fromMediaExample);
                if (sample == null)
                {
                    sample = new LinkedHashMap<String, Object>();
                }
                return new Body(jsonBody(sample, fromMediaExample[0]), mediaType);
            }
            if ("application/x-www-form-urlencoded".equals(base))
            {
                Object sample = contentSample(media, schema, true);
                if (sample instanceof Map<?, ?> map)
                {
                    String encoded = encodeForm(map);
                    return encoded.isEmpty() ? Body.NONE : new Body(encoded, mediaType);
                }
                return Body.NONE;
            }
            if ("multipart/form-data".equals(base))
            {
                Object sample = contentSample(media, schema, true);
                if (sample instanceof Map<?, ?> map)
                {
                    String body = multipartBody(map);
                    return body.isEmpty() ? Body.NONE
                            : new Body(body, "multipart/form-data; boundary="
                                    + MULTIPART_BOUNDARY);
                }
                return Body.NONE;
            }

            Object sample = contentSample(media, schema, true);
            if (sample instanceof String || sample instanceof Number || sample instanceof Boolean)
            {
                String body = scalarText(sample);
                return body.isEmpty() ? Body.NONE : new Body(body, mediaType);
            }
            if (sample != null && !skippedBodyTypeWarned)
            {
                skippedBodyTypeWarned = true;
                warnings.add("No usable example was found for content type '" + mediaType
                        + "'; those request bodies were left empty.");
            }
            return Body.NONE;
        }

        private Object contentSample(Map<String, Object> media, Map<String, Object> schema,
                                     boolean forRequest)
        {
            return contentSample(media, schema, forRequest, new boolean[]{false});
        }

        private Object contentSample(Map<String, Object> media, Map<String, Object> schema,
                                     boolean forRequest, boolean[] fromMediaExample)
        {
            if (media != null)
            {
                if (media.containsKey("example"))
                {
                    fromMediaExample[0] = true;
                    return media.get("example");
                }
                if (media.get("examples") instanceof Map<?, ?> examples)
                {
                    for (Object entry : examples.values())
                    {
                        Map<String, Object> example = derefMap(entry);
                        if (example != null && example.containsKey("value"))
                        {
                            fromMediaExample[0] = true;
                            return example.get("value");
                        }
                        if (example != null && example.containsKey("externalValue"))
                        {
                            warnings.add("External example values are not fetched; skipped.");
                        }
                    }
                }
            }
            if (schema != null)
            {
                return sampleFromSchema(schema, forRequest, new LinkedHashSet<>(), 0);
            }
            return null;
        }

        private String jsonBody(Object sample, boolean fromMediaExample)
        {
            if (sample instanceof String string && fromMediaExample)
            {
                String trimmed = string.strip();
                if (trimmed.startsWith("{") || trimmed.startsWith("["))
                {
                    try
                    {
                        Object parsed = JsonParser.parse(trimmed);
                        if (parsed instanceof Map<?, ?> || parsed instanceof List<?>)
                        {
                            return Json.write(parsed);
                        }
                    }
                    catch (RuntimeException ignored)
                    {
                        // Not pre-serialized JSON; treat it as a JSON string.
                    }
                }
            }
            return Json.write(sample);
        }

        private Body swaggerBody(Map<String, Object> operation,
                                 Map<String, Object> bodyParameter,
                                 List<Map<String, Object>> formParameters)
        {
            Object consumesValue = operation.get("consumes");
            if (!(consumesValue instanceof List<?>))
            {
                consumesValue = root.get("consumes");
            }
            List<String> consumes = new ArrayList<>();
            if (consumesValue instanceof List<?> list)
            {
                for (Object value : list)
                {
                    String media = text(value, "");
                    if (!media.isEmpty())
                    {
                        consumes.add(media);
                    }
                }
            }

            if (bodyParameter != null)
            {
                String mediaType = chooseSwaggerMediaType(consumes);
                String base = baseMediaType(mediaType);
                Object sample;
                if (bodyParameter.containsKey("x-example"))
                {
                    sample = bodyParameter.get("x-example");
                }
                else
                {
                    Map<String, Object> schema = asMap(bodyParameter.get("schema"));
                    sample = schema == null ? new LinkedHashMap<String, Object>()
                            : sampleFromSchema(schema, true, new LinkedHashSet<>(), 0);
                    if (sample == null)
                    {
                        sample = new LinkedHashMap<String, Object>();
                    }
                }

                if (isJsonMediaType(base))
                {
                    return new Body(jsonBody(sample, false), mediaType);
                }
                if ("application/x-www-form-urlencoded".equals(base)
                        && sample instanceof Map<?, ?> map)
                {
                    String encoded = encodeForm(map);
                    return encoded.isEmpty() ? Body.NONE : new Body(encoded, mediaType);
                }
                if (sample instanceof String || sample instanceof Number
                        || sample instanceof Boolean)
                {
                    String body = scalarText(sample);
                    return body.isEmpty() ? Body.NONE : new Body(body, mediaType);
                }
                if (!skippedBodyTypeWarned)
                {
                    skippedBodyTypeWarned = true;
                    warnings.add("No usable example was found for content type '" + mediaType
                            + "'; those request bodies were left empty.");
                }
                return Body.NONE;
            }

            if (!formParameters.isEmpty())
            {
                boolean hasFile = false;
                Map<String, Object> form = new LinkedHashMap<>();
                for (Map<String, Object> parameter : formParameters)
                {
                    String name = text(parameter.get("name"), "");
                    if (name.isEmpty())
                    {
                        continue;
                    }
                    String type = text(parameter.get("type"), "").toLowerCase(Locale.ROOT);
                    if ("file".equals(type))
                    {
                        hasFile = true;
                        form.put(name, "file");
                    }
                    else
                    {
                        form.put(name, parameterSample(parameter));
                    }
                }
                boolean multipart = hasFile;
                for (String media : consumes)
                {
                    String base = baseMediaType(media);
                    if ("multipart/form-data".equals(base))
                    {
                        multipart = true;
                        break;
                    }
                }
                if (!multipart)
                {
                    for (String media : consumes)
                    {
                        if ("application/x-www-form-urlencoded".equals(baseMediaType(media)))
                        {
                            multipart = false;
                            break;
                        }
                    }
                }
                if (multipart)
                {
                    String body = multipartBody(form);
                    return body.isEmpty() ? Body.NONE
                            : new Body(body, "multipart/form-data; boundary="
                                    + MULTIPART_BOUNDARY);
                }
                String encoded = encodeForm(form);
                return encoded.isEmpty() ? Body.NONE
                        : new Body(encoded, "application/x-www-form-urlencoded");
            }
            return Body.NONE;
        }

        private static String chooseSwaggerMediaType(List<String> consumes)
        {
            for (String media : consumes)
            {
                if (isJsonMediaType(baseMediaType(media)))
                {
                    return media;
                }
            }
            for (String media : consumes)
            {
                if ("application/x-www-form-urlencoded".equals(baseMediaType(media)))
                {
                    return media;
                }
            }
            for (String media : consumes)
            {
                if ("text/plain".equals(baseMediaType(media)))
                {
                    return media;
                }
            }
            return consumes.isEmpty() ? "application/json" : consumes.get(0);
        }

        private static String chooseMediaType(Map<String, Object> content)
        {
            List<String> keys = new ArrayList<>(content.keySet());
            for (String key : keys)
            {
                if (isJsonMediaType(baseMediaType(key)))
                {
                    return key;
                }
            }
            for (String key : keys)
            {
                if ("application/x-www-form-urlencoded".equals(baseMediaType(key)))
                {
                    return key;
                }
            }
            for (String key : keys)
            {
                if ("multipart/form-data".equals(baseMediaType(key)))
                {
                    return key;
                }
            }
            for (String key : keys)
            {
                if ("text/plain".equals(baseMediaType(key)))
                {
                    return key;
                }
            }
            for (String key : keys)
            {
                Map<String, Object> media = asMap(content.get(key));
                if (media != null && (media.containsKey("example")
                        || media.get("examples") instanceof Map<?, ?>))
                {
                    return key;
                }
            }
            return keys.isEmpty() ? null : keys.get(0);
        }

        private static String baseMediaType(String mediaType)
        {
            String value = mediaType == null ? "" : mediaType.trim().toLowerCase(Locale.ROOT);
            int semicolon = value.indexOf(';');
            return semicolon >= 0 ? value.substring(0, semicolon).trim() : value;
        }

        private static boolean isJsonMediaType(String base)
        {
            return "application/json".equals(base)
                    || "text/json".equals(base)
                    || (base.startsWith("application/") && base.endsWith("+json"));
        }

        private static String encodeForm(Map<?, ?> values)
        {
            StringBuilder form = new StringBuilder();
            for (Map.Entry<?, ?> entry : values.entrySet())
            {
                String key = String.valueOf(entry.getKey());
                Object value = entry.getValue();
                if (value instanceof List<?> list)
                {
                    if (list.isEmpty())
                    {
                        appendFormField(form, key, "");
                    }
                    else
                    {
                        for (Object item : list)
                        {
                            appendFormField(form, key, scalarText(item));
                        }
                    }
                }
                else
                {
                    appendFormField(form, key, scalarText(value));
                }
            }
            return form.toString();
        }

        private static void appendFormField(StringBuilder form, String key, String value)
        {
            if (form.length() > 0)
            {
                form.append('&');
            }
            form.append(encode(key)).append('=').append(encode(value));
        }

        private static String multipartBody(Map<?, ?> values)
        {
            if (values.isEmpty())
            {
                return "";
            }
            StringBuilder body = new StringBuilder();
            for (Map.Entry<?, ?> entry : values.entrySet())
            {
                String key = String.valueOf(entry.getKey());
                body.append("--").append(MULTIPART_BOUNDARY).append("\r\n");
                body.append("Content-Disposition: form-data; name=\"")
                        .append(key.replace("\"", "%22")).append("\"\r\n\r\n");
                body.append(scalarText(entry.getValue())).append("\r\n");
            }
            body.append("--").append(MULTIPART_BOUNDARY).append("--\r\n");
            return body.toString();
        }

        // ------------------------------------------------------------------
        // Security
        // ------------------------------------------------------------------

        private void applySecurity(Map<String, Object> operation,
                                   List<ImportedRequest.Header> headers,
                                   List<String[]> queryPairs,
                                   List<String[]> cookies)
        {
            Object securityValue = operation.containsKey("security")
                    ? operation.get("security") : root.get("security");
            if (!(securityValue instanceof List<?> alternatives) || alternatives.isEmpty())
            {
                return;
            }

            Map<String, Object> requirement = null;
            Map<String, Object> firstNonEmpty = null;
            for (Object alternative : alternatives)
            {
                if (!(alternative instanceof Map<?, ?> raw))
                {
                    continue;
                }
                Map<String, Object> candidate = stringMap(raw);
                if (candidate.isEmpty())
                {
                    continue;
                }
                if (firstNonEmpty == null)
                {
                    firstNonEmpty = candidate;
                }
                for (String schemeName : candidate.keySet())
                {
                    if (securityScheme(schemeName) != null)
                    {
                        requirement = candidate;
                        break;
                    }
                }
                if (requirement != null)
                {
                    break;
                }
            }
            if (requirement == null)
            {
                requirement = firstNonEmpty;
            }
            if (requirement == null)
            {
                return;
            }

            for (String schemeName : requirement.keySet())
            {
                Map<String, Object> scheme = securityScheme(schemeName);
                if (scheme == null)
                {
                    warnings.add("Security scheme '" + schemeName
                            + "' is not defined; skipped.");
                    continue;
                }
                applySecurityScheme(schemeName, scheme, headers, queryPairs, cookies);
            }
        }

        private Map<String, Object> securityScheme(String name)
        {
            Map<String, Object> schemes;
            if (swagger2)
            {
                schemes = asMap(root.get("securityDefinitions"));
            }
            else
            {
                Map<String, Object> components = asMap(root.get("components"));
                schemes = components == null ? null : asMap(components.get("securitySchemes"));
            }
            if (schemes == null)
            {
                return null;
            }
            return derefMap(schemes.get(name));
        }

        private void applySecurityScheme(String schemeName, Map<String, Object> scheme,
                                         List<ImportedRequest.Header> headers,
                                         List<String[]> queryPairs,
                                         List<String[]> cookies)
        {
            String type = text(scheme.get("type"), "").toLowerCase(Locale.ROOT);
            switch (type)
            {
                case "apikey" ->
                {
                    String name = text(scheme.get("name"), schemeName);
                    String location = text(scheme.get("in"), "header")
                            .toLowerCase(Locale.ROOT);
                    String placeholder = "YOUR_" + upperSnake(schemeName);
                    switch (location)
                    {
                        case "header" ->
                        {
                            if (header(headers, name) == null)
                            {
                                headers.add(new ImportedRequest.Header(name, placeholder));
                                authSchemes.add(schemeName);
                            }
                        }
                        case "query" ->
                        {
                            queryPairs.add(new String[]{encode(name), encode(placeholder)});
                            authSchemes.add(schemeName);
                        }
                        case "cookie" ->
                        {
                            cookies.add(new String[]{name, placeholder});
                            authSchemes.add(schemeName);
                        }
                        default -> warnings.add("API key security scheme '" + schemeName
                                + "' uses unsupported location '" + location + "'; skipped.");
                    }
                }
                case "http" ->
                {
                    String httpScheme = text(scheme.get("scheme"), "")
                            .toLowerCase(Locale.ROOT);
                    switch (httpScheme)
                    {
                        case "bearer" ->
                        {
                            if (header(headers, "Authorization") == null)
                            {
                                headers.add(new ImportedRequest.Header(
                                        "Authorization", "Bearer YOUR_TOKEN"));
                                authSchemes.add(schemeName);
                            }
                        }
                        case "basic" -> addBasicPlaceholder(schemeName, headers);
                        default -> warnings.add("HTTP authentication scheme '" + httpScheme
                                + "' is not supported; skipped.");
                    }
                }
                case "basic" -> addBasicPlaceholder(schemeName, headers);
                case "oauth2", "openidconnect" ->
                {
                    if (header(headers, "Authorization") == null)
                    {
                        headers.add(new ImportedRequest.Header(
                                "Authorization", "Bearer YOUR_ACCESS_TOKEN"));
                        authSchemes.add(schemeName);
                        oauthUsed = true;
                    }
                }
                case "mutualtls" -> warnings.add(
                        "mutualTLS security cannot be represented in an HTTP request; skipped.");
                default -> warnings.add("Unsupported security scheme type '" + type
                        + "' for '" + schemeName + "'; skipped.");
            }
        }

        private void addBasicPlaceholder(String schemeName,
                                         List<ImportedRequest.Header> headers)
        {
            if (header(headers, "Authorization") != null)
            {
                return;
            }
            String credentials = "YOUR_USERNAME:YOUR_PASSWORD";
            String encoded = Base64.getEncoder().encodeToString(
                    credentials.getBytes(StandardCharsets.UTF_8));
            headers.add(new ImportedRequest.Header("Authorization", "Basic " + encoded));
            authSchemes.add(schemeName);
        }

        private static String upperSnake(String value)
        {
            StringBuilder result = new StringBuilder();
            for (int i = 0; i < value.length(); i++)
            {
                char c = value.charAt(i);
                if (Character.isLetterOrDigit(c))
                {
                    if (Character.isUpperCase(c) && result.length() > 0)
                    {
                        char previous = result.charAt(result.length() - 1);
                        char originalPrevious = i > 0 ? value.charAt(i - 1) : 0;
                        if (previous != '_' && (Character.isLowerCase(originalPrevious)
                                || Character.isDigit(originalPrevious)))
                        {
                            result.append('_');
                        }
                    }
                    result.append(Character.toUpperCase(c));
                }
                else if (result.length() > 0 && result.charAt(result.length() - 1) != '_')
                {
                    result.append('_');
                }
            }
            while (result.length() > 0 && result.charAt(result.length() - 1) == '_')
            {
                result.setLength(result.length() - 1);
            }
            return result.length() == 0 ? "API_KEY" : result.toString();
        }

        // ------------------------------------------------------------------
        // Schema sample generation
        // ------------------------------------------------------------------

        private Object sampleFromSchema(Object schemaValue, boolean forRequest,
                                        Set<String> refStack, int depth)
        {
            if (schemaValue instanceof Boolean allowed)
            {
                return allowed ? "string" : null;
            }
            Map<String, Object> schema = asMap(schemaValue);
            if (schema == null)
            {
                return "string";
            }
            if (depth > MAX_DEPTH)
            {
                return null;
            }

            if (schema.get("$ref") instanceof String ref)
            {
                if (refStack.contains(ref))
                {
                    return null;
                }
                Object target = resolveRef(ref);
                if (!(target instanceof Map<?, ?> rawTarget))
                {
                    return null;
                }
                Map<String, Object> merged = new LinkedHashMap<>(stringMap(rawTarget));
                for (Map.Entry<String, Object> entry : schema.entrySet())
                {
                    if (!"$ref".equals(entry.getKey()))
                    {
                        merged.put(entry.getKey(), entry.getValue());
                    }
                }
                refStack.add(ref);
                try
                {
                    return sampleFromSchema(merged, forRequest, refStack, depth + 1);
                }
                finally
                {
                    refStack.remove(ref);
                }
            }

            if (schema.containsKey("example"))
            {
                return schema.get("example");
            }
            if (schema.containsKey("const"))
            {
                return schema.get("const");
            }
            if (schema.get("examples") instanceof List<?> examples && !examples.isEmpty())
            {
                return examples.get(0);
            }
            if (schema.get("default") != null)
            {
                return schema.get("default");
            }
            if (schema.get("enum") instanceof List<?> values)
            {
                for (Object value : values)
                {
                    if (value != null)
                    {
                        return value;
                    }
                }
                return null;
            }

            Shape shape = new Shape();
            collectShape(schema, refStack, depth, shape);
            if (shape.sawObject || !shape.properties.isEmpty())
            {
                Map<String, Object> result = new LinkedHashMap<>();
                for (Map.Entry<String, Object> entry : shape.properties.entrySet())
                {
                    Object propertySchema = entry.getValue();
                    if (forRequest && propertySchema instanceof Map<?, ?> rawProperty
                            && Boolean.TRUE.equals(stringMap(rawProperty).get("readOnly")))
                    {
                        continue;
                    }
                    Object value = sampleFromSchema(propertySchema, forRequest,
                            refStack, depth + 1);
                    if (value == null && !shape.required.contains(entry.getKey()))
                    {
                        continue;
                    }
                    result.put(entry.getKey(), value);
                }
                return result;
            }

            if (schema.get("oneOf") instanceof List<?> oneOf)
            {
                return firstSample(oneOf, forRequest, refStack, depth);
            }
            if (schema.get("anyOf") instanceof List<?> anyOf)
            {
                return firstSample(anyOf, forRequest, refStack, depth);
            }
            if (schema.get("allOf") instanceof List<?> allOf)
            {
                return firstSample(allOf, forRequest, refStack, depth);
            }

            String type = primaryType(schema.get("type"));
            if (type == null)
            {
                if (schema.containsKey("items") || schema.containsKey("prefixItems"))
                {
                    type = "array";
                }
                else
                {
                    type = "string";
                }
            }
            return switch (type)
            {
                case "object" -> new LinkedHashMap<String, Object>();
                case "array" -> arraySample(schema, forRequest, refStack, depth);
                case "integer" -> numberSample(schema, true);
                case "number" -> numberSample(schema, false);
                case "boolean" -> Boolean.TRUE;
                case "null" -> null;
                default -> stringSample(schema);
            };
        }

        private Object firstSample(List<?> branches, boolean forRequest,
                                   Set<String> refStack, int depth)
        {
            for (Object branch : branches)
            {
                Object value = sampleFromSchema(branch, forRequest, refStack, depth + 1);
                if (value != null)
                {
                    return value;
                }
            }
            return null;
        }

        private Object arraySample(Map<String, Object> schema, boolean forRequest,
                                   Set<String> refStack, int depth)
        {
            Object itemSchema = schema.get("items");
            if (itemSchema == null && schema.get("prefixItems") instanceof List<?> prefix
                    && !prefix.isEmpty())
            {
                itemSchema = prefix.get(0);
            }
            if (itemSchema == null)
            {
                return new ArrayList<>();
            }
            Object item = sampleFromSchema(itemSchema, forRequest, refStack, depth + 1);
            List<Object> result = new ArrayList<>();
            if (item != null)
            {
                result.add(item);
            }
            return result;
        }

        private void collectShape(Map<String, Object> schema, Set<String> refStack,
                                  int depth, Shape shape)
        {
            if (schema == null || depth > MAX_DEPTH)
            {
                return;
            }
            if (schema.get("$ref") instanceof String ref)
            {
                if (refStack.contains(ref))
                {
                    return;
                }
                Object target = resolveRef(ref);
                if (!(target instanceof Map<?, ?> rawTarget))
                {
                    return;
                }
                Map<String, Object> merged = new LinkedHashMap<>(stringMap(rawTarget));
                for (Map.Entry<String, Object> entry : schema.entrySet())
                {
                    if (!"$ref".equals(entry.getKey()))
                    {
                        merged.put(entry.getKey(), entry.getValue());
                    }
                }
                refStack.add(ref);
                try
                {
                    collectShape(merged, refStack, depth + 1, shape);
                }
                finally
                {
                    refStack.remove(ref);
                }
                return;
            }

            boolean hasOwnProperties = schema.get("properties") instanceof Map<?, ?>;
            if (hasOwnProperties || schema.containsKey("additionalProperties"))
            {
                shape.sawObject = true;
            }
            if (typeIncludes(schema.get("type"), "object"))
            {
                shape.sawObject = true;
            }
            if (schema.get("required") instanceof List<?> required && !required.isEmpty())
            {
                shape.sawObject = true;
                for (Object value : required)
                {
                    if (value instanceof String name)
                    {
                        shape.required.add(name);
                    }
                }
            }
            if (schema.get("properties") instanceof Map<?, ?> properties)
            {
                for (Map.Entry<?, ?> entry : properties.entrySet())
                {
                    shape.properties.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }

            if (schema.get("allOf") instanceof List<?> allOf)
            {
                for (Object branch : allOf)
                {
                    if (branch instanceof Map<?, ?> rawBranch)
                    {
                        Shape branchShape = new Shape();
                        collectShape(stringMap(rawBranch), refStack, depth + 1, branchShape);
                        shape.mergeBranch(branchShape);
                    }
                }
            }

            Object alternatives = schema.get("oneOf");
            if (!(alternatives instanceof List<?>))
            {
                alternatives = schema.get("anyOf");
            }
            if (alternatives instanceof List<?> list && !list.isEmpty())
            {
                compositionChoices++;
                for (Object branch : list)
                {
                    if (!(branch instanceof Map<?, ?> rawBranch))
                    {
                        continue;
                    }
                    Shape alternative = new Shape();
                    collectShape(stringMap(rawBranch), refStack, depth + 1, alternative);
                    if (!alternative.properties.isEmpty())
                    {
                        shape.mergeAlternative(alternative);
                        break;
                    }
                }
            }
        }

        private Object resolveRef(String ref)
        {
            if (ref == null || ref.isEmpty())
            {
                return null;
            }
            if ("#".equals(ref))
            {
                return root;
            }
            if (!ref.startsWith("#/"))
            {
                warnings.add("External $ref '" + ref + "' is not supported and was ignored.");
                return null;
            }
            Object current = root;
            for (String rawToken : ref.substring(2).split("/", -1))
            {
                String token = decodePointerToken(rawToken);
                if (current instanceof Map<?, ?> map)
                {
                    if (!map.containsKey(token))
                    {
                        warnings.add("Unresolved $ref '" + ref + "' was ignored.");
                        return null;
                    }
                    current = map.get(token);
                }
                else if (current instanceof List<?> list)
                {
                    int index;
                    try
                    {
                        index = Integer.parseInt(token);
                    }
                    catch (NumberFormatException e)
                    {
                        warnings.add("Unresolved $ref '" + ref + "' was ignored.");
                        return null;
                    }
                    if (index < 0 || index >= list.size())
                    {
                        warnings.add("Unresolved $ref '" + ref + "' was ignored.");
                        return null;
                    }
                    current = list.get(index);
                }
                else
                {
                    warnings.add("Unresolved $ref '" + ref + "' was ignored.");
                    return null;
                }
            }
            return current;
        }

        private Map<String, Object> derefMap(Object value)
        {
            Map<String, Object> map = asMap(value);
            int hops = 0;
            while (map != null && map.get("$ref") instanceof String ref)
            {
                if (++hops > MAX_DEPTH)
                {
                    warnings.add("Circular $ref '" + ref + "' was ignored.");
                    return null;
                }
                Object target = resolveRef(ref);
                if (!(target instanceof Map<?, ?> rawTarget))
                {
                    return null;
                }
                Map<String, Object> resolved = stringMap(rawTarget);
                if (map.size() > 1)
                {
                    Map<String, Object> merged = new LinkedHashMap<>(resolved);
                    for (Map.Entry<String, Object> entry : map.entrySet())
                    {
                        if (!"$ref".equals(entry.getKey()))
                        {
                            merged.put(entry.getKey(), entry.getValue());
                        }
                    }
                    map = merged;
                }
                else
                {
                    map = resolved;
                }
            }
            return map;
        }

        private static String decodePointerToken(String raw)
        {
            String decoded = percentDecode(raw);
            return decoded.replace("~1", "/").replace("~0", "~");
        }

        private static String percentDecode(String value)
        {
            if (value.indexOf('%') < 0)
            {
                return value;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (int i = 0; i < value.length(); i++)
            {
                char c = value.charAt(i);
                if (c == '%' && i + 2 < value.length())
                {
                    int high = Character.digit(value.charAt(i + 1), 16);
                    int low = Character.digit(value.charAt(i + 2), 16);
                    if (high >= 0 && low >= 0)
                    {
                        out.write((high << 4) | low);
                        i += 2;
                        continue;
                    }
                }
                byte[] bytes = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                out.write(bytes, 0, bytes.length);
            }
            return out.toString(StandardCharsets.UTF_8);
        }

        private static String stringSample(Map<String, Object> schema)
        {
            String format = text(schema.get("format"), "").toLowerCase(Locale.ROOT);
            return switch (format)
            {
                case "date-time" -> "2026-01-01T00:00:00Z";
                case "date" -> "2026-01-01";
                case "time" -> "00:00:00";
                case "uuid" -> "00000000-0000-0000-0000-000000000000";
                case "email", "idn-email" -> "user@example.com";
                case "uri", "url", "iri" -> "https://example.com";
                case "hostname", "idn-hostname" -> "example.com";
                case "ipv4" -> "192.0.2.1";
                case "ipv6" -> "2001:db8::1";
                case "byte" -> "c3RyaW5n";
                case "password" -> "password";
                default -> "string";
            };
        }

        private static Object numberSample(Map<String, Object> schema, boolean integer)
        {
            double candidate = 1.0;
            boolean exclusiveMin = Boolean.TRUE.equals(schema.get("exclusiveMinimum"));
            boolean exclusiveMax = Boolean.TRUE.equals(schema.get("exclusiveMaximum"));
            double minimum = Double.NEGATIVE_INFINITY;
            double maximum = Double.POSITIVE_INFINITY;

            if (schema.get("minimum") instanceof Number n)
            {
                minimum = n.doubleValue();
            }
            if (schema.get("maximum") instanceof Number n)
            {
                maximum = n.doubleValue();
            }
            if (schema.get("exclusiveMinimum") instanceof Number n)
            {
                minimum = Math.max(minimum, n.doubleValue());
                exclusiveMin = true;
            }
            if (schema.get("exclusiveMaximum") instanceof Number n)
            {
                maximum = Math.min(maximum, n.doubleValue());
                exclusiveMax = true;
            }

            if (minimum != Double.NEGATIVE_INFINITY)
            {
                double low = exclusiveMin ? Math.floor(minimum) + 1 : Math.ceil(minimum);
                if (candidate < low)
                {
                    candidate = low;
                }
            }
            if (maximum != Double.POSITIVE_INFINITY)
            {
                double high = exclusiveMax ? Math.ceil(maximum) - 1 : Math.floor(maximum);
                if (candidate > high)
                {
                    candidate = high;
                }
            }

            if (integer)
            {
                return Math.round(candidate);
            }
            if (candidate == Math.rint(candidate) && Math.abs(candidate) < 1e15)
            {
                return (long) candidate;
            }
            return candidate;
        }
    }

    private static final class Shape
    {
        final Map<String, Object> properties = new LinkedHashMap<>();
        final Set<String> required = new LinkedHashSet<>();
        boolean sawObject;

        void mergeBranch(Shape branch)
        {
            if (branch.sawObject)
            {
                sawObject = true;
            }
            for (Map.Entry<String, Object> entry : branch.properties.entrySet())
            {
                properties.putIfAbsent(entry.getKey(), entry.getValue());
            }
            required.addAll(branch.required);
        }

        void mergeAlternative(Shape alternative)
        {
            sawObject = true;
            for (Map.Entry<String, Object> entry : alternative.properties.entrySet())
            {
                properties.putIfAbsent(entry.getKey(), entry.getValue());
            }
            required.addAll(alternative.required);
        }
    }

    private record Body(String content, String contentType)
    {
        static final Body NONE = new Body("", "");
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static String encode(String value)
    {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8)
                .replace("+", "%20");
    }

    private static String encodePathSegment(String value)
    {
        return encode(value);
    }

    private static String joinEncoded(List<?> values, String delimiter)
    {
        StringBuilder result = new StringBuilder();
        for (Object value : values)
        {
            if (result.length() > 0)
            {
                result.append(delimiter);
            }
            result.append(encode(scalarText(value)));
        }
        return result.toString();
    }

    private static String scalarText(Object value)
    {
        if (value == null)
        {
            return "";
        }
        if (value instanceof String string)
        {
            return string;
        }
        if (value instanceof Number || value instanceof Boolean)
        {
            return String.valueOf(value);
        }
        if (value instanceof List<?> list)
        {
            List<String> parts = new ArrayList<>();
            for (Object item : list)
            {
                parts.add(scalarText(item));
            }
            return String.join(",", parts);
        }
        return Json.write(value).replace("\r", " ").replace("\n", " ").trim();
    }

    private static String headerText(Object value)
    {
        return scalarText(value);
    }

    private static String primaryType(Object typeValue)
    {
        if (typeValue instanceof String string)
        {
            return string;
        }
        if (typeValue instanceof List<?> list)
        {
            for (Object value : list)
            {
                if (value instanceof String string && !"null".equals(string))
                {
                    return string;
                }
            }
            return "null";
        }
        return null;
    }

    private static boolean typeIncludes(Object typeValue, String expected)
    {
        if (typeValue instanceof String string)
        {
            return expected.equals(string);
        }
        if (typeValue instanceof List<?> list)
        {
            for (Object value : list)
            {
                if (expected.equals(value))
                {
                    return true;
                }
            }
        }
        return false;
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

    private static void ensureHeader(List<ImportedRequest.Header> headers,
                                     String name, String value)
    {
        if (header(headers, name) == null)
        {
            headers.add(new ImportedRequest.Header(name, value));
        }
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

    private static Map<String, Object> asMap(Object value)
    {
        if (value instanceof Map<?, ?> map)
        {
            return stringMap(map);
        }
        return null;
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

    private static String stripBom(String value)
    {
        return value != null && value.startsWith("\uFEFF") ? value.substring(1) : value;
    }
}
