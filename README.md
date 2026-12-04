# Burp Site Map Exporter (SoapUI + Postman)

A Burp Suite extension that exports a site-map directory (or a multi-selection)
as either:

- a native **SoapUI project** that opens in SoapUI 5.10.1 and contains a
  runnable test suite,
- a **Postman Collection v2.1** that imports into Postman and runs with Newman,
  or
- a legacy **Postman Collection v1** that SoapUI's bundled Postman importer can
  read.

It also imports exported SoapUI projects and Postman collections back into
Burp's Target site map, either without sending them or by sending each request
and storing the real response.

All exports preserve the captured HTTP method, URL, headers, query string, and
request body.

## Why this exists

Burp's site map is a tree of hosts, directories, and requests. The Montoya API
only exposes selected requests, so right-clicking a directory normally gives
you nothing to export. This extension reads the clicked Swing tree node,
collects every request leaf beneath it, and builds the target project directly
(no OpenAPI/WADL conversion step).

## Build

Requirements:

- JDK 17 or newer (`javac` and `jar` on `PATH`, or `JAVA_HOME` set)
- Montoya API 2026.7 jar

The build script looks for the Montoya jar in this order:

1. `-MontoyaJar <path>`
2. `MONTOYA_JAR` environment variable
3. `lib\montoya-api-2026.7.jar`

To download it from Maven Central automatically:

```powershell
.\build.ps1 -DownloadMontoya
```

Or point at an existing jar:

```powershell
$env:JAVA_HOME = "C:\Program Files\Java\jdk-27"
.\build.ps1 -MontoyaJar "C:\path\to\montoya-api-2026.7.jar"
```

The jar is written to `dist\burp-soapui-exporter.jar`. Build output under
`build\`, `dist\`, and `out\` is not committed; attach the built jar to a
GitHub Release instead.

## Install in Burp

1. Open **Extensions > Installed**.
2. Click **Add**.
3. Extension type: **Java**.
4. Select `dist\burp-soapui-exporter.jar` (or the jar attached to a GitHub
   Release).
5. The extension log (Extensions > Output) prints the diagnostics file path.

## Use

### Export

1. Go to **Target > Site map**.
2. Right-click a host, directory, or subdirectory. You do not need to expand
   the folder or pre-select the requests inside it.
3. Choose one of:
   - **Export this site-map branch to SoapUI...**
   - **Export this site-map branch to Postman collection (v2.1)...**
   - **Export this site-map branch to Postman v1 collection (SoapUI import)...**
4. Pick a destination:
   - SoapUI: `.xml` project. Open it with **File > Open Project**.
   - Postman v2.1: `.json` collection for Postman and Newman.
   - Postman v1: `.json` collection for SoapUI's bundled Postman importer.
5. The `Export entire site map...` variants export everything regardless of
   the clicked node.

| Export format | Import it with |
|---|---|
| SoapUI project (`.xml`) | SoapUI 5.10.1 |
| Postman v2.1 (`.json`) | Postman, Newman |
| Postman v1 (`.json`) | SoapUI's bundled Postman importer |

SoapUI's bundled importer reads only the legacy v1 `requests` array. A v2.1
collection will fail there with `JSONObject["requests"] is not a JSONArray`;
use the v2.1 export for Postman/Newman and the v1 export for SoapUI.

If the clicked node cannot be identified, the extension asks for a URL prefix
(for example `https://example.com/api/`) and exports matching requests.

### Import

1. Use the **Site Map Importer** menu in Burp's menu bar.
2. Choose **Import SoapUI project...** or **Import Postman collection...**.
3. Select an exported `.xml` or `.json` file.
4. Choose:
   - **Add without sending**: adds the request to **Target > Site map** with a
     synthetic empty response, a gray highlight, and an annotation saying it
     was imported without being sent.
   - **Send and add**: sends each request through Burp and stores the real
     response in the site map.
   - **Cancel**.

Parsing and sending run on background threads, so a large collection does not
freeze Burp. The summary dialog and
`%TEMP%\burp-soapui-exporter.log` report the added and failed counts plus any
parser warnings.

The Postman importer understands v1 and v2.1 collections, folders, collection
variables, v2.1 request/folder/collection auth (bearer, basic, and API key),
raw and urlencoded bodies, and GraphQL bodies. It does not execute Postman
scripts or tests.

### Postman layout

The v2.1 collection is grouped by origin, then by the first path segment.
Root-path requests sit directly under the origin. Request names include the
method, path, and a short query string, for example
`GET /rest/v1/orders ?select=*`.

The v1 collection is a flat `requests` array, which is the only shape
SoapUI's bundled Postman plugin understands.

## What is preserved

- Scheme, host, port, path, and query parameters
- HTTP method and request body
- Request headers (except transport-generated ones such as `Host`,
  `Content-Length`, `Connection`, `Transfer-Encoding`, `Accept-Encoding`)
