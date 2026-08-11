package com.oracle.mcp.loganalytics;

import com.oracle.bmc.ConfigFileReader;
import com.oracle.bmc.Region;
import com.oracle.bmc.auth.AuthenticationDetailsProvider;
import com.oracle.bmc.auth.ConfigFileAuthenticationDetailsProvider;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.loganalytics.LogAnalyticsClient;
import com.oracle.bmc.loganalytics.model.JobMode;
import com.oracle.bmc.loganalytics.model.ExportDetails;
import com.oracle.bmc.loganalytics.model.QueryDetails;
import com.oracle.bmc.loganalytics.model.SubSystemName;
import com.oracle.bmc.loganalytics.model.TimeRange;
import com.oracle.bmc.loganalytics.requests.QueryRequest;
import com.oracle.bmc.loganalytics.requests.ExportQueryResultRequest;
import com.oracle.bmc.loganalytics.responses.ExportQueryResultResponse;
import com.oracle.bmc.loganalytics.responses.QueryResponse;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/** Read-only STDIO MCP server for OCI Log Analytics queries. */
public final class OciLogAnalyticsMcpServer {
    private static final Logger LOG = LoggerFactory.getLogger(OciLogAnalyticsMcpServer.class);
    private static final String SEARCH_SCHEMA = """
            {"type":"object","properties":{
              "query":{"type":"string","minLength":1,"description":"OCI Log Analytics query string."},
              "startTime":{"type":"string","format":"date-time","description":"Inclusive ISO-8601 UTC timestamp."},
              "endTime":{"type":"string","format":"date-time","description":"Exclusive ISO-8601 UTC timestamp."},
              "maxResults":{"type":"integer","minimum":1,"maximum":2001,"description":"Optional result limit, capped by OCI_LOG_MAX_RESULTS (maximum 2,001)."}
            },"required":["query","startTime","endTime"],"additionalProperties":false}
            """;
    private static final String EXPORT_SCHEMA = """
            {"type":"object","properties":{
              "query":{"type":"string","minLength":1,"description":"OCI Log Analytics query string."},
              "startTime":{"type":"string","format":"date-time","description":"Inclusive ISO-8601 UTC timestamp."},
              "endTime":{"type":"string","format":"date-time","description":"Exclusive ISO-8601 UTC timestamp."},
              "format":{"type":"string","enum":["JSON","CSV"],"description":"Export file format. Defaults to JSON."},
              "maxRecords":{"type":"integer","minimum":1,"maximum":1000000,"description":"Maximum records to export. Defaults to 1,000,000."}
            },"required":["query","startTime","endTime"],"additionalProperties":false}
            """;

    private OciLogAnalyticsMcpServer() { }

    public static void main(String[] args) throws InterruptedException {
        Settings settings = Settings.load();
        StdioServerTransportProvider transport = new StdioServerTransportProvider(McpJsonDefaults.getMapper());
        McpSyncServer server = McpServer.sync(transport)
                .serverInfo("oci-log-analytics-mcp", "0.1.0")
                .capabilities(McpSchema.ServerCapabilities.builder().tools(true).build())
                .tools(new McpServerFeatures.SyncToolSpecification(
                        McpSchema.Tool.builder("search_log_analytics", McpJsonDefaults.getMapper(), SEARCH_SCHEMA)
                                .description("Search OCI Log Analytics within a supplied UTC time range. Returns up to 2,001 records.")
                                .build(),
                        (exchange, request) -> search(settings, request.arguments())))
                .build();
        server.addTool(new McpServerFeatures.SyncToolSpecification(
                McpSchema.Tool.builder("export_log_analytics", McpJsonDefaults.getMapper(), EXPORT_SCHEMA)
                        .description("Export OCI Log Analytics query results to a local JSON or CSV file.")
                        .build(),
                (exchange, request) -> export(settings, request.arguments())));
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        LOG.info("OCI Log Analytics MCP server is ready");
        Thread.currentThread().join();
    }

