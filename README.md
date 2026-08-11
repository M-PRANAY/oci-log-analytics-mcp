# OCI Log Analytics MCP

A small, read-only [Model Context Protocol (MCP)](https://modelcontextprotocol.io/) server for querying OCI Log Analytics from any STDIO-compatible MCP client. It is packaged as a single Java JAR, so sharing it is as simple as pushing this directory to GitHub.

> [!IMPORTANT]
> This is an independent, community-maintained project. It is **not** an official Oracle MCP server and is not endorsed, supported, or maintained by Oracle.

## Tools

The server never changes OCI data. It provides two read-only Log Analytics operations.

### `search_log_analytics`

Runs a synchronous OCI Log Analytics search and returns the matching records directly to the MCP client. OCI supports a maximum of 2,001 records for this method; use export for larger result sets.

| Argument | Required | Description |
| --- | --- | --- |
| `query` | Yes | OCI Log Analytics query string |
| `startTime` | Yes | Inclusive ISO-8601 UTC timestamp, e.g. `2025-01-20T05:20:29Z` |
| `endTime` | Yes | Exclusive ISO-8601 UTC timestamp |
| `maxResults` | No | Result limit, capped by `OCI_LOG_MAX_RESULTS` (maximum 2,001) |

### `export_log_analytics`

Streams an OCI Log Analytics export into a local file and returns its absolute path, file size, and OCI request ID. This is intended for large result sets that exceed the search method’s synchronous ceiling. It writes to `OCI_EXPORT_DIRECTORY`, which defaults to the Git-ignored `exports` directory.

| Argument | Required | Description |
| --- | --- | --- |
| `query` | Yes | OCI Log Analytics query string |
| `startTime` | Yes | Inclusive ISO-8601 UTC timestamp |
| `endTime` | Yes | Exclusive ISO-8601 UTC timestamp |
| `format` | No | `JSON` (default) or `CSV` |
| `maxRecords` | No | Number of records to export; defaults to and is capped at 1,000,000 |

## Prerequisites

- Java 21+
- Maven 3.9+
- OCI credentials with permission to query Log Analytics in the target compartment
- The OCI Log Analytics namespace and compartment OCID

## Install from GitHub

```powershell
git clone https://github.com/M-PRANAY/oci-log-analytics-mcp.git
cd oci-log-analytics-mcp
Copy-Item .env.example .env
# Edit .env with your OCI values, then:
mvn package
```

The executable is `target/oci-log-analytics-mcp-0.1.0.jar`.

### OCI configuration

Using your normal OCI config file is recommended. Set `OCI_CONFIG_FILE` and `OCI_CONFIG_PROFILE` in `.env`, then supply `OCI_COMPARTMENT_OCID`, `OCI_LOG_ANALYTICS_NAMESPACE`, and `OCI_REGION`.

Alternatively, uncomment the static-key values in `.env`. The `.env` file is intentionally ignored by Git. Environment variables override `.env`, which works well for CI or secret managers.

## Connect an MCP client

Copy [`.codex/config.toml.example`](.codex/config.toml.example) to your Codex configuration, replace `C:\absolute\path\to` with the directory where you cloned this repository, and restart Codex.

The resulting MCP entry is:

```toml
[mcp_servers.oci_log_analytics]
command = "java"
args = ["-jar", "C:\\absolute\\path\\to\\oci-log-analytics-mcp\\target\\oci-log-analytics-mcp-0.1.0.jar"]
cwd = "C:\\absolute\\path\\to\\oci-log-analytics-mcp"

[mcp_servers.oci_log_analytics.env]
MCP_ENV_FILE = "C:\\absolute\\path\\to\\oci-log-analytics-mcp\\.env"
```

For another STDIO MCP client, use the same `java -jar ...` command and set `MCP_ENV_FILE` to the absolute path of its `.env` file.

## Example prompt

> Query Log Analytics for errors in the last hour. Use `startTime` and `endTime` in UTC, and limit the result to 100 records.

Your client will select `search_log_analytics` for a small, interactive result set, or `export_log_analytics` when it needs a local JSON or CSV export.

## Develop and verify

```powershell
mvn package
java -jar target/oci-log-analytics-mcp-0.1.0.jar
```

The second command starts an MCP STDIO server; it will wait for a client connection. Logs go to stderr so stdout remains valid MCP JSON-RPC.

## Sharing safely

Before sharing or publishing the repository, confirm that `.env` has not been added. The included `.gitignore` excludes credentials, IDE files, and build output. This repository is released under the [MIT License](LICENSE).
