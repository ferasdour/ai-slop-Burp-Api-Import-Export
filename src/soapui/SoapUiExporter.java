package soapui;

import burp.api.montoya.BurpExtension;
import burp.api.montoya.MontoyaApi;
import burp.api.montoya.core.Annotations;
import burp.api.montoya.core.ByteArray;
import burp.api.montoya.core.HighlightColor;
import burp.api.montoya.http.HttpService;
import burp.api.montoya.http.message.HttpHeader;
import burp.api.montoya.http.message.HttpRequestResponse;
import burp.api.montoya.http.message.requests.HttpRequest;
import burp.api.montoya.http.message.responses.HttpResponse;
import burp.api.montoya.ui.contextmenu.ContextMenuEvent;
import burp.api.montoya.ui.contextmenu.ContextMenuItemsProvider;
import burp.api.montoya.ui.contextmenu.InvocationType;

import javax.swing.JFileChooser;
import javax.swing.JMenu;
import javax.swing.JMenuItem;
import javax.swing.JOptionPane;
import javax.swing.SwingWorker;
import javax.swing.filechooser.FileNameExtensionFilter;
import java.awt.Component;
import java.awt.Cursor;
import java.io.File;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Burp Suite extension: export a site-map directory (or selected requests)
 * as a native SoapUI project or a Postman collection, and import exported
 * projects, Postman collections, and OpenAPI/Swagger JSON definitions back
 * into the Target site map.
 */
public final class SoapUiExporter implements BurpExtension
{
    private enum Format
    {
        SOAPUI("SoapUI project", "-soapui-project", "xml",
                "SoapUI project (*.xml)", "Save SoapUI project"),
        POSTMAN("Postman collection", "-postman-collection", "json",
                "Postman collection (*.json)", "Save Postman collection"),
        POSTMAN_V1("Postman v1 collection", "-postman-v1-collection", "json",
                "Postman v1 collection (*.json)", "Save Postman v1 collection");

        final String label;
        final String fileSuffix;
        final String extension;
        final String filterDescription;
        final String saveDialogTitle;

        Format(String label, String fileSuffix, String extension,
               String filterDescription, String saveDialogTitle)
        {
            this.label = label;
            this.fileSuffix = fileSuffix;
            this.extension = extension;
            this.filterDescription = filterDescription;
            this.saveDialogTitle = saveDialogTitle;
        }
    }

    private enum Source
    {
        SOAPUI("SoapUI project", "xml", "SoapUI project (*.xml)",
                "Import SoapUI project"),
        POSTMAN("Postman collection", "json", "Postman collection (*.json)",
                "Import Postman collection"),
        OPENAPI("OpenAPI/Swagger definition", "json", "OpenAPI/Swagger definition (*.json)",
                "Import OpenAPI/Swagger definition");

        final String label;
        final String extension;
        final String filterDescription;
        final String dialogTitle;

        Source(String label, String extension, String filterDescription, String dialogTitle)
        {
            this.label = label;
            this.extension = extension;
            this.filterDescription = filterDescription;
            this.dialogTitle = dialogTitle;
        }
    }

    private MontoyaApi api;
    private SelectionResolver resolver;
    private final Path logPath;

    public SoapUiExporter()
    {
        logPath = Paths.get(System.getProperty("java.io.tmpdir"), "burp-soapui-exporter.log");
    }