    private static McpSchema.CallToolResult search(Settings settings, Map<String, Object> args) {
        try {
            String query = required(args, "query");
            Instant start = timestamp(args, "startTime");
            Instant end = timestamp(args, "endTime");
            if (!start.isBefore(end)) return error("startTime must be before endTime.");
            int maxResults = resultLimit(args, settings.maxResults);
            try (LogAnalyticsClient client = LogAnalyticsClient.builder().build(provider(settings))) {
                client.setRegion(Region.fromRegionId(settings.region));
                QueryDetails details = QueryDetails.builder()
                        .compartmentId(settings.compartmentOcid).compartmentIdInSubtree(true)
                        .queryString(query).subSystem(SubSystemName.Log).maxTotalCount(maxResults)
                        .timeFilter(TimeRange.builder().timeStart(Date.from(start)).timeEnd(Date.from(end)).timeZone("UTC").build())
                        .queryTimeoutInSeconds(settings.queryTimeoutSeconds).shouldRunAsync(false).asyncMode(JobMode.Foreground)
                        .shouldIncludeTotalCount(true).shouldIncludeColumns(true).shouldIncludeFields(true).shouldUseAcceleration(false)
                        .build();
                QueryResponse response = client.query(QueryRequest.builder().namespaceName(settings.namespace)
                        .queryDetails(details).limit(-1).build());
                String records = response.getQueryAggregation().getItems().stream().map(Objects::toString)
                        .collect(Collectors.joining(System.lineSeparator()));
                String message = "Found " + response.getQueryAggregation().getItems().size() + " record(s)."
                        + (records.isBlank() ? "" : System.lineSeparator() + records);
                return McpSchema.CallToolResult.builder().addTextContent(message).isError(false).build();
            }
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        } catch (Exception e) {
            LOG.error("OCI Log Analytics query failed", e);
            return error("OCI Log Analytics query failed: " + e.getMessage());
        }
    }

    private static McpSchema.CallToolResult export(Settings settings, Map<String, Object> args) {
        try {
            String query = required(args, "query");
            Instant start = timestamp(args, "startTime");
            Instant end = timestamp(args, "endTime");
            if (!start.isBefore(end)) return error("startTime must be before endTime.");
            ExportDetails.OutputFormat format = exportFormat(args);
            int maxRecords = boundedInteger(args.get("maxRecords"), "maxRecords", 1_000_000, 1_000_000);
            Path directory = Paths.get(settings.exportDirectory).toAbsolutePath().normalize();
            Files.createDirectories(directory);
            String extension = format == ExportDetails.OutputFormat.Csv ? "csv" : "json";
            Path output = directory.resolve("oci-log-analytics-" + Instant.now().toEpochMilli() + "." + extension);

            try (LogAnalyticsClient client = LogAnalyticsClient.builder().build(provider(settings))) {
                client.setRegion(Region.fromRegionId(settings.region));
                ExportDetails details = ExportDetails.builder()
                        .compartmentId(settings.compartmentOcid).compartmentIdInSubtree(true)
                        .queryString(query).subSystem(SubSystemName.Log).maxTotalCount(maxRecords)
                        .timeFilter(TimeRange.builder().timeStart(Date.from(start)).timeEnd(Date.from(end)).timeZone("UTC").build())
                        .queryTimeoutInSeconds(settings.queryTimeoutSeconds).shouldIncludeColumns(true)
                        .outputFormat(format).shouldUseAcceleration(false).build();
                ExportQueryResultResponse response = client.exportQueryResult(ExportQueryResultRequest.builder()
                        .namespaceName(settings.namespace).exportDetails(details).build());
                try (var input = response.getInputStream()) {
                    long bytes = Files.copy(input, output);
                    String message = "Export complete." + System.lineSeparator()
                            + "file: " + output + System.lineSeparator()
                            + "format: " + format.getValue() + System.lineSeparator()
                            + "maxRecords requested: " + maxRecords + System.lineSeparator()
                            + "bytes written: " + bytes + System.lineSeparator()
                            + "opc-request-id: " + response.getOpcRequestId();
                    return McpSchema.CallToolResult.builder().addTextContent(message).isError(false).build();
                }
            }
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        } catch (Exception e) {
            LOG.error("OCI Log Analytics export failed", e);
            return error("OCI Log Analytics export failed: " + e.getMessage());
        }
    }

    private static AuthenticationDetailsProvider provider(Settings settings) throws Exception {
        try {
            ConfigFileReader.ConfigFile config = settings.configFile == null
                    ? ConfigFileReader.parseDefault(settings.profile) : ConfigFileReader.parse(settings.configFile, settings.profile);
            return new ConfigFileAuthenticationDetailsProvider(config);
        } catch (Exception configError) {
            if (!settings.hasStaticKeyAuthentication()) throw configError;
            byte[] privateKey = Files.readAllBytes(Paths.get(settings.privateKeyFile));
            return SimpleAuthenticationDetailsProvider.builder().fingerprint(settings.keyFingerprint)
                    .tenantId(settings.tenancyOcid).userId(settings.userOcid)
                    .privateKeySupplier(() -> new ByteArrayInputStream(privateKey))
                    .region(Region.fromRegionId(settings.region)).build();
        }
    }

    private static String required(Map<String, Object> args, String name) {
        Object value = args.get(name);
        if (value == null || value.toString().isBlank()) throw new IllegalArgumentException(name + " is required and cannot be blank.");
        return value.toString().trim();
    }

    private static Instant timestamp(Map<String, Object> args, String name) {
        try { return Instant.parse(required(args, name)); }
        catch (DateTimeParseException e) { throw new IllegalArgumentException(name + " must be an ISO-8601 UTC timestamp, such as 2025-01-20T05:20:29Z."); }
    }

