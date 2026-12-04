package soapui;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * Unit checks for the import parsers and raw-request builder.
 */
public final class ImportUnitTest
{
    private static int checks;

    public static void main(String[] args) throws Exception
    {
        testRawHttpRequest();
        testPostmanV1();
        testPostmanV2();
        testSoapUiTestStep();
        testSoapUiRelativeUri();
        testSoapUiInterfaceFallback();
        testSoapUiRejectsDoctype();
        testJsonParser();
        System.out.println("OK: " + checks + " checks");
    }

    // ------------------------------------------------------------------
    // Raw HTTP request
    // ------------------------------------------------------------------

    private static void testRawHttpRequest()
    {
        ImportedRequest request = new ImportedRequest(
                "post", "post", "https://example.com:8443/a b?q=1 2#frag",
                List.of(
                        new ImportedRequest.Header("Host", "wrong.example"),
                        new ImportedRequest.Header("Content-Type", "text/plain")),
                "héllo");

        RawHttpRequest raw = RawHttpRequest.from(request);
        check(raw.host.equals("example.com"), "host");
        check(raw.port == 8443, "port");
        check(raw.secure, "secure");
        check(raw.target.equals("/a%20b?q=1%202"), "target without fragment/space: " + raw.target);
        check(raw.hostHeader().equals("example.com:8443"), "host header");
        check(raw.method.equals("POST"), "method uppercased");
        check(raw.headers.stream().noneMatch(h -> h.name().equalsIgnoreCase("Host")),
                "Host header removed");
        check(raw.headers.stream().anyMatch(h -> h.name().equalsIgnoreCase("Content-Length")
                && h.value().equals("6")), "UTF-8 content length");
        check(raw.toRawString().startsWith("POST /a%20b?q=1%202 HTTP/1.1\r\n"),
                "request line");
        check(raw.toRawString().endsWith("\r\n\r\nhéllo"), "body");

        RawHttpRequest ipv6 = RawHttpRequest.from(new ImportedRequest(
                "v6", "GET", "http://[::1]:8080/x", List.of(), ""));
        check(ipv6.host.equals("::1"), "IPv6 host");
        check(ipv6.hostHeader().equals("[::1]:8080"), "IPv6 host header");

        RawHttpRequest schemeless = RawHttpRequest.from(new ImportedRequest(
                "scheme", "GET", "example.com/x", List.of(), ""));
        check(schemeless.secure && schemeless.port == 443, "default https");
        check(schemeless.hostHeader().equals("example.com"), "default port omitted");

        RawHttpRequest userinfo = RawHttpRequest.from(new ImportedRequest(
                "userinfo", "GET", "https://user:pass@example.com/x", List.of(), ""));
        check(userinfo.host.equals("example.com"), "userinfo stripped");
        check(userinfo.target.equals("/x"), "target after userinfo");

        expectThrows(() -> RawHttpRequest.from(
                new ImportedRequest("bad", "GET", "https://", List.of(), "")),
                "invalid URL rejected");
        expectThrows(() -> RawHttpRequest.from(
                new ImportedRequest("scheme", "GET", "ftp://example.com/x", List.of(), "")),
                "unsupported scheme rejected");
        expectThrows(() -> RawHttpRequest.from(
                new ImportedRequest("port", "GET", "http://example.com:+80/x", List.of(), "")),
                "non-numeric port rejected");
        expectThrows(() -> RawHttpRequest.from(
                new ImportedRequest("method", "GET\r\nX-Evil: 1", "http://example.com/x",
                        List.of(), "")),
                "request-line injection in method rejected");
        expectThrows(() -> RawHttpRequest.from(
                new ImportedRequest("header", "GET", "http://example.com/x",
                        List.of(new ImportedRequest.Header("X-Test\r\nX-Evil", "1")), "")),
                "header-name injection rejected");
        expectThrows(() -> RawHttpRequest.from(
                new ImportedRequest("path", "GET", "http://example.com/a\r\nX-Evil: 1",
                        List.of(), "")),
                "request-line injection in path rejected");

        RawHttpRequest sanitized = RawHttpRequest.from(new ImportedRequest(
                "value", "GET", "http://example.com/x",
                List.of(new ImportedRequest.Header("X-Test", "a\r\nb\u0000c")), ""));
        check("a  b c".equals(sanitized.headers.get(0).value()),
                "header value controls sanitized: " + sanitized.headers.get(0).value());
    }

