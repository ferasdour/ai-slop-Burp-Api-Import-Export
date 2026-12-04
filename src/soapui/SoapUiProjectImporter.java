package soapui;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.ErrorHandler;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.StringReader;
import java.io.StringWriter;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses REST requests from a SoapUI project.
 *
 * The primary source is the project's REST test steps (what this extension
 * exports). If a project has no REST test steps, interface-level REST
 * requests are used instead.
 */
public final class SoapUiProjectImporter
{
    public record Result(List<ImportedRequest> requests, List<String> warnings)
    {
    }

    private record Param(String name, String value)
    {
    }

    private static final Pattern ENTRY_PATTERN = Pattern.compile(
            "<(?:[A-Za-z0-9_.-]+:)?entry\\b([^>]*)/?>");
    private static final Pattern KEY_PATTERN = Pattern.compile(
            "\\bkey\\s*=\\s*\"([^\"]*)\"");
    private static final Pattern VALUE_PATTERN = Pattern.compile(
            "\\bvalue\\s*=\\s*\"([^\"]*)\"");

    private SoapUiProjectImporter()
    {
    }

    public static Result parse(Path file) throws Exception
    {
        return parse(Files.readString(file, StandardCharsets.UTF_8));
    }

    public static Result parse(String xml) throws Exception
    {
        List<String> warnings = new ArrayList<>();
        Document document = parseXml(xml);
        Element root = document.getDocumentElement();

        List<ImportedRequest> requests = new ArrayList<>();
        for (Element testStep : descendants(root, "testStep"))
        {
            if (!"restrequest".equalsIgnoreCase(testStep.getAttribute("type")))
            {
                continue;
            }

            Element config = firstChild(testStep, "config");
            Element restRequest = config == null ? null : firstChild(config, "restRequest");
            if (restRequest == null)
            {
                restRequest = firstDescendant(testStep, "restRequest");
            }
            if (restRequest == null)
            {
                warnings.add("Skipped a REST test step without a restRequest element: "
                        + testStep.getAttribute("name"));
                continue;
            }

            ImportedRequest request = parseRestRequest(
                    testStep.getAttribute("name"),
                    config == null ? null : config.getAttribute("resourcePath"),
                    config == null ? null : config.getAttribute("methodName"),
                    config == null ? null : config.getAttribute("service"),
                    restRequest,
                    warnings);
            if (request != null)
            {
                requests.add(request);
            }
        }

        if (!requests.isEmpty())
        {
            return new Result(requests, warnings);
        }

        // Fall back to interface-level REST requests. SoapUI projects that
        // were not created by this extension often keep requests only there.
        for (Element iface : descendants(root, "interface"))
        {
            if (!"rest".equalsIgnoreCase(iface.getAttribute("type")))
            {
                continue;
            }

            String endpoint = interfaceEndpoint(iface);
            for (Element resource : children(iface, "resource"))
            {
                String resourcePath = resource.getAttribute("path");
                if (resourcePath.isEmpty())
                {
                    resourcePath = resource.getAttribute("name");
                }

                for (Element method : children(resource, "method"))
                {
                    String methodName = method.getAttribute("method");
                    if (methodName.isEmpty())
                    {
                        methodName = method.getAttribute("name");
                    }

                    for (Element requestElement : children(method, "request"))
                    {
                        ImportedRequest request = parseRestRequest(
                                requestElement.getAttribute("name"),
                                resourcePath,
                                methodName,
                                endpoint,
                                requestElement,
                                warnings);
                        if (request != null)
                        {
                            requests.add(request);
                        }
                    }
                }
            }
        }

        return new Result(requests, warnings);
    }

    private static ImportedRequest parseRestRequest(String stepName, String resourcePath,
                                                     String methodName, String serviceFallback,
                                                     Element restRequest, List<String> warnings)
    {
        String endpoint = childText(restRequest, "endpoint");
        if (endpoint.isEmpty())
        {
            endpoint = serviceFallback == null ? "" : serviceFallback;
        }

        String originalUri = childText(restRequest, "originalUri");
        String url = originalUri.isEmpty()
                ? buildUrl(endpoint, resourcePath, parameters(restRequest))
                : resolveUrl(endpoint, originalUri);
        if (url.isEmpty())
        {
            warnings.add("Skipped a REST request without a usable URL: " + stepName);
            return null;
        }

        String method = methodName == null ? "" : methodName.trim();
        if (method.isEmpty())
        {
            method = "GET";
        }

        String name = stepName;
        if (name == null || name.isEmpty())
        {
            name = restRequest.getAttribute("name");
        }

        return new ImportedRequest(
                name,
                method,
                url,
                headers(restRequest),
                body(restRequest));
    }

    private static String interfaceEndpoint(Element iface)
    {
        Element endpoints = firstChild(iface, "endpoints");
        if (endpoints != null)
        {
            String endpoint = childText(endpoints, "endpoint");
            if (!endpoint.isEmpty())
            {
                return endpoint;
            }
        }
        return firstDescendantText(iface, "endpoint");
    }