- Multiple samples per method
- Multiple origins (one SoapUI REST interface / Postman origin folder each)
- Postman keeps repeated and valueless query parameters exactly as captured
  (`?tag=a&tag=b`, `?flag`)

## Safety and validation

- Imported SoapUI XML is parsed with DTDs, external entities, and external
  schema access disabled, so a project file cannot read local files or make
  network requests through the XML parser.
- Imported methods, header names, URLs, and header values are validated before
  raw HTTP bytes are built. Invalid methods or header names, non-HTTP schemes,
  and control characters in URLs are rejected instead of being sent.
- Importing never sends anything unless **Send and add** is chosen. The
  add-without-sending path stores a synthetic empty `200 OK` response and marks
  the entry as not sent.
- The diagnostics log contains captured URLs and may therefore contain tokens
  or other secrets. Delete it after troubleshooting.

## Known limitations

- SoapUI stores query parameters as a key/value map, so repeated keys
  (`?tag=a&tag=b`) collapse to the last value, and a valueless parameter
  (`?flag`) is dropped. Use the Postman export when those matter.
- Binary request bodies are exported as text; use text/JSON/XML payloads.
- Repeated request headers with the same name are collapsed to the last value;
  the exporter models headers as a name/value map.
- Postman v1 form fields stored in `data` (rather than `rawModeData`) are not
  imported; the extension's own v1 export always uses `rawModeData`.
- Postman adds its own runtime headers (`Postman-Token`, `Cache-Control`,
  `User-Agent`) unless the captured request supplied them.
- SoapUI's bundled Postman importer only reads the legacy v1 format. Use the
  **Postman v1 collection (SoapUI import)** export for SoapUI. Its plugin also
  only copies request bodies for `POST` and silently skips header values that
  contain a colon (for example `Referer: https://...`). The native SoapUI
  project export does not have either limitation.
- Imported requests are sent in file order. Use the add-without-sending option
  if the target is production or the requests are state-changing.
- The site-map tree is read through Burp's internal obfuscated classes. This
  is version-specific; the current build targets Burp 2026.11.3. If a future
  Burp changes those classes, the fallback prefix dialog still works.

## Diagnostics

The extension writes a log to `%TEMP%\burp-soapui-exporter.log` (the exact path
is printed in Extensions > Output). On a failed folder export it contains:

- the Swing tree class and clicked paths
- each node's class, label, and resolved URL
- the number of leaf URLs, exact matches, and prefix matches

On an import it records the parsed request count, the number added/sent, and
each per-request failure. Send that log when reporting a folder that does not
resolve or an import that skips requests.

The log only covers work done inside Burp by this extension. Errors raised
later by SoapUI, Postman, or Newman after you open an exported file are outside
its scope and will not appear there; check that application's own log instead.

## Tests

Run the standalone harnesses without starting Burp:

```powershell
.\test.ps1
```

Add `-DownloadMontoya` if the Montoya jar is not already in `lib\`. The script
builds the jar, generates sample SoapUI/Postman files in `out\`, runs the
importer checks, the resolver reflection test, and the JAR smoke test.

- `test\BuilderTest.java` builds a sample SoapUI project. It was validated
  against SoapUI 5.10.1's `testrunner.bat` and a local echo server: GET and POST
  steps, custom headers, query parameters, nested paths, and JSON/XML bodies
  all transmitted correctly.
- `test\PostmanBuilderTest.java` builds a sample Postman collection. It was
  validated with Newman 6.2.3 against the same echo server: 8 requests, 0
  failures, with duplicate/valueless query parameters, encoded paths, custom
  headers, and JSON/XML bodies transmitted exactly.
- `test\ImportUnitTest.java` runs 67 checks covering URL parsing (IPv6,
  default ports, userinfo, fragments, encoded spaces), UTF-8 content lengths,
  Postman v1/v2 parsing (folders, variables, collection/request auth,
  urlencoded and GraphQL bodies), SoapUI test-step and interface-level parsing,
  escaped/CDATA headers, relative `originalUri` resolution, XXE rejection,
  raw-request injection rejection, and the JSON parser.
- `test\ImportTest.java` round-trips the generated sample projects and
  additional real-world SoapUI projects used during development. The legacy
  Postman v1 output was also loaded through SoapUI 5.10.1's actual bundled
  `readyapi-postman-1.0.1` importer: all 8 requests, headers, query parameters,
  and POST bodies were imported.

## License

Copyright (C) 2026 The Burp Site Map Exporter authors.

This project is licensed under the GNU General Public License v3.0. See
[LICENSE](LICENSE).

## Disclaimer

This project is not affiliated with or endorsed by PortSwigger or SmartBear.
Burp Suite and SoapUI are trademarks of their respective owners.
