# Burp Site Map Exporter (SoapUI + Postman + OpenAPI import)

A Burp Suite extension that exports a site-map directory (or a multi-selection)
as either:

- a native **SoapUI project** that opens in SoapUI 5.10.1 and contains a
  runnable test suite,
- a **Postman Collection v2.1** that imports into Postman and runs with Newman,
  or
- a legacy **Postman Collection v1** that SoapUI's bundled Postman importer can
  read.

It also imports exported SoapUI projects, Postman collections, and
OpenAPI/Swagger JSON definitions back into Burp's Target site map, either
without sending them or by sending each request and storing the real response.

All exports preserve the captured HTTP method, URL, headers, query string, and
request body.

## Why this exists

Burp's site map is a tree of hosts, directories, and requests. The Montoya API
only exposes selected requests, so right-clicking a directory normally gives
you nothing to export. This extension reads the clicked Swing tree node,
collects every request leaf beneath it, and builds the target project directly
(no intermediate conversion step).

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
2. Choose **Import SoapUI project...**, **Import Postman collection...**, or
   **Import OpenAPI/Swagger definition...**.
3. Select an exported `.xml` or `.json` file. An OpenAPI/Swagger JSON file is
   also detected automatically when opened through **Import Postman
   collection...**.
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

### OpenAPI / Swagger import

**Import OpenAPI/Swagger definition...** reads JSON definitions in OpenAPI 3.0,
OpenAPI 3.1, or Swagger 2.0 format and turns each operation under `paths` into
a request in the site map.

- **Servers**: uses the first `servers` entry (or Swagger `host`, `basePath`,
  and `schemes`), substituting server variables with their `default` or first
  `enum` value. Operation-level and path-level `servers` override the root.
  If no server is defined or a server URL is relative, requests use the
  placeholder host `http://localhost`; a server variable without a default is
  replaced with `value`. Each fallback adds a warning.
- **Parameters**: path, query, header, and cookie parameters are merged from
  the path item and operation. Values come from `example`, `examples`,
  `default`, `enum`, `const`, or schema formats. Path parameters are
  substituted and URL-encoded; missing values become `value`. OpenAPI query
  styles (`form`, `spaceDelimited`, `pipeDelimited`, `deepObject`, `explode`)
  and Swagger 2.0 `collectionFormat` are supported.
- **Request bodies**: prefers a JSON media type, then
  `application/x-www-form-urlencoded`, `multipart/form-data`, and `text/plain`,
  falling back to the first declared media type. JSON bodies are generated
  from the schema or a media-type `example`/`examples` value; form and
  multipart bodies are encoded from object schemas. Swagger 2.0 `body` and
  `formData` parameters are supported. Declared bodies on `GET`/`DELETE` are
  kept as written in the definition.
- **Schema samples**: local `$ref` resolution (cycles are cut off safely),
  `example`, `examples`, `default`, `enum`, `const`, `allOf` merging,
  `oneOf`/`anyOf` (first alternative with properties, merged with common
  properties), OpenAPI 3.1 type arrays such as `["string", "null"]`, arrays,
  nested objects, `readOnly` properties skipped in requests, numeric bounds,
  and common string formats (`date`, `date-time`, `uuid`, `email`, `uri`, and
  others).
- **Security**: global or operation-level `security` requirements add
  placeholder credentials for `apiKey` (header, query, or cookie), HTTP
  `bearer`/`basic`, Swagger 2.0 `basic`, and OAuth2/OpenID Connect (as a
  bearer token). Placeholders include `YOUR_X_API_KEY`, `Bearer YOUR_TOKEN`,
  and `Basic` with base64-encoded `YOUR_USERNAME:YOUR_PASSWORD`. OAuth flows
  are not executed; replace the placeholders before sending.
- **Names and warnings**: requests are named after `operationId` (or
  `METHOD /path`). Warnings report placeholder authentication, composition
  choices, ignored external `$ref`s, missing servers or path values, and
  unsupported body types.

OpenAPI import is JSON-only. Convert YAML definitions to JSON first (for
example with `npx @redocly/cli bundle openapi.yaml -o openapi.json` or any
YAML-to-JSON converter). External `$ref` files are not fetched, `webhooks` and
callbacks are not imported, and only the first server and the first
`oneOf`/`anyOf` alternative are used to keep the generated requests valid
examples.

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
- OpenAPI/Swagger import never fetches external `$ref` targets or
  `externalValue` examples; only local references inside the definition file
  are resolved.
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
- OpenAPI import reads JSON only, resolves local `#/...` references only, and
  generates one sample request per operation. It uses the first declared
  server and the first `oneOf`/`anyOf` alternative, does not execute OAuth
  flows, and ignores `webhooks` and callbacks. Generated bodies, path values,
  and placeholder credentials are examples; review them before sending.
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
- `test\ImportUnitTest.java` runs 127 checks covering URL parsing (IPv6,
  default ports, userinfo, fragments, encoded spaces), UTF-8 content lengths,
  Postman v1/v2 parsing (folders, variables, collection/request auth,
  urlencoded and GraphQL bodies), OpenAPI 3.0/3.1 and Swagger 2.0 import
  (servers and variables, parameters, JSON/form/multipart bodies, schema
  composition and `$ref` cycles, security placeholders, and error handling),
  SoapUI test-step and interface-level parsing, escaped/CDATA headers,
  relative `originalUri` resolution, XXE rejection, raw-request injection
  rejection, and the JSON parser.
- `test\ImportTest.java` round-trips the generated sample projects and
  additional real-world SoapUI projects used during development, and detects
  OpenAPI/Swagger JSON definitions by content. The OpenAPI importer was also
  checked against a 156-operation OpenAPI 3.1 definition (99 paths, `$ref`,
  `allOf`/`oneOf`, and API-key security): all 156 operations produced valid
  requests. The legacy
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