    private static int resultLimit(Map<String, Object> args, int configuredMaximum) {
        Object value = args.get("maxResults");
        if (value == null) return configuredMaximum;
        try {
            int requested = Integer.parseInt(value.toString());
            if (requested < 1) throw new IllegalArgumentException("maxResults must be a positive integer.");
            return Math.min(requested, configuredMaximum);
        } catch (NumberFormatException e) { throw new IllegalArgumentException("maxResults must be a positive integer."); }
    }

    private static ExportDetails.OutputFormat exportFormat(Map<String, Object> args) {
        String value = args.containsKey("format") ? required(args, "format") : "JSON";
        return switch (value.toUpperCase()) {
            case "JSON" -> ExportDetails.OutputFormat.Json;
            case "CSV" -> ExportDetails.OutputFormat.Csv;
            default -> throw new IllegalArgumentException("format must be JSON or CSV.");
        };
    }

    private static int boundedInteger(Object value, String name, int defaultValue, int maximum) {
        if (value == null) return defaultValue;
        try {
            int parsed = Integer.parseInt(value.toString());
            if (parsed > 0 && parsed <= maximum) return parsed;
        } catch (NumberFormatException ignored) { }
        throw new IllegalArgumentException(name + " must be between 1 and " + maximum + ".");
    }

    private static McpSchema.CallToolResult error(String message) {
        return McpSchema.CallToolResult.builder().addTextContent(message).isError(true).build();
    }

    private record Settings(String compartmentOcid, String namespace, String region, String profile, String configFile,
                            String userOcid, String tenancyOcid, String privateKeyFile, String keyFingerprint,
                            String exportDirectory, int maxResults, int queryTimeoutSeconds) {
        static Settings load() {
            Map<String, String> values = values();
            return new Settings(required(values, "OCI_COMPARTMENT_OCID"), required(values, "OCI_LOG_ANALYTICS_NAMESPACE"),
                    get(values, "OCI_REGION", "us-ashburn-1"), get(values, "OCI_CONFIG_PROFILE", "DEFAULT"), optional(values, "OCI_CONFIG_FILE"),
                    optional(values, "OCI_USER_OCID"), optional(values, "OCI_TENANCY_OCID"), optional(values, "OCI_PRIVATE_KEY_FILE"),
                    optional(values, "OCI_KEY_FINGERPRINT"), get(values, "OCI_EXPORT_DIRECTORY", "exports"),
                    positive(values, "OCI_LOG_MAX_RESULTS", 2001),
                    positive(values, "OCI_LOG_QUERY_TIMEOUT_SECONDS", 300));
        }

        private boolean hasStaticKeyAuthentication() {
            return userOcid != null && tenancyOcid != null && privateKeyFile != null && keyFingerprint != null;
        }

        private static Map<String, String> values() {
            Map<String, String> values = new HashMap<>();
            Path file = Paths.get(System.getenv().getOrDefault("MCP_ENV_FILE", ".env"));
            if (Files.isRegularFile(file)) try {
                for (String line : Files.readAllLines(file)) {
                    String entry = line.trim();
                    if (entry.isEmpty() || entry.startsWith("#")) continue;
                    int separator = entry.indexOf('=');
                    if (separator <= 0) throw new IllegalStateException("Invalid .env entry in " + file + ": " + line);
                    String value = entry.substring(separator + 1).trim();
                    if (value.length() >= 2 && ((value.startsWith("\"") && value.endsWith("\"")) || (value.startsWith("'") && value.endsWith("'")))) value = value.substring(1, value.length() - 1);
                    values.put(entry.substring(0, separator).trim(), value);
                }
            } catch (IOException e) { throw new IllegalStateException("Unable to read environment file " + file, e); }
            System.getenv().forEach((key, value) -> { if (value != null && !value.isBlank()) values.put(key, value.trim()); });
            return values;
        }

        private static String required(Map<String, String> values, String name) {
            String value = optional(values, name);
            if (value == null) throw new IllegalStateException("Required configuration value is not set: " + name);
            return value;
        }
        private static String optional(Map<String, String> values, String name) { String value = values.get(name); return value == null || value.isBlank() ? null : value.trim(); }
        private static String get(Map<String, String> values, String name, String fallback) { String value = optional(values, name); return value == null ? fallback : value; }
        private static int positive(Map<String, String> values, String name, int fallback) {
            String value = optional(values, name); if (value == null) return fallback;
            try { int parsed = Integer.parseInt(value); if (parsed > 0 && parsed <= 2001) return parsed; }
            catch (NumberFormatException ignored) { }
            throw new IllegalStateException(name + " must be a positive integer no greater than 2001.");
        }
    }
}