    @Override
    public void initialize(MontoyaApi api)
    {
        this.api = api;
        this.resolver = new SelectionResolver(api);

        api.extension().setName("Site Map Exporter");
        api.userInterface().registerContextMenuItemsProvider(new ContextMenuItemsProvider()
        {
            @Override
            public List<Component> provideMenuItems(ContextMenuEvent event)
            {
                if (!event.isFrom(InvocationType.SITE_MAP_TREE, InvocationType.SITE_MAP_TABLE))
                {
                    return List.of();
                }

                JMenuItem branchSoapUi = new JMenuItem("Export this site-map branch to SoapUI...");
                branchSoapUi.addActionListener(action -> exportSelection(event, Format.SOAPUI));

                JMenuItem branchPostman = new JMenuItem("Export this site-map branch to Postman collection (v2.1)...");
                branchPostman.addActionListener(action -> exportSelection(event, Format.POSTMAN));

                JMenuItem branchPostmanV1 = new JMenuItem(
                        "Export this site-map branch to Postman v1 collection (SoapUI import)...");
                branchPostmanV1.addActionListener(action -> exportSelection(event, Format.POSTMAN_V1));

                JMenuItem allSoapUi = new JMenuItem("Export entire site map to SoapUI...");
                allSoapUi.addActionListener(action -> exportAll(Format.SOAPUI));

                JMenuItem allPostman = new JMenuItem("Export entire site map to Postman collection (v2.1)...");
                allPostman.addActionListener(action -> exportAll(Format.POSTMAN));

                JMenuItem allPostmanV1 = new JMenuItem(
                        "Export entire site map to Postman v1 collection (SoapUI import)...");
                allPostmanV1.addActionListener(action -> exportAll(Format.POSTMAN_V1));

                return List.of(branchSoapUi, branchPostman, branchPostmanV1,
                        allSoapUi, allPostman, allPostmanV1);
            }
        });

        api.logging().logToOutput("Site Map Exporter loaded (SoapUI/Postman export, "
                + "SoapUI/Postman/OpenAPI import). Diagnostics log: " + logPath);

        try
        {
            JMenu importMenu = new JMenu("Site Map Importer");
            JMenuItem importSoapUi = new JMenuItem("Import SoapUI project...");
            importSoapUi.addActionListener(action -> importFile(Source.SOAPUI));
            JMenuItem importPostman = new JMenuItem("Import Postman collection...");
            importPostman.addActionListener(action -> importFile(Source.POSTMAN));
            JMenuItem importOpenApi = new JMenuItem("Import OpenAPI/Swagger definition...");
            importOpenApi.addActionListener(action -> importFile(Source.OPENAPI));
            importMenu.add(importSoapUi);
            importMenu.add(importPostman);
            importMenu.add(importOpenApi);
            api.userInterface().menuBar().registerMenu(importMenu);
        }
        catch (Throwable t)
        {
            log("Could not register the import menu: " + stackTrace(t));
            api.logging().logToError("Could not register the Site Map Importer menu: " + t);
        }

        log("Extension loaded");
    }

    // ------------------------------------------------------------------
    // Actions
    // ------------------------------------------------------------------

    private void exportSelection(ContextMenuEvent event, Format format)
    {
        try
        {
            long started = System.currentTimeMillis();
            SelectionResolver.Resolution resolution = resolver.resolve(event);
            log(resolution.diagnostics);

            List<HttpRequestResponse> items = resolution.items;
            if (items.isEmpty())
            {
                items = fallbackSelection(resolution, format);
                if (items == null)
                {
                    return;
                }
            }

            log("Selected " + items.size() + " request(s) in " + (System.currentTimeMillis() - started) + " ms");
            save(items, suggestedProjectName(resolution), format);
        }
        catch (Throwable t)
        {
            log("ERROR during selection: " + stackTrace(t));
            showError(format.label + " export failed:\n" + t);
        }
    }

    private void exportAll(Format format)
    {
        try
        {
            List<HttpRequestResponse> items = resolver.allSiteMapItems();
            if (items.isEmpty())
            {
                showError("The site map is empty.");
                return;
            }

            int choice = JOptionPane.showConfirmDialog(
                    frame(),
                    "Export all " + items.size() + " site-map requests to a "
                            + format.label + "?",
                    format.label + " export",
                    JOptionPane.OK_CANCEL_OPTION,
                    JOptionPane.QUESTION_MESSAGE);
            if (choice != JOptionPane.OK_OPTION)
            {
                return;
            }

            save(items, "Burp Site Map Export", format);
        }
        catch (Throwable t)
        {
            log("ERROR during full export: " + stackTrace(t));
            showError(format.label + " export failed:\n" + t);
        }
    }

    // ------------------------------------------------------------------
    // Importing
    // ------------------------------------------------------------------