    // ------------------------------------------------------------------
    // Headers
    // ------------------------------------------------------------------

    private static List<ImportedRequest.Header> headers(Element restRequest)
    {
        List<ImportedRequest.Header> headers = new ArrayList<>();
        for (Element settings : children(restRequest, "settings"))
        {
            for (Element setting : children(settings, "setting"))
            {
                String id = setting.getAttribute("id");
                if (id != null && id.contains("@request-headers"))
                {
                    headers.addAll(parseHeaderSetting(setting));
                }
            }
        }
        return headers;
    }

    private static List<ImportedRequest.Header> parseHeaderSetting(Element setting)
    {
        List<ImportedRequest.Header> headers = new ArrayList<>();

        // Some SoapUI versions store entries directly under the setting.
        List<Element> directEntries = children(setting, "entry");
        if (!directEntries.isEmpty())
        {
            for (Element entry : directEntries)
            {
                addHeader(headers, entry.getAttribute("key"), entry.getAttribute("value"));
            }
            return headers;
        }

        String fragment = setting.getTextContent();
        if (fragment == null || fragment.isBlank())
        {
            return headers;
        }

        try
        {
            Document document = parseXml(fragment.trim());
            for (Element entry : descendants(document.getDocumentElement(), "entry"))
            {
                addHeader(headers, entry.getAttribute("key"), entry.getAttribute("value"));
            }
            if (!headers.isEmpty())
            {
                return headers;
            }
        }
        catch (Exception ignored)
        {
            // Fall through to the regex parser below.
        }

        Matcher matcher = ENTRY_PATTERN.matcher(fragment);
        while (matcher.find())
        {
            String attributes = matcher.group(1);
            String key = attribute(KEY_PATTERN, attributes);
            String value = attribute(VALUE_PATTERN, attributes);
            addEscapedHeader(headers, key, value);
        }
        return headers;
    }

    private static void addHeader(List<ImportedRequest.Header> headers, String name, String value)
    {
        if (name == null || name.isBlank())
        {
            return;
        }
        headers.add(new ImportedRequest.Header(name, value == null ? "" : value));
    }

    private static void addEscapedHeader(List<ImportedRequest.Header> headers, String name, String value)
    {
        addHeader(headers, xmlUnescape(name), value == null ? "" : xmlUnescape(value));
    }

    private static String attribute(Pattern pattern, String attributes)
    {
        Matcher matcher = pattern.matcher(attributes);
        return matcher.find() ? matcher.group(1) : "";
    }

    // ------------------------------------------------------------------
    // Query parameters
    // ------------------------------------------------------------------

    private static List<Param> parameters(Element restRequest)
    {
        List<Param> parameters = new ArrayList<>();
        for (Element container : children(restRequest, "parameters"))
        {
            for (Element entry : children(container, "entry"))
            {
                String name = entry.getAttribute("key");
                if (name == null || name.isEmpty())
                {
                    continue;
                }
                String value = entry.getAttribute("value");
                if (value.isEmpty())
                {
                    value = childText(entry, "value");
                }
                parameters.add(new Param(name, value));
            }
        }
        return parameters;
    }

    /**
     * Some projects store only a path in originalUri. Resolve it against the
     * interface endpoint instead of letting RawHttpRequest treat it as a host.
     */
    private static String resolveUrl(String endpoint, String url)
    {
        if (url == null || url.isEmpty()
                || url.contains("://") || url.startsWith("//")
                || endpoint == null || endpoint.isBlank())
        {
            return url == null ? "" : url;
        }

        String base = endpoint.trim();
        if (url.startsWith("?") || url.startsWith("#"))
        {
            return stripTrailingSlash(base) + url;
        }

        try
        {
            URI baseUri = URI.create(base.endsWith("/") ? base : base + "/");
            if (baseUri.isAbsolute())
            {
                URI resolved = baseUri.resolve(url);
                if (resolved.isAbsolute())
                {
                    return resolved.toString();
                }
            }
        }
        catch (IllegalArgumentException ignored)
        {
            // Fall through to the simple concatenation below.
        }

        base = stripTrailingSlash(base);
        return url.startsWith("/") ? base + url : base + "/" + url;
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

    private static String buildUrl(String endpoint, String resourcePath, List<Param> parameters)
    {
        if (endpoint == null || endpoint.isBlank())
        {
            return "";
        }

        String base = endpoint.trim();
        String path = resourcePath == null ? "" : resourcePath.trim();
        if (!path.isEmpty())
        {
            if (base.endsWith("/") && path.startsWith("/"))
            {
                base = base.substring(0, base.length() - 1);
            }
            else if (!base.endsWith("/") && !path.startsWith("/"))
            {
                base = base + "/";
            }
            base = base + path;
        }

        StringBuilder url = new StringBuilder(base);
        char separator = url.indexOf("?") >= 0 ? '&' : '?';
        boolean first = true;
        for (Param parameter : parameters)
        {
            url.append(first ? separator : '&');
            url.append(encode(parameter.name)).append('=').append(encode(parameter.value));
            first = false;
        }
        return url.toString();
    }

    private static String encode(String value)
    {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8)
                .replace("+", "%20");
    }

