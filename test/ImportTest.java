package soapui;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Standalone checks for the SoapUI/Postman/OpenAPI import parsers. No Burp
 * required.
 */
public final class ImportTest
{
    public static void main(String[] args) throws Exception
    {
        int failures = 0;

        for (String arg : args)
        {
            Path file = Path.of(arg);
            String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
            String content = Files.readString(file, StandardCharsets.UTF_8);

            List<ImportedRequest> requests;
            List<String> warnings;
            if (OpenApiImporter.looksLikeOpenApi(content))
            {
                OpenApiImporter.Result result = OpenApiImporter.parse(content);
                requests = result.requests();
                warnings = result.warnings();
            }
            else if (name.endsWith(".xml"))
            {
                SoapUiProjectImporter.Result result = SoapUiProjectImporter.parse(content);
                requests = result.requests();
                warnings = result.warnings();
            }
            else
            {
                PostmanCollectionImporter.Result result = PostmanCollectionImporter.parse(content);
                requests = result.requests();
                warnings = result.warnings();
            }

            System.out.println("=== " + file.getFileName() + " ===");
            System.out.println("requests=" + requests.size() + " warnings=" + warnings.size());
            if (requests.isEmpty())
            {
                failures++;
            }

            int bad = 0;
            for (ImportedRequest request : requests)
            {
                try
                {
                    RawHttpRequest raw = RawHttpRequest.from(request);
                    String expected = raw.method + " " + raw.target + " HTTP/1.1\r\n";
                    if (!raw.toRawString().startsWith(expected))
                    {
                        throw new IllegalStateException("unexpected request line");
                    }
                    if (!raw.host.isEmpty() && raw.port < 1)
                    {
                        throw new IllegalStateException("invalid port");
                    }
                }
                catch (Throwable t)
                {
                    bad++;
                    if (bad <= 5)
                    {
                        System.out.println("BAD: " + request.name + " [" + request.method + " "
                                + request.url + "] -> " + t);
                    }
                }
            }
            System.out.println("bad=" + bad);
            failures += bad;

            for (int i = 0; i < Math.min(3, requests.size()); i++)
            {
                ImportedRequest request = requests.get(i);
                System.out.println("  " + request.method + " " + request.url
                        + " headers=" + request.headers.size()
                        + " body=" + request.body.length());
            }
            for (int i = 0; i < Math.min(3, warnings.size()); i++)
            {
                System.out.println("  warning: " + warnings.get(i));
            }
        }

        System.out.println(failures == 0 ? "OK" : "FAILURES=" + failures);
        if (failures != 0)
        {
            System.exit(1);
        }
    }
}