    private void importFile(Source source)
    {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle(source.dialogTitle);
        chooser.setFileFilter(new FileNameExtensionFilter(source.filterDescription, source.extension));
        if (chooser.showOpenDialog(frame()) != JFileChooser.APPROVE_OPTION)
        {
            return;
        }

        File file = chooser.getSelectedFile();
        Component cursorTarget = frame();
        setWaitCursor(cursorTarget, true);

        // Parsing a large DOM or JSON file can take a while; keep it off the
        // Swing event thread so Burp stays responsive.
        SwingWorker<ParseOutcome, Void> worker = new SwingWorker<>()
        {
            @Override
            protected ParseOutcome doInBackground()
            {
                Source effectiveSource = source;
                try
                {
                    String content = Files.readString(file.toPath(), StandardCharsets.UTF_8);
                    if (source == Source.OPENAPI || OpenApiImporter.looksLikeOpenApi(content))
                    {
                        effectiveSource = Source.OPENAPI;
                        OpenApiImporter.Result result = OpenApiImporter.parse(content);
                        return new ParseOutcome(result.requests(), result.warnings(), null,
                                effectiveSource);
                    }
                    if (source == Source.SOAPUI)
                    {
                        SoapUiProjectImporter.Result result =
                                SoapUiProjectImporter.parse(content);
                        return new ParseOutcome(result.requests(), result.warnings(), null,
                                effectiveSource);
                    }

                    PostmanCollectionImporter.Result result =
                            PostmanCollectionImporter.parse(content);
                    return new ParseOutcome(result.requests(), result.warnings(), null,
                            effectiveSource);
                }
                catch (Throwable t)
                {
                    return new ParseOutcome(List.of(), List.of(), t, effectiveSource);
                }
            }

            @Override
            protected void done()
            {
                setWaitCursor(cursorTarget, false);

                ParseOutcome outcome;
                try
                {
                    outcome = get();
                }
                catch (Throwable t)
                {
                    log("ERROR parsing " + source.label + " " + file + ": " + stackTrace(t));
                    showError("Could not read the " + source.label + ":\n" + t);
                    return;
                }

                if (outcome.error != null)
                {
                    log("ERROR parsing " + outcome.source.label + " " + file + ": "
                            + stackTrace(outcome.error));
                    showError("Could not read the " + outcome.source.label + ":\n"
                            + outcome.error);
                    return;
                }

                if (outcome.requests.isEmpty())
                {
                    showError("No requests could be imported from:\n" + file
                            + warningSuffix(outcome.warnings));
                    return;
                }

                String message = "Parsed " + outcome.requests.size() + " request(s) from:\n"
                        + file + warningSuffix(outcome.warnings)
                        + "\n\nAdd them to the Target site map without sending, or send each request now?";
                Object[] options = {"Add without sending", "Send and add", "Cancel"};
                int choice = JOptionPane.showOptionDialog(
                        frame(),
                        message,
                        outcome.source.dialogTitle,
                        JOptionPane.DEFAULT_OPTION,
                        JOptionPane.QUESTION_MESSAGE,
                        null,
                        options,
                        options[0]);
                if (choice != 0 && choice != 1)
                {
                    return;
                }

                importRequests(outcome.requests, outcome.warnings, choice == 1,
                        outcome.source, file);
            }
        };
        worker.execute();
    }

    private static final class ParseOutcome
    {
        final List<ImportedRequest> requests;
        final List<String> warnings;
        final Throwable error;
        final Source source;

        ParseOutcome(List<ImportedRequest> requests, List<String> warnings,
                     Throwable error, Source source)
        {
            this.requests = requests;
            this.warnings = warnings;
            this.error = error;
            this.source = source;
        }
    }

