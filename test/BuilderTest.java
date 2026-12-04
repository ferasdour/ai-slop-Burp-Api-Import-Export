package soapui;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Standalone harness for the XML generator. It does not need Burp: it builds
 * a project from synthetic samples, which can then be executed with SoapUI's
 * testrunner against the local echo server.
 */
public final class BuilderTest
{
    public static void main(String[] args) throws Exception
    {
        String output = args.length > 0 ? args[0] : "generated-soapui-project.xml";

        List<Sample> samples = new ArrayList<>();

        Map<String, String> getHeaders = new LinkedHashMap<>();
        getHeaders.put("X-Test", "abc");
        getHeaders.put("Authorization", "Bearer a&b\"c<d>");
        getHeaders.put("Accept", "application/json");
        samples.add(new Sample(
                "http://127.0.0.1:18080",
                "GET",
                "/api/echo",
                "q=hello%20world&flag",
                "",
                getHeaders,
                "http://127.0.0.1:18080/api/echo?q=hello%20world&flag"));

        Map<String, String> postHeaders = new LinkedHashMap<>();
        postHeaders.put("X-Test", "post-value");
        postHeaders.put("Content-Type", "application/json; charset=utf-8");
        samples.add(new Sample(
                "http://127.0.0.1:18080",
                "POST",
                "/api/echo",
                "",
                "{\"name\":\"alice\",\"note\":\"hello & goodbye\"}",
                postHeaders,
                "http://127.0.0.1:18080/api/echo"));

        Map<String, String> nestedHeaders = new LinkedHashMap<>();
        nestedHeaders.put("Accept", "application/json");
        samples.add(new Sample(
                "http://127.0.0.1:18080",
                "GET",
                "/api/v1/users/123",
                "expand=true",
                "",
                nestedHeaders,
                "http://127.0.0.1:18080/api/v1/users/123?expand=true"));

        samples.add(new Sample(
                "http://127.0.0.1:18080",
                "DELETE",
                "/api/v1/users/123",
                "",
                "",
                nestedHeaders,
                "http://127.0.0.1:18080/api/v1/users/123"));

        // A second sample with the same method and path: exercises multiple
        // con:request elements under one con:method.
        samples.add(new Sample(
                "http://127.0.0.1:18080",
                "GET",
                "/api/echo",
                "q=second&flag=1",
                "",
                getHeaders,
                "http://127.0.0.1:18080/api/echo?q=second&flag=1"));

        // XML body and a header value containing quotes and ampersands.
        Map<String, String> xmlHeaders = new LinkedHashMap<>();
        xmlHeaders.put("Content-Type", "application/xml");
        xmlHeaders.put("X-Note", "a \"quoted\" & <tagged> value");
        samples.add(new Sample(
                "http://127.0.0.1:18080",
                "POST",
                "/api/xml",
                "",
                "<?xml version=\"1.0\"?><user name=\"alice &amp; bob\">x</user>",
                xmlHeaders,
                "http://127.0.0.1:18080/api/xml"));

        String xml = new SoapUiProjectBuilder().build("Burp Export Test", samples);
        Files.writeString(Path.of(output), xml, StandardCharsets.UTF_8);
        System.out.println("Wrote " + output + " (" + samples.size() + " samples)");
    }
}
