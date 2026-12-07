# SCIM Sandbox - Validator

This repository contains the standalone SCIM 2.0 compliance suite for the SCIM
Sandbox project. It is packaged as a Maven library and can run either against
an existing SCIM endpoint or against a disposable local target bootstrapped
with Testcontainers.

## What Is In This Repo

- `src/main/groovy/de/palsoftware/scim/validator/ScimValidatorSuite.groovy`
  selects the generated `Rfc*Spec` classes in the specs package.
- `src/main/groovy/de/palsoftware/scim/validator/base` contains shared request
  setup, configuration loading, capture, and the `ScimBootstrapProvider` SPI.
- `src/main/groovy/de/palsoftware/scim/validator/specs` contains the compliance
  specs themselves.
- `src/main/resources/validator-application.yml` defines the default settings
  and environment-variable bindings.
- `src/test/groovy/de/palsoftware/scim/validator/ScimValidatorSuiteRunner.groovy`
  is a thin delegation class that lets Surefire invoke the suite via `mvn test`.
- `src/test/groovy/de/palsoftware/scim/validator/base/TestcontainersBootstrapProvider.groovy`
  implements `ScimBootstrapProvider` by starting disposable containers.
- `src/test/groovy/de/palsoftware/scim/validator/base/ScimValidatorEnvironment.groovy`
  manages the Testcontainers lifecycle (PostgreSQL, init, API).

## Coverage

One spec class per RFC and area (`Rfc7643*`, `Rfc7644*`, `Rfc9865*`, `Rfc9967*`),
one feature per catalogued requirement. See `docs/SCIM_SPEC_COVERAGE.md` and
`docs/TEST_SPEC_MAP.md` (generated) for the current status.