    private void importRequests(List<ImportedRequest> requests, List<String> warnings,
                                boolean send, Source source, File file)
    {
        String note = "Imported from " + source.label + ": " + file.getName();
        long started = System.currentTimeMillis();
        Component cursorTarget = frame();
        setWaitCursor(cursorTarget, true);

        SwingWorker<ImportOutcome, Void> worker = new SwingWorker<>()
        {
            @Override
            protected ImportOutcome doInBackground()
            {
                ImportOutcome outcome = new ImportOutcome();
                for (ImportedRequest imported : requests)
                {
                    try
                    {
                        RawHttpRequest raw = RawHttpRequest.from(imported);
                        HttpService service = HttpService.httpService(raw.host, raw.port, raw.secure);
                        HttpRequest request = HttpRequest.httpRequest(
                                service, ByteArray.byteArray(raw.toByteArray()));

                        HttpRequestResponse requestResponse;
                        if (send)
                        {
                            requestResponse = api.http().sendRequest(request);
                            if (requestResponse == null)
                            {
                                throw new IllegalStateException("Burp returned no response");
                            }
                            requestResponse = requestResponse.withAnnotations(
                                    Annotations.annotations(note));
                        }
                        else
                        {
                            requestResponse = HttpRequestResponse.httpRequestResponse(
                                    request,
                                    syntheticResponse(),
                                    Annotations.annotations(
                                            note + " (not sent; synthetic empty response)",
                                            HighlightColor.GRAY));
                        }

                        api.siteMap().add(requestResponse);
                        outcome.added++;
                    }
                    catch (Throwable t)
                    {
                        outcome.failed++;
                        String detail = imported.name + " [" + imported.method + " "
                                + imported.url + "]: " + t;
                        outcome.errors.add(detail);
                        log("Import failed: " + detail);
                    }
                }
                return outcome;
            }

            @Override
            protected void done()
            {
                setWaitCursor(cursorTarget, false);

                ImportOutcome outcome;
                try
                {
                    outcome = get();
                }
                catch (Throwable t)
                {
                    log("ERROR during import: " + stackTrace(t));
                    showError(source.label + " import failed:\n" + t);
                    return;
                }

                log("Imported " + outcome.added + " of " + requests.size() + " request(s) from "
                        + source.label + " " + file + " in "
                        + (System.currentTimeMillis() - started)
                        + " ms (send=" + send + ", failed=" + outcome.failed + ")");
                if (!warnings.isEmpty())
                {
                    log("Import warnings: " + String.join(" | ", warnings));
                }

                StringBuilder summary = new StringBuilder();
                summary.append("Imported ").append(outcome.added).append(" of ")
                        .append(requests.size()).append(" request(s) ")
                        .append(send ? "and sent them" : "without sending")
                        .append(".\n\nTarget > Site map now contains the imported requests.");
                if (outcome.failed > 0)
                {
                    summary.append("\n\nFailed: ").append(outcome.failed);
                    for (int i = 0; i < Math.min(outcome.errors.size(), 8); i++)
                    {
                        summary.append("\n- ").append(outcome.errors.get(i));
                    }
                    if (outcome.errors.size() > 8)
                    {
                        summary.append("\n- ... and ").append(outcome.errors.size() - 8)
                                .append(" more (see ").append(logPath).append(')');
                    }
                }

                JOptionPane.showMessageDialog(
                        frame(),
                        summary.toString(),
                        source.dialogTitle,
                        outcome.failed == 0
                                ? JOptionPane.INFORMATION_MESSAGE
                                : JOptionPane.WARNING_MESSAGE);
            }
        };
        worker.execute();
    }

    private static void setWaitCursor(Component component, boolean wait)
    {
        if (component == null)
        {
            return;
        }
        try
        {
            component.setCursor(Cursor.getPredefinedCursor(
                    wait ? Cursor.WAIT_CURSOR : Cursor.DEFAULT_CURSOR));
        }
        catch (Throwable ignored)
        {
            // Cursor changes are cosmetic.
        }
    }

    private static final class ImportOutcome
    {
        int added;
        int failed;
        final List<String> errors = new ArrayList<>();
    }

    private static HttpResponse syntheticResponse()
    {
        return HttpResponse.httpResponse(
                "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 0\r\n\r\n");
    }

    private static String warningSuffix(List<String> warnings)
    {
        if (warnings == null || warnings.isEmpty())
        {
            return "";
        }

        StringBuilder suffix = new StringBuilder("\n\nWarnings:");
        int shown = Math.min(warnings.size(), 5);
        for (int i = 0; i < shown; i++)
        {
            suffix.append("\n- ").append(warnings.get(i));
        }
        if (warnings.size() > shown)
        {
            suffix.append("\n- ... and ").append(warnings.size() - shown).append(" more");
        }
        return suffix.toString();
    }

    // ------------------------------------------------------------------
    // Selection fallback
    // ------------------------------------------------------------------