    // ------------------------------------------------------------------
    // Postman
    // ------------------------------------------------------------------

    private static void testPostmanV1() throws Exception
    {
        String json = """
                {
                  "name": "legacy",
                  "requests": [
                    {
                      "name": "first",
                      "method": "POST",
                      "url": "http://example.com/a?x=1",
                      "headers": "X-One: 1\\nY-Two: two:three",
                      "rawModeData": "hello"
                    }
                  ]
                }
                """;

        PostmanCollectionImporter.Result result = PostmanCollectionImporter.parse(json);
        check(result.requests().size() == 1, "v1 request count");
        ImportedRequest request = result.requests().get(0);
        check(request.method.equals("POST"), "v1 method");
        check(request.url.equals("http://example.com/a?x=1"), "v1 url");
        check(request.body.equals("hello"), "v1 body");
        check("1".equals(request.header("X-One")), "v1 first header");
        check("two:three".equals(request.header("Y-Two")), "v1 header value keeps colon");
    }

    private static void testPostmanV2() throws Exception
    {
        String json = """
                {
                  "info": {"name": "modern", "schema": "v2.1"},
                  "variable": [
                    {"key": "base", "value": "http://example.com"},
                    {"key": "user", "value": "alice"},
                    {"key": "pass", "value": "secret"},
                    {"key": "id", "value": "7"}
                  ],
                  "auth": {
                    "type": "bearer",
                    "bearer": [{"key": "token", "value": "collection-token"}]
                  },
                  "item": [
                    {
                      "name": "folder",
                      "item": [
                        {
                          "name": "raw",
                          "request": {
                            "method": "PUT",
                            "url": "{{base}}/a?x=1",
                            "header": [
                              {"key": "X-Test", "value": "yes"},
                              {"key": "X-Off", "value": "no", "disabled": true}
                            ],
                            "body": {"mode": "raw", "raw": "{\\"a\\":1}"},
                            "auth": {"type": "bearer", "bearer": [
                              {"key": "token", "value": "tok"}
                            ]}
                          }
                        },
                        {
                          "name": "form",
                          "request": {
                            "method": "POST",
                            "url": {"raw": "{{base}}/form"},
                            "body": {"mode": "urlencoded", "urlencoded": [
                              {"key": "a", "value": "b c"},
                              {"key": "off", "value": "x", "disabled": true}
                            ]}
                          }
                        },
                        {
                          "name": "graphql",
                          "request": {
                            "method": "POST",
                            "url": "{{base}}/graphql",
                            "body": {
                              "mode": "graphql",
                              "graphql": {
                                "query": "query { user(id: {{id}}) { name } }",
                                "variables": "{\\"id\\":1}"
                              }
                            }
                          }
                        },
                        {
                          "name": "basic",
                          "request": {
                            "method": "GET",
                            "url": "{{base}}/basic",
                            "auth": {
                              "type": "basic",
                              "basic": [
                                {"key": "username", "value": "{{user}}"},
                                {"key": "password", "value": "{{pass}}"}
                              ]
                            }
                          }
                        }
                      ]
                    }
                  ]
                }
                """;

        PostmanCollectionImporter.Result result = PostmanCollectionImporter.parse(json);
        check(result.requests().size() == 4, "v2 request count");
        ImportedRequest raw = result.requests().get(0);
        check(raw.method.equals("PUT"), "v2 method");
        check(raw.url.equals("http://example.com/a?x=1"), "v2 variable substitution: " + raw.url);
        check(raw.body.equals("{\"a\":1}"), "v2 raw body");
        check("yes".equals(raw.header("X-Test")), "v2 header");
        check(raw.header("X-Off") == null, "v2 disabled header skipped");
        check("Bearer tok".equals(raw.header("Authorization")), "v2 bearer auth");

        ImportedRequest form = result.requests().get(1);
        check(form.body.equals("a=b%20c"), "v2 urlencoded body: " + form.body);
        check("application/x-www-form-urlencoded".equals(form.header("Content-Type")),
                "v2 form content type");
        check("Bearer collection-token".equals(form.header("Authorization")),
                "v2 collection auth inherited: " + form.header("Authorization"));

        ImportedRequest graphql = result.requests().get(2);
        check(graphql.url.equals("http://example.com/graphql"), "v2 GraphQL URL");
        check(graphql.body.contains("\"query\": \"query { user(id: 7) { name } }\""),
                "v2 GraphQL query: " + graphql.body);
        check(graphql.body.contains("\"variables\": {"), "v2 GraphQL variables object: "
                + graphql.body);
        check(graphql.body.contains("\"id\": 1"), "v2 GraphQL variables content: "
                + graphql.body);
        check("application/json".equals(graphql.header("Content-Type")),
                "v2 GraphQL content type");

        ImportedRequest basic = result.requests().get(3);
        check(basic.url.equals("http://example.com/basic"), "v2 basic URL");
        check(("Basic " + java.util.Base64.getEncoder().encodeToString(
                "alice:secret".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .equals(basic.header("Authorization")),
                "v2 basic auth variables substituted: " + basic.header("Authorization"));
    }

    // ------------------------------------------------------------------
    // SoapUI
    // ------------------------------------------------------------------

    private static void testSoapUiTestStep() throws Exception
    {
        String xml = """
                <con:soapui-project xmlns:con="http://eviware.com/soapui/config" name="p">
                  <con:testSuite name="s">
                    <con:testCase name="c">
                      <con:testStep type="restrequest" name="GET /a">
                        <con:config service="http://example.com" resourcePath="/a"
                                    methodName="GET" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                                    xsi:type="con:RestRequestStep">
                          <con:restRequest name="GET /a" mediaType="application/json">
                            <con:settings>
                              <con:setting id="com.eviware.soapui.impl.wsdl.WsdlRequest@request-headers"><![CDATA[<xml-fragment xmlns:con="http://eviware.com/soapui/config"><con:entry key="X-Test" value="a&amp;b"/></xml-fragment>]]></con:setting>
                            </con:settings>
                            <con:endpoint>http://example.com</con:endpoint>
                            <con:request>{"a":1}</con:request>
                            <con:originalUri>http://example.com/a?q=1</con:originalUri>
                            <con:parameters>
                              <entry key="q" value="1"/>
                            </con:parameters>
                          </con:restRequest>
                        </con:config>
                      </con:testStep>
                    </con:testCase>
                  </con:testSuite>
                </con:soapui-project>
                """;

        SoapUiProjectImporter.Result result = SoapUiProjectImporter.parse(xml);
        check(result.requests().size() == 1, "SoapUI test step count");
        ImportedRequest request = result.requests().get(0);
        check(request.method.equals("GET"), "SoapUI method");
        check(request.url.equals("http://example.com/a?q=1"), "SoapUI original URI");
        check(request.body.equals("{\"a\":1}"), "SoapUI body");
        check("a&b".equals(request.header("X-Test")), "SoapUI escaped header: "
                + request.header("X-Test"));
    }

    private static void testSoapUiRelativeUri() throws Exception
    {
        String xml = """
                <con:soapui-project xmlns:con="http://eviware.com/soapui/config" name="p">
                  <con:testSuite name="s">
                    <con:testCase name="c">
                      <con:testStep type="restrequest" name="GET /relative">
                        <con:config service="http://example.com" resourcePath="/relative"
                                    methodName="GET" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                                    xsi:type="con:RestRequestStep">
                          <con:restRequest name="GET /relative">
                            <con:endpoint>http://example.com</con:endpoint>
                            <con:originalUri>/relative?x=1</con:originalUri>
                          </con:restRequest>
                        </con:config>
                      </con:testStep>
                    </con:testCase>
                  </con:testSuite>
                </con:soapui-project>
                """;

        SoapUiProjectImporter.Result result = SoapUiProjectImporter.parse(xml);
        check(result.requests().size() == 1, "relative URI count");
        check(result.requests().get(0).url.equals("http://example.com/relative?x=1"),
                "relative URI resolved: " + result.requests().get(0).url);
    }

    private static void testSoapUiRejectsDoctype() throws Exception
    {
        String xml = """
                <?xml version="1.0"?>
                <!DOCTYPE project [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
                <con:soapui-project xmlns:con="http://eviware.com/soapui/config" name="p">
                  <con:testSuite name="&xxe;"/>
                </con:soapui-project>
                """;

        expectThrows(() -> SoapUiProjectImporter.parse(xml),
                "DOCTYPE / external entity rejected");
    }

    private static void testSoapUiInterfaceFallback() throws Exception
    {
        String xml = """
                <con:soapui-project xmlns:con="http://eviware.com/soapui/config" name="p">
                  <con:interface type="rest" name="http://example.com">
                    <con:endpoints>
                      <con:endpoint>http://example.com</con:endpoint>
                    </con:endpoints>
                    <con:resource path="/b" name="/b">
                      <con:method method="POST" name="POST">
                        <con:request name="POST /b" mediaType="application/json">
                          <con:request>{"b":2}</con:request>
                          <con:parameters>
                            <entry key="z" value="9"/>
                          </con:parameters>
                        </con:request>
                      </con:method>
                    </con:resource>
                  </con:interface>
                </con:soapui-project>
                """;

        SoapUiProjectImporter.Result result = SoapUiProjectImporter.parse(xml);
        check(result.requests().size() == 1, "SoapUI interface fallback count");
        ImportedRequest request = result.requests().get(0);
        check(request.method.equals("POST"), "SoapUI interface method");
        check(request.url.equals("http://example.com/b?z=9"), "SoapUI interface URL: " + request.url);
        check(request.body.equals("{\"b\":2}"), "SoapUI interface body: " + request.body);
    }

    // ------------------------------------------------------------------
    // JSON parser
    // ------------------------------------------------------------------

    private static void testJsonParser()
    {
        Object parsed = JsonParser.parse("""
                {"a":[1,true,null,"x\\u00e9"],"b":{"c":-2.5e2}}
                """);
        check(parsed instanceof Map<?, ?>, "JSON object");
        Map<?, ?> object = (Map<?, ?>) parsed;
        List<?> array = (List<?>) object.get("a");
        check(array.get(0).equals(1L), "JSON integer");
        check(array.get(1).equals(Boolean.TRUE), "JSON boolean");
        check(array.get(2) == null, "JSON null");
        check(array.get(3).equals("xé"), "JSON unicode escape");
        check(((Map<?, ?>) object.get("b")).get("c").equals(-250.0), "JSON number");

        expectThrows(() -> JsonParser.parse("{\"a\":1,"), "truncated JSON object rejected");
        expectThrows(() -> JsonParser.parse("1e9999"), "non-finite JSON number rejected");

        String deep = "[".repeat(600) + "]".repeat(600);
        expectThrows(() -> JsonParser.parse(deep), "excessively nested JSON rejected");
    }

    // ------------------------------------------------------------------

    private static void check(boolean condition, String message)
    {
        checks++;
        if (!condition)
        {
            throw new AssertionError(message);
        }
    }

    private static void expectThrows(ThrowingRunnable action, String message)
    {
        checks++;
        try
        {
            action.run();
        }
        catch (Throwable expected)
        {
            return;
        }
        throw new AssertionError(message + " (no exception thrown)");
    }

    @FunctionalInterface
    private interface ThrowingRunnable
    {
        void run() throws Exception;
    }
}
