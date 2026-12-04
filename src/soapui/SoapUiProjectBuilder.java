package soapui;

import org.w3c.dom.Document;
import org.w3c.dom.Element;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.StringWriter;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Builds a native SoapUI project XML from a list of captured requests.
 *
 * The resulting project has:
 *   - one REST interface per origin (scheme://host:port)
 *   - one resource per URL path
 *   - one method per HTTP method
 *   - one request per captured sample
 *   - one test suite / test case with one REST request test step per sample
 *
 * The layout was validated against SoapUI 5.10.1's testrunner.
 */
public final class SoapUiProjectBuilder
{
    private static final String CON_NS = "http://eviware.com/soapui/config";
    private static final String XSI_NS = "http://www.w3.org/2001/XMLSchema-instance";
    private static final String XMLNS_NS = "http://www.w3.org/2000/xmlns/";

    /**
     * Headers that SoapUI (or its HTTP client) must generate itself. Sending a
     * captured value for these can produce duplicate or stale headers.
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

    private Document doc;

    public String build(String projectName, List<Sample> samples)
    {
        try
        {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            doc = factory.newDocumentBuilder().newDocument();
        }
        catch (Exception e)
        {
            throw new IllegalStateException("Could not create XML document", e);
        }

        Map<String, OriginGroup> origins = group(samples);

        Element root = doc.createElementNS(CON_NS, "con:soapui-project");
        root.setAttribute("id", uuid());
        root.setAttribute("activeEnvironment", "Default");
        root.setAttribute("name", projectName);
        root.setAttribute("resourceRoot", "");
        root.setAttribute("soapui-version", "5.10.1");
        root.setAttribute("abortOnError", "false");
        root.setAttribute("runType", "SEQUENTIAL");
        root.setAttributeNS(XMLNS_NS, "xmlns:con", CON_NS);
        root.setAttributeNS(XMLNS_NS, "xmlns:xsi", XSI_NS);
        doc.appendChild(root);

        root.appendChild(el("con:settings"));

        for (OriginGroup origin : origins.values())
        {
            root.appendChild(buildInterface(origin));
        }

        root.appendChild(buildTestSuite(projectName, origins));

        root.appendChild(el("con:properties"));
        root.appendChild(el("con:wssContainer"));
        root.appendChild(el("con:oAuth2ProfileContainer"));
        root.appendChild(el("con:sensitiveInformation"));

        return serialize(doc);
    }

    // ------------------------------------------------------------------
    // Model grouping
    // ------------------------------------------------------------------

    private static Map<String, OriginGroup> group(List<Sample> samples)
    {
        Map<String, OriginGroup> origins = new TreeMap<>();
        for (Sample sample : samples)
        {
            OriginGroup origin = origins.computeIfAbsent(sample.origin, OriginGroup::new);
            PathGroup path = origin.paths.computeIfAbsent(sample.path, PathGroup::new);
            MethodGroup method = path.methods.computeIfAbsent(sample.method, MethodGroup::new);
            method.samples.add(sample);
        }
        return origins;
    }

    private static final class OriginGroup
    {
        final String origin;
        final Map<String, PathGroup> paths = new TreeMap<>();

        OriginGroup(String origin)
        {
            this.origin = origin;
        }
    }

    private static final class PathGroup
    {
        final String path;
        final Map<String, MethodGroup> methods = new TreeMap<>();

        PathGroup(String path)
        {
            this.path = path;
        }
    }

    private static final class MethodGroup
    {
        final String method;
        final List<Sample> samples = new ArrayList<>();

        MethodGroup(String method)
        {
            this.method = method;
        }
    }

    // ------------------------------------------------------------------
    // Interface / resource / method / request
    // ------------------------------------------------------------------

    private Element buildInterface(OriginGroup origin)
    {
        Element iface = el("con:interface");
        iface.setAttribute("id", uuid());
        iface.setAttributeNS(XSI_NS, "xsi:type", "con:RestService");
        iface.setAttribute("wadlVersion", "http://wadl.dev.java.net/2009/02");
        iface.setAttribute("name", origin.origin);
        iface.setAttribute("type", "rest");
        iface.setAttribute("basePath", "");

        iface.appendChild(el("con:settings"));

        Element definitionCache = el("con:definitionCache");
        definitionCache.setAttribute("type", "TEXT");
        definitionCache.setAttribute("rootPart", "");
        iface.appendChild(definitionCache);

        Element endpoints = el("con:endpoints");
        endpoints.appendChild(textEl("con:endpoint", origin.origin));
        iface.appendChild(endpoints);

        for (PathGroup path : origin.paths.values())
        {
            iface.appendChild(buildResource(path));
        }

        return iface;
    }

    private Element buildResource(PathGroup path)
    {
        Element resource = el("con:resource");
        resource.setAttribute("id", uuid());
        resource.setAttribute("name", path.path);
        resource.setAttribute("path", path.path);
        resource.appendChild(el("con:settings"));
        resource.appendChild(el("con:parameters"));

        for (MethodGroup method : path.methods.values())
        {
            resource.appendChild(buildMethod(method));
        }

        return resource;
    }

    private Element buildMethod(MethodGroup method)
    {
        Element element = el("con:method");
        element.setAttribute("id", uuid());
        element.setAttribute("name", method.method);
        element.setAttribute("method", method.method);
        element.appendChild(el("con:settings"));

        Element parameters = el("con:parameters");
        for (String key : queryKeys(method.samples))
        {
            Element parameter = el("con:parameter");
            parameter.setAttribute("required", "false");
            parameter.appendChild(textEl("con:name", key));
            parameter.appendChild(textEl("con:style", "QUERY"));
            parameters.appendChild(parameter);
        }
        element.appendChild(parameters);

        int index = 0;
        for (Sample sample : method.samples)
        {
            element.appendChild(buildInterfaceRequest(sample, index++));
        }

        return element;
    }

    private Element buildInterfaceRequest(Sample sample, int index)
    {
        Element request = el("con:request");
        request.setAttribute("id", uuid());
        request.setAttribute("name", requestName(sample, index));
        request.setAttribute("mediaType", mediaType(sample));
        request.appendChild(headersSetting(sample.headers));
        request.appendChild(textEl("con:endpoint", sample.origin));
        request.appendChild(textEl("con:request", sanitizeXmlText(sample.body)));
        request.appendChild(credentials());
        request.appendChild(jmsConfig());
        request.appendChild(el("con:jmsPropertyConfig"));
        request.appendChild(parametersElement(sample));
        return request;
    }

    // ------------------------------------------------------------------
    // Test suite / test case / test step
    // ------------------------------------------------------------------

    private Element buildTestSuite(String projectName, Map<String, OriginGroup> origins)
    {
        Element suite = el("con:testSuite");
        suite.setAttribute("id", uuid());
        suite.setAttribute("name", projectName + " TestSuite");
        suite.appendChild(textEl("con:description", "Generated from the Burp Suite site map"));
        suite.appendChild(el("con:settings"));
        suite.appendChild(textEl("con:runType", "SEQUENTIAL"));

        Element testCase = el("con:testCase");
        testCase.setAttribute("id", uuid());
        testCase.setAttribute("failOnError", "true");
        testCase.setAttribute("failTestCaseOnErrors", "true");
        testCase.setAttribute("keepSession", "false");
        testCase.setAttribute("maxResults", "0");
        testCase.setAttribute("name", "Site Map Requests");
        testCase.setAttribute("searchProperties", "true");
        testCase.appendChild(textEl("con:description", "One test step per captured request"));
        testCase.appendChild(el("con:settings"));

        Set<String> usedNames = new LinkedHashSet<>();
        for (OriginGroup origin : origins.values())
        {
            for (PathGroup path : origin.paths.values())
            {
                for (MethodGroup method : path.methods.values())
                {
                    for (Sample sample : method.samples)
                    {
                        String name = uniqueName(stepName(sample), usedNames);
                        testCase.appendChild(buildTestStep(sample, name));
                    }
                }
            }
        }

        testCase.appendChild(el("con:properties"));
        suite.appendChild(testCase);
        suite.appendChild(el("con:properties"));
        return suite;
    }

    private Element buildTestStep(Sample sample, String name)
    {
        Element step = el("con:testStep");
        step.setAttribute("id", uuid());
        step.setAttribute("type", "restrequest");
        step.setAttribute("name", name);
        step.appendChild(el("con:settings"));

        Element config = el("con:config");
        config.setAttribute("service", sample.origin);
        config.setAttribute("resourcePath", sample.path);
        config.setAttribute("methodName", sample.method);
        config.setAttributeNS(XSI_NS, "xsi:type", "con:RestRequestStep");

        Element request = el("con:restRequest");
        request.setAttribute("id", uuid());
        request.setAttribute("name", name);
        request.setAttribute("mediaType", mediaType(sample));
        request.appendChild(headersSetting(sample.headers));
        request.appendChild(textEl("con:endpoint", sample.origin));
        request.appendChild(textEl("con:request", sanitizeXmlText(sample.body)));
        request.appendChild(textEl("con:originalUri", sample.url));
        request.appendChild(credentials());
        request.appendChild(jmsConfig());
        request.appendChild(el("con:jmsPropertyConfig"));
        request.appendChild(parametersElement(sample));

        config.appendChild(request);
        step.appendChild(config);
        return step;
    }

    // ------------------------------------------------------------------
    // Shared request pieces
    // ------------------------------------------------------------------

    private Element headersSetting(Map<String, String> headers)
    {
        Element settings = el("con:settings");
        Element setting = el("con:setting");
        setting.setAttribute("id", "com.eviware.soapui.impl.wsdl.WsdlRequest@request-headers");
        setting.setTextContent(headerFragment(headers));
        settings.appendChild(setting);
        return settings;
    }

    private String headerFragment(Map<String, String> headers)
    {
        try
        {
            Document fragmentDoc = DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument();
            Element fragment = fragmentDoc.createElement("xml-fragment");
            fragment.setAttributeNS(XMLNS_NS, "xmlns:con", CON_NS);
            fragmentDoc.appendChild(fragment);

            boolean any = false;
            for (Map.Entry<String, String> header : headers.entrySet())
            {
                String name = header.getKey();
                if (name == null || name.isEmpty() || SKIP_HEADERS.contains(name.toLowerCase()))
                {
                    continue;
                }
                Element entry = fragmentDoc.createElementNS(CON_NS, "con:entry");
                entry.setAttribute("key", name);
                entry.setAttribute("value", header.getValue() == null ? "" : header.getValue());
                fragment.appendChild(entry);
                any = true;
            }

            if (!any)
            {
                return "<xml-fragment/>";
            }
            return serializeFragment(fragmentDoc);
        }
        catch (Exception e)
        {
            throw new IllegalStateException("Could not serialize request headers", e);
        }
    }

    private Element parametersElement(Sample sample)
    {
        Element parameters = el("con:parameters");
        for (Map.Entry<String, String> param : queryParameters(sample.query).entrySet())
        {
            Element entry = doc.createElementNS(CON_NS, "entry");
            entry.setAttribute("key", param.getKey());
            entry.setAttribute("value", param.getValue());
            parameters.appendChild(entry);
        }
        return parameters;
    }

    private Element credentials()
    {
        Element credentials = el("con:credentials");
        credentials.appendChild(textEl("con:authType", "No Authorization"));
        return credentials;
    }

    private Element jmsConfig()
    {
        Element jms = el("con:jmsConfig");
        jms.setAttribute("JMSDeliveryMode", "PERSISTENT");
        return jms;
    }

    // ------------------------------------------------------------------
    // Naming and content helpers
    // ------------------------------------------------------------------

    private static Set<String> queryKeys(List<Sample> samples)
    {
        Set<String> keys = new LinkedHashSet<>();
        for (Sample sample : samples)
        {
            keys.addAll(queryParameters(sample.query).keySet());
        }
        return keys;
    }

    private static Map<String, String> queryParameters(String query)
    {
        Map<String, String> result = new LinkedHashMap<>();
        if (query == null)
        {
            return result;
        }
        String value = query.startsWith("?") ? query.substring(1) : query;
        if (value.isEmpty())
        {
            return result;
        }
        for (String part : value.split("&", -1))
        {
            if (part.isEmpty())
            {
                continue;
            }
            int equals = part.indexOf('=');
            String key = equals >= 0 ? part.substring(0, equals) : part;
            String val = equals >= 0 ? part.substring(equals + 1) : "";
            key = decode(key);
            val = decode(val);
            result.put(key, val);
        }
        return result;
    }

    private static String decode(String value)
    {
        try
        {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        }
        catch (IllegalArgumentException e)
        {
            return value;
        }
    }

    private static String requestName(Sample sample, int index)
    {
        String base = sample.method + " " + sample.path;
        if (index > 0)
        {
            base += " #" + (index + 1);
        }
        return base;
    }

    private static String stepName(Sample sample)
    {
        String name = sample.method + " " + sample.path;
        String query = sample.query == null ? "" : sample.query;
        if (!query.isEmpty())
        {
            String suffix = query.length() > 60 ? query.substring(0, 60) + "..." : query;
            name += " ?" + suffix;
        }
        return name;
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

    private static String mediaType(Sample sample)
    {
        for (Map.Entry<String, String> header : sample.headers.entrySet())
        {
            if ("content-type".equalsIgnoreCase(header.getKey()))
            {
                String value = header.getValue();
                if (value != null && !value.isBlank())
                {
                    int semicolon = value.indexOf(';');
                    return (semicolon >= 0 ? value.substring(0, semicolon) : value).trim();
                }
            }
        }

        String body = sample.body == null ? "" : sample.body.trim();
        if (body.startsWith("{") || body.startsWith("["))
        {
            return "application/json";
        }
        if (body.startsWith("<"))
        {
            return "application/xml";
        }
        return "text/plain";
    }

    /**
     * Removes characters that are not legal in XML 1.0. Burp can capture
     * arbitrary bytes, but SoapUI project files are XML text.
     */
    private static String sanitizeXmlText(String value)
    {
        if (value == null || value.isEmpty())
        {
            return "";
        }
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++)
        {
            char c = value.charAt(i);
            if (c == '\t' || c == '\n' || c == '\r' || (c >= 0x20 && c != 0xFFFE && c != 0xFFFF))
            {
                out.append(c);
            }
        }
        return out.toString();
    }

    // ------------------------------------------------------------------
    // DOM helpers
    // ------------------------------------------------------------------

    private Element el(String name)
    {
        return doc.createElementNS(CON_NS, name);
    }

    private Element textEl(String name, String text)
    {
        Element element = el(name);
        element.setTextContent(text == null ? "" : text);
        return element;
    }

    private static String uuid()
    {
        return UUID.randomUUID().toString();
    }

    private static String serializeFragment(Document document)
    {
        try
        {
            TransformerFactory factory = TransformerFactory.newInstance();
            Transformer transformer = factory.newTransformer();
            transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
            transformer.setOutputProperty(OutputKeys.INDENT, "no");
            transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");

            StringWriter writer = new StringWriter();
            transformer.transform(new DOMSource(document), new StreamResult(writer));
            return writer.toString();
        }
        catch (Exception e)
        {
            throw new IllegalStateException("Could not serialize request headers", e);
        }
    }

    private static String serialize(Document document)
    {
        try
        {
            TransformerFactory factory = TransformerFactory.newInstance();
            Transformer transformer = factory.newTransformer();
            transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
            transformer.setOutputProperty(OutputKeys.INDENT, "yes");
            transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "no");
            transformer.setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "2");

            StringWriter writer = new StringWriter();
            transformer.transform(new DOMSource(document), new StreamResult(writer));
            return writer.toString();
        }
        catch (Exception e)
        {
            throw new IllegalStateException("Could not serialize SoapUI project", e);
        }
    }
}