    /**
     * If the folder could not be identified automatically, ask for a URL
     * prefix (or offer the entire site map).
     */
    private List<HttpRequestResponse> fallbackSelection(SelectionResolver.Resolution resolution, Format format)
    {
        String message = "Could not determine the selected site-map folder automatically.\n\n"
                + "Enter a URL prefix to export (for example https://example.com/api/).\n"
                + "Leave blank to export the entire site map.\n\n"
                + "Diagnostics were written to:\n" + logPath;

        Object input = JOptionPane.showInputDialog(
                frame(),
                message,
                format.label + " export",
                JOptionPane.QUESTION_MESSAGE,
                null,
                null,
                resolver.guessPrefix());

        if (input == null)
        {
            return null;
        }

        String prefix = input.toString().trim();
        if (prefix.isEmpty())
        {
            List<HttpRequestResponse> all = resolver.allSiteMapItems();
            if (all.isEmpty())
            {
                showError("The site map is empty.");
                return null;
            }
            int choice = JOptionPane.showConfirmDialog(
                    frame(),
                    "Export all " + all.size() + " site-map requests?",
                    format.label + " export",
                    JOptionPane.OK_CANCEL_OPTION,
                    JOptionPane.QUESTION_MESSAGE);
            return choice == JOptionPane.OK_OPTION ? all : null;
        }

        List<HttpRequestResponse> items = resolver.byPrefix(prefix);
        if (items.isEmpty())
        {
            showError("No site-map requests match:\n" + prefix);
            return null;
        }
        return items;
    }

    // ------------------------------------------------------------------
    // Saving
    // ------------------------------------------------------------------

    private void save(List<HttpRequestResponse> items, String suggestedName, Format format)
    {
        List<Sample> samples = new ArrayList<>();
        for (HttpRequestResponse item : items)
        {
            Sample sample = toSample(item);
            if (sample != null)
            {
                samples.add(sample);
            }
        }

        if (samples.isEmpty())
        {
            showError("No usable HTTP requests were found.");
            return;
        }

        samples.sort(Comparator
                .comparing((Sample sample) -> sample.origin)
                .thenComparing(sample -> sample.path)
                .thenComparing(sample -> sample.method)
                .thenComparing(sample -> sample.url));

        String content;
        try
        {
            content = switch (format)
            {
                case SOAPUI -> new SoapUiProjectBuilder().build(suggestedName, samples);
                case POSTMAN -> new PostmanCollectionBuilder().build(suggestedName, samples);
                case POSTMAN_V1 -> new PostmanV1CollectionBuilder().build(suggestedName, samples);
            };
        }
        catch (Throwable t)
        {
            log("ERROR building " + format.label + ": " + stackTrace(t));
            showError("Could not build the " + format.label + ":\n" + t);
            return;
        }

        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle(format.saveDialogTitle);
        chooser.setFileFilter(new FileNameExtensionFilter(format.filterDescription, format.extension));
        chooser.setSelectedFile(new File(
                safeFileName(suggestedName) + format.fileSuffix + "." + format.extension));
        if (chooser.showSaveDialog(frame()) != JFileChooser.APPROVE_OPTION)
        {
            return;
        }

        File file = chooser.getSelectedFile();
        if (!file.getName().toLowerCase(Locale.ROOT).endsWith("." + format.extension))
        {
            file = new File(file.getParentFile(), file.getName() + "." + format.extension);
        }

        if (file.exists())
        {
            int overwrite = JOptionPane.showConfirmDialog(
                    frame(),
                    "The file already exists:\n" + file + "\n\nOverwrite it?",
                    format.label + " export",
                    JOptionPane.YES_NO_OPTION,
                    JOptionPane.WARNING_MESSAGE);
            if (overwrite != JOptionPane.YES_OPTION)
            {
                return;
            }
        }

        try
        {
            Files.writeString(file.toPath(), content, StandardCharsets.UTF_8);
            log("Saved " + samples.size() + " request(s) to " + file);
            api.logging().logToOutput(format.label + " export: saved "
                    + samples.size() + " request(s) to " + file);
            JOptionPane.showMessageDialog(
                    frame(),
                    "Saved " + samples.size() + " request(s) to:\n" + file,
                    format.label + " export",
                    JOptionPane.INFORMATION_MESSAGE);
        }
        catch (Throwable t)
        {
            log("ERROR writing file: " + stackTrace(t));
            showError("Could not write the " + format.label + ":\n" + t);
        }
    }