> **Note on "Implemented" vs. Runtime Execution:** In the generated matrices,
> `Implemented` means a non-skeleton Spock feature exists (not `@Ignore`'d).
> Features gated by `@RequiresCapability`, optional schema/feature probes, or
> safety guards (such as remote `tooMany` bulk user creation or optional
> server-root queries) may abort cleanly at runtime via `TestAbortedException`.

To regenerate the traceability docs after adding or editing specs or catalogs:

```bash
mvn test -Dtest=SpecTraceabilitySpec -Dscim.spec.regenerate=true
```

## Using as a Library Dependency

All compliance specs, runtime helpers, and `spec/*.yaml` catalogs are packaged in
the main JAR (along with a `-sources.jar` classifier). Artifacts are published to
GitHub Packages, so configure the repository and credentials (`read:packages`
scope in `~/.m2/settings.xml` for server id `github`):

```xml
<repositories>
    <repository>
        <id>github</id>
        <url>https://maven.pkg.github.com/scimsandbox/scim-validator</url>
    </repository>
</repositories>
```

Add the dependency (use `<scope>test</scope>` for test-only consumers, or omit
`<scope>` for embedded runners such as `scim-validator-ui-spring`):

```xml
<dependency>
    <groupId>de.pal-software.scim</groupId>
    <artifactId>scim-validator</artifactId>
    <version>x.y.z</version> <!-- replace with latest release version -->
    <scope>test</scope>
</dependency>
```

The JUnit Platform engines are declared as `runtime` scope and will be pulled
in transitively. Provide your own `ScimBootstrapProvider` implementation (via
`java.util.ServiceLoader`, returning either `ScimRuntimeConfiguration.forBaseUrl(baseUrl, authToken)`
or `new ScimRuntimeConfiguration(apiUrl, workspaceId, authToken)`, with optional
`close()` cleanup) to supply the target URL and auth token, then invoke the
suite with any JUnit Platform-compatible runner. `ScimBaseSpec` retains
bootstrapped `ScimBootstrapProvider` instances and invokes `close()`
automatically via a JVM shutdown hook.

## Running the Suite

Run the suite from the repository root:

```bash
mvn test
```

### Mode 1 — Testcontainers (default)

When no explicit target is configured, the suite automatically starts disposable
containers (PostgreSQL, flyway init, SCIM API), seeds a workspace and a bearer
token, and runs the full spec set against them. This is the zero-config path:

The container images used are configurable (see [Configuration](#configuration)).

### Mode 2 — Existing SCIM server

> **Warning — Destructive Test Traffic & Best-Effort Cleanup:** The compliance
> suite actively creates, updates, patches, bulk-mutates, and deletes Users and
> Groups on the target server. Cleanup is **best-effort** and may leave test
> records behind if a run is aborted or if the target behaves non-compliantly.
> **Never** point Mode 2 at a production tenant or a tenant containing real user
> data; use a dedicated sandbox/staging workspace and review
> [SECURITY.md](./SECURITY.md) before running against external targets.
>
> **Rate Limits (`429`):** A full suite run issues hundreds of requests. Idempotent
> requests (`GET`, `HEAD`, `OPTIONS`, `PUT`, `DELETE`) automatically retry HTTP
> `429` responses honoring `Retry-After` up to configurable bounds
> (`SCIM_HTTP_RETRY_429_MAX_RETRIES` / `SCIM_HTTP_RETRY_429_MAX_WAIT_SECONDS`),
> while non-idempotent `POST`/`PATCH` requests are never blindly retried. Ensure
> the target workspace has adequate rate-limit headroom for a full run.

Supply the SCIM base URL and a valid bearer token to run the specs against an
already-running server. No containers are started.

Using environment variables:

```bash
export SCIM_BASE_URL=http://localhost:8080/ws/<workspace-uuid>/scim/v2
export SCIM_AUTH_TOKEN=<workspace-token>
mvn test
```

Using system properties:

```bash
mvn test \
  -Dscim.baseUrl=http://localhost:8080/ws/<workspace-uuid>/scim/v2 \
  -Dscim.authToken=<workspace-token>
```

Alternatively, if you prefer to specify the API root and workspace ID
separately, the suite constructs `/ws/<workspace-uuid>/scim/v2` for you:

```bash
mvn test \
  -Dscim.apiUrl=http://localhost:8080 \
  -Dscim.workspaceId=<workspace-uuid> \
  -Dscim.authToken=<workspace-token>
```

### Skipping the suite

```bash
mvn test -Dskip.validator.tests=true
```

## Configuration

The default values come from `src/main/resources/validator-application.yml`.

| Purpose | Environment variable | System property | Default |
| --- | --- | --- | --- |
| Explicit SCIM base URL | `SCIM_BASE_URL` | `scim.baseUrl` | empty |
| API base URL used for derived mode | `SCIM_API_URL` | `scim.apiUrl` | `http://localhost:8080` |
| Workspace ID used for derived mode | `SCIM_WORKSPACE_ID` | `scim.workspaceId` | empty |
| Bearer token used by the suite | `SCIM_AUTH_TOKEN` | `scim.authToken` | empty |
| Max retries on HTTP `429` (idempotent methods only) | `SCIM_HTTP_RETRY_429_MAX_RETRIES` | `scim.http.retry429MaxRetries` | `3` |
| Max wait per HTTP `429` retry in seconds | `SCIM_HTTP_RETRY_429_MAX_WAIT_SECONDS` | `scim.http.retry429MaxWaitSeconds` | `15` |
| RFC 9967 async polling timeout (ms) | `SCIM_RFC9967_POLL_TIMEOUT_MS` | `scim.rfc9967.pollTimeoutMs` | `5000` |
| RFC 9967 async polling interval (ms) | `SCIM_RFC9967_POLL_INTERVAL_MS` | `scim.rfc9967.pollIntervalMs` | `250` |
| Enable automatic bootstrap | `SCIM_TESTCONTAINERS_ENABLED` | `scim.testcontainers.enabled` | `true` |
| PostgreSQL image | `SCIM_VALIDATOR_POSTGRES_IMAGE` | `scim.testcontainers.postgresImage` | `postgres:17-alpine3.23` |
| Init image | `SCIM_VALIDATOR_INIT_IMAGE` | `scim.testcontainers.initImage` | `edipal/scim-server-db:latest` |
| API image | `SCIM_VALIDATOR_API_IMAGE` | `scim.testcontainers.apiImage` | `edipal/scim-server-impl-go:latest` |
| Enable API container rate limiting | `SCIM_VALIDATOR_RATE_LIMIT_ENABLED` | `scim.testcontainers.rateLimitEnabled` | `false` |

`SCIM_BASE_URL` takes precedence over the derived `SCIM_API_URL` plus
`SCIM_WORKSPACE_ID` mode. If neither explicit base URL nor workspace/token is
provided, the suite falls back to bootstrap when Testcontainers is enabled.

Note that `scim.rfc9967.poll.timeout-ms` (`SCIM_RFC9967_POLL_TIMEOUT_MS` /
`-Dscim.rfc9967.pollTimeoutMs`) bounds the inter-poll deadline across polling
attempts, while individual HTTP requests may additionally wait for HTTP `429`
`Retry-After` backoff.

### Capability Overrides

The suite discovers server capabilities dynamically via `/ServiceProviderConfig`, `/ResourceTypes/User`, and feature probing. You can explicitly force or disable capability gating for targeted compliance testing using the `-Dscim.capability.<name>=true|false` system property:

```bash
# Force cursor pagination tests to run (even if unadvertised)
mvn test -Dscim.capability.cursorpagination=true

# Force async operations tests to be skipped
mvn test -Dscim.capability.async=false
```

Supported capability keys: `patch`, `bulk`, `sort`, `etag`, `filter`, `changepassword`, `search`, `enterprise`, `cursorpagination`, `async`.

## Development Notes

- The compliance specs and shared validator infrastructure live in
  `src/main/groovy` so the suite can be consumed as a library.
- The Testcontainers bootstrap implementation and focused unit specs live in
  `src/test/groovy` so the heavier test-only dependencies stay out of the
  published library artifact.
- `ScimBaseSpec` discovers runtime environments through
  `java.util.ServiceLoader<ScimBootstrapProvider>`, retains bootstrapped
  providers, and invokes `close()` automatically via a JVM shutdown hook.
- The base helpers capture HTTP exchanges and remove `Authorization` from the
  recorded request headers.

## Versioning

The working version lives in `pom.xml`. After `Build and Test` passes on `main`,
the snapshot workflow publishes `-SNAPSHOT` artifacts to GitHub Packages. The manual release workflow runs from `main`,
reads the current `x.y.z-SNAPSHOT` version from `pom.xml`, lets Maven Release
Plugin create the `vX.Y.Z` tag and next snapshot version, publishes the Maven
package, and creates a GitHub release with the built JAR and source bundle.

## Validation

Before merging a validator change, run `mvn test`. If the change touches
bootstrap, target selection, or exchange capture, also review the focused specs
under `src/test/groovy/de/palsoftware/scim/validator/base`.

## Contributing

See [CONTRIBUTING.md](./CONTRIBUTING.md).

## Security

See [SECURITY.md](./SECURITY.md).