    // ------------------------------------------------------------------
    // Body
    // ------------------------------------------------------------------

    private static String body(Element restRequest)
    {
        Element request = firstChild(restRequest, "request");
        if (request == null)
        {
            // Interface-level REST requests store the body directly on the
            // request element, whereas test-step requests nest con:request.
            return "request".equals(elementName(restRequest)) ? elementText(restRequest) : "";
        }
        return elementText(request);
    }

    private static String elementText(Element element)
    {
        if (!hasElementChildren(element))
        {
            return element.getTextContent();
        }

        try
        {
            Transformer transformer = TransformerFactory.newInstance().newTransformer();
            transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
            StringWriter writer = new StringWriter();
            for (Node child = element.getFirstChild(); child != null; child = child.getNextSibling())
            {
                transformer.transform(new DOMSource(child), new StreamResult(writer));
            }
            return writer.toString();
        }
        catch (Exception ignored)
        {
            return element.getTextContent();
        }
    }

    private static boolean hasElementChildren(Element element)
    {
        for (Node child = element.getFirstChild(); child != null; child = child.getNextSibling())
        {
            if (child.getNodeType() == Node.ELEMENT_NODE)
            {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // DOM helpers
    // ------------------------------------------------------------------

    private static Document parseXml(String xml) throws Exception
    {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        setFeature(factory, XMLConstants.FEATURE_SECURE_PROCESSING, true);
        setFeature(factory, "http://apache.org/xml/features/disallow-doctype-decl", true);
        setFeature(factory, "http://xml.org/sax/features/external-general-entities", false);
        setFeature(factory, "http://xml.org/sax/features/external-parameter-entities", false);
        setFeature(factory, "http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        setAttribute(factory, XMLConstants.ACCESS_EXTERNAL_DTD, "");
        setAttribute(factory, XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);

        DocumentBuilder builder = factory.newDocumentBuilder();
        builder.setErrorHandler(new ErrorHandler()
        {
            @Override
            public void warning(SAXParseException exception)
            {
                // Warnings are non-fatal; tolerate them for sloppy projects.
            }

            @Override
            public void error(SAXParseException exception) throws SAXException
            {
                throw exception;
            }

            @Override
            public void fatalError(SAXParseException exception) throws SAXException
            {
                throw exception;
            }
        });
        return builder.parse(new InputSource(new StringReader(xml)));
    }

    private static void setFeature(DocumentBuilderFactory factory, String feature, boolean value)
    {
        try
        {
            factory.setFeature(feature, value);
        }
        catch (Exception ignored)
        {
            // Not all parsers expose every feature.
        }
    }

    private static void setAttribute(DocumentBuilderFactory factory, String name, String value)
    {
        try
        {
            factory.setAttribute(name, value);
        }
        catch (Exception ignored)
        {
            // Not all parsers expose every attribute.
        }
    }

    private static List<Element> children(Element parent, String localName)
    {
        List<Element> result = new ArrayList<>();
        if (parent == null)
        {
            return result;
        }
        for (Node child = parent.getFirstChild(); child != null; child = child.getNextSibling())
        {
            if (child.getNodeType() == Node.ELEMENT_NODE
                    && localName.equals(elementName((Element) child)))
            {
                result.add((Element) child);
            }
        }
        return result;
    }

    private static String elementName(Element element)
    {
        return element.getLocalName() == null ? element.getNodeName() : element.getLocalName();
    }

    private static Element firstChild(Element parent, String localName)
    {
        List<Element> matches = children(parent, localName);
        return matches.isEmpty() ? null : matches.get(0);
    }

    private static String childText(Element parent, String localName)
    {
        Element child = firstChild(parent, localName);
        return child == null ? "" : child.getTextContent().trim();
    }

    private static List<Element> descendants(Element root, String localName)
    {
        List<Element> result = new ArrayList<>();
        if (root == null)
        {
            return result;
        }
        NodeList nodes = root.getElementsByTagNameNS("*", localName);
        for (int i = 0; i < nodes.getLength(); i++)
        {
            result.add((Element) nodes.item(i));
        }
        return result;
    }

    private static Element firstDescendant(Element root, String localName)
    {
        List<Element> matches = descendants(root, localName);
        return matches.isEmpty() ? null : matches.get(0);
    }

    private static String firstDescendantText(Element root, String localName)
    {
        Element element = firstDescendant(root, localName);
        return element == null ? "" : element.getTextContent().trim();
    }

    private static String xmlUnescape(String value)
    {
        return value.replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&amp;", "&");
    }
}