    private Sample toSample(HttpRequestResponse item)
    {
        try
        {
            HttpRequest request = item.request();
            if (request == null)
            {
                return null;
            }

            HttpService service = request.httpService();
            String origin;
            if (service != null && service.host() != null && !service.host().isBlank())
            {
                String scheme = service.secure() ? "https" : "http";
                String host = service.host();
                if (host.indexOf(':') >= 0 && !host.startsWith("["))
                {
                    host = "[" + host + "]";
                }
                int port = service.port();
                boolean defaultPort = ("https".equals(scheme) && (port == 443 || port == -1))
                        || ("http".equals(scheme) && (port == 80 || port == -1));
                origin = scheme + "://" + host + (defaultPort ? "" : ":" + port);
            }
            else
            {
                origin = originOf(request.url());
            }

            String path = request.pathWithoutQuery();
            if (path == null || path.isEmpty())
            {
                path = "/";
            }
            if (!path.startsWith("/"))
            {
                path = "/" + path;
            }

            String query = request.query();
            if (query == null)
            {
                query = "";
            }
            if (query.startsWith("?"))
            {
                query = query.substring(1);
            }

            String body = "";
            try
            {
                body = request.bodyToString();
            }
            catch (Throwable ignored)
            {
                try
                {
                    body = request.body().toString();
                }
                catch (Throwable ignoredAgain)
                {
                    body = "";
                }
            }

            Map<String, String> headers = new LinkedHashMap<>();
            for (HttpHeader header : request.headers())
            {
                if (header == null || header.name() == null || header.name().isEmpty())
                {
                    continue;
                }
                String value = header.value() == null ? "" : header.value();
                value = value.replace('\r', ' ').replace('\n', ' ');
                headers.put(header.name(), value);
            }

            return new Sample(origin, request.method(), path, query, body, headers, request.url());
        }
        catch (Throwable t)
        {
            log("Skipping request: " + t);
            return null;
        }
    }

    // ------------------------------------------------------------------
    // UI helpers
    // ------------------------------------------------------------------

    private Component frame()
    {
        try
        {
            return api.userInterface().swingUtils().suiteFrame();
        }
        catch (Throwable ignored)
        {
            return null;
        }
    }

    private void showError(String message)
    {
        log(message);
        try
        {
            JOptionPane.showMessageDialog(frame(), message, "Site Map Exporter", JOptionPane.ERROR_MESSAGE);
        }
        catch (Throwable t)
        {
            try
            {
                api.logging().logToError(message);
            }
            catch (Throwable ignored)
            {
                // Nothing else we can do.
            }
        }
    }

    private void log(String message)
    {
        String line = "[" + LocalDateTime.now() + "] " + message + System.lineSeparator();
        try
        {
            Files.writeString(logPath, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
        catch (Throwable ignored)
        {
            // Diagnostics must never break an export.
        }
    }

    private static String stackTrace(Throwable throwable)
    {
        StringWriter writer = new StringWriter();
        throwable.printStackTrace(new PrintWriter(writer));
        return writer.toString();
    }

    // ------------------------------------------------------------------
    // Naming
    // ------------------------------------------------------------------

    private static String suggestedProjectName(SelectionResolver.Resolution resolution)
    {
        if (resolution.prefixes.size() == 1)
        {
            String prefix = resolution.prefixes.get(0);
            try
            {
                URI uri = URI.create(prefix);
                String host = uri.getHost();
                String path = uri.getPath();
                if (host != null)
                {
                    String name = host + (path == null || path.isEmpty() || "/".equals(path) ? "" : path);
                    return "Burp Export - " + name;
                }
            }
            catch (Throwable ignored)
            {
                // Use the raw prefix below.
            }
            return "Burp Export - " + prefix;
        }
        return "Burp Site Map Export";
    }

    private static String safeFileName(String value)
    {
        String name = value == null ? "" : value.trim();
        name = name.replaceAll("[\\\\/:*?\"<>|\\s]+", "-");
        name = name.replaceAll("-+", "-");
        while (name.startsWith("-"))
        {
            name = name.substring(1);
        }
        while (name.endsWith("-") || name.endsWith("."))
        {
            name = name.substring(0, name.length() - 1);
        }
        if (name.length() > 80)
        {
            name = name.substring(0, 80);
        }
        return name.isEmpty() ? "burp-export" : name;
    }

    private static String originOf(String url)
    {
        try
        {
            URI uri = URI.create(url);
            String scheme = uri.getScheme();
            String authority = uri.getRawAuthority();
            if (scheme == null || authority == null)
            {
                return url;
            }
            return scheme + "://" + authority;
        }
        catch (Throwable ignored)
        {
            return url;
        }
    }
}
