package soapui;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Standalone harness for the Postman generator. The resulting collection can
 * be executed with Newman against the local echo server.
 */
public final class PostmanBuilderTest
{
    public static void main(String[] args) throws Exception
    {
        String output = args.length > 0 ? args[0] : "generated-postman-collection.json";
        String v1Output = args.length > 1 ? args[1] : "generated-postman-v1-collection.json";

        List<Sample> samples = new ArrayList<>();

        Map<String, String> getHeaders = new LinkedHashMap<>();
        getHeaders.put("X-Test", "abc");
        getHeaders.put("Authorization", "Bearer a&b\"c<d>");
        getHeaders.put("Accept", "application/json");
        getHeaders.put("Cookie", "session=abc123; theme=dark");
        getHeaders.put("User-Agent", "Burp-Captured-Agent/1.0");
        samples.add(new Sample(
                "http://127.0.0.1:18080",
                "GET",
                "/api/echo",
                "q=hello%20world&flag&q=second",
                "",
                getHeaders,
                "http://127.0.0.1:18080/api/echo?q=hello%20world&flag&q=second"));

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

        samples.add(new Sample(
                "http://127.0.0.1:18080",
                "GET",
                "/api/echo",
                "q=second&flag=1",
                "",
                getHeaders,
                "http://127.0.0.1:18080/api/echo?q=second&flag=1"));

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

        samples.add(new Sample(
                "http://127.0.0.1:18080",
                "GET",
                "/api/files/a%20b",
                "x=%2F&empty=&novalue",
                "",
                nestedHeaders,
                "http://127.0.0.1:18080/api/files/a%20b?x=%2F&empty=&novalue"));

        samples.add(new Sample(
                "http://127.0.0.1:18080",
                "GET",
                "/",
                "",
                "",
                nestedHeaders,
                "http://127.0.0.1:18080/"));

        String json = new PostmanCollectionBuilder().build("Burp Export Postman Test", samples);
        Files.writeString(Path.of(output), json, StandardCharsets.UTF_8);

        String v1Json = new PostmanV1CollectionBuilder().build("Burp Export Postman V1 Test", samples);
        Files.writeString(Path.of(v1Output), v1Json, StandardCharsets.UTF_8);

        // Both builders can reconstruct the URL from origin/path/query when a
        // sample has no explicit URL.
        Sample noUrl = new Sample(
                "http://127.0.0.1:18080", "GET", "/fallback", "a=1", "", Map.of(), null);
        String expectedFallback = "http://127.0.0.1:18080/fallback?a=1";
        if (!new PostmanCollectionBuilder().build("Fallback", List.of(noUrl))
                .contains(expectedFallback))
        {
            throw new AssertionError("Postman v2.1 URL fallback failed");
        }
        if (!new PostmanV1CollectionBuilder().build("Fallback", List.of(noUrl))
                .contains(expectedFallback))
        {
            throw new AssertionError("Postman v1 URL fallback failed");
        }

        System.out.println("Wrote " + output + " (" + samples.size() + " samples)");
        System.out.println("Wrote " + v1Output + " (" + samples.size() + " samples)");
        System.out.println("URL fallback check: OK");
    }
}
