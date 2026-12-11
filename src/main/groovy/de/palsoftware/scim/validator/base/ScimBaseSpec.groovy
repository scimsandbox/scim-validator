package de.palsoftware.scim.validator.base

import io.restassured.RestAssured
import io.restassured.config.EncoderConfig
import io.restassured.config.HttpClientConfig
import io.restassured.config.LogConfig
import io.restassured.config.RedirectConfig
import io.restassured.config.RestAssuredConfig
import io.restassured.filter.Filter
import io.restassured.filter.FilterContext
import io.restassured.filter.log.LogDetail
import io.restassured.filter.log.RequestLoggingFilter
import io.restassured.http.Header
import io.restassured.http.Headers
import io.restassured.response.Response
import io.restassured.specification.FilterableRequestSpecification
import io.restassured.specification.FilterableResponseSpecification
import io.restassured.specification.RequestSpecification
import groovy.json.JsonOutput
import net.datafaker.Faker
import org.apache.http.impl.client.DefaultHttpClient
import org.opentest4j.TestAbortedException
import spock.lang.Shared
import spock.lang.Specification

import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * Abstract base class for all SCIM 2.0 compliance test specifications.
 * Configures REST Assured with base URI, auth headers, and provides shared helper methods.
 *
 * Builds the SCIM base URL from SCIM_API_URL and SCIM_WORKSPACE_ID.
 * SCIM_WORKSPACE_ID and SCIM_AUTH_TOKEN must be provided unless SCIM_BASE_URL is set.
 */
abstract class ScimBaseSpec extends Specification {

    private static final InheritableThreadLocal<RuntimeState> STATE = new InheritableThreadLocal<>()
    private static final Object BOOTSTRAP_SHUTDOWN_LOCK = new Object()
    private static final List<ScimBootstrapProvider> REGISTERED_BOOTSTRAP_PROVIDERS = new ArrayList<>()
    private static boolean bootstrapShutdownHookRegistered = false

    static final int DEFAULT_HTTP_CONNECT_TIMEOUT_MS = 10_000
    static final int DEFAULT_HTTP_SOCKET_TIMEOUT_MS = 60_000
    static final long DEFAULT_HTTP_CONNECTION_MANAGER_TIMEOUT_MS = 10_000L
    static final int MAX_SAFE_REDIRECTS = ScimSafeRedirectStrategy.DEFAULT_MAX_REDIRECTS

    static final int HTTP_CONNECT_TIMEOUT_MS = resolveTimeoutMs(
        "scim.http.connectTimeoutMs",
        "SCIM_HTTP_CONNECT_TIMEOUT_MS",
        DEFAULT_HTTP_CONNECT_TIMEOUT_MS
    )
    static final int HTTP_SOCKET_TIMEOUT_MS = resolveTimeoutMs(
        "scim.http.socketTimeoutMs",
        "SCIM_HTTP_SOCKET_TIMEOUT_MS",
        DEFAULT_HTTP_SOCKET_TIMEOUT_MS
    )
    static final long HTTP_CONNECTION_MANAGER_TIMEOUT_MS = resolveTimeoutMs(
        "scim.http.connectionManagerTimeoutMs",
        "SCIM_HTTP_CONNECTION_MANAGER_TIMEOUT_MS",
        (int) DEFAULT_HTTP_CONNECTION_MANAGER_TIMEOUT_MS
    ) as long

    static final RestAssuredConfig SCIM_REST_ASSURED_CONFIG = RestAssuredConfig.config()
        .encoderConfig(
            EncoderConfig.encoderConfig()
                .defaultContentCharset("UTF-8")
                .appendDefaultContentCharsetToContentTypeIfUndefined(false)
        )
        .redirect(
            RedirectConfig.redirectConfig()
                .followRedirects(true)
                .maxRedirects(MAX_SAFE_REDIRECTS)
        )
        .httpClient(
            HttpClientConfig.httpClientConfig()
                .httpClientFactory({
                    DefaultHttpClient client = new DefaultHttpClient()
                    client.setRedirectStrategy(new ScimSafeRedirectStrategy())
                    return client
                } as HttpClientConfig.HttpClientFactory)
                .setParam("http.connection.timeout", HTTP_CONNECT_TIMEOUT_MS)
                .setParam("http.socket.timeout", HTTP_SOCKET_TIMEOUT_MS)
                .setParam("http.connection-manager.timeout", HTTP_CONNECTION_MANAGER_TIMEOUT_MS)
        )
        .logConfig(
            LogConfig.logConfig()
                .blacklistDefaultSensitiveHeaders()
                .blacklistHeaders(ScimExchangeCaptureFilter.SENSITIVE_HEADER_NAMES)
        )

    // ─── Configuration ───────────────────────────────────────────────────
    static String getBASE_URL() {
        return state().baseUrl
    }

    static String getBASE_PATH() {
        return state().basePath
    }

    static String getAUTH_TOKEN() {
        return state().authToken
    }

    static String getWorkspaceId() {
        return state().workspaceId
    }

    static final String SCIM_CONTENT_TYPE = "application/scim+json"
    static final String USER_SCHEMA = "urn:ietf:params:scim:schemas:core:2.0:User"
    static final String GROUP_SCHEMA = "urn:ietf:params:scim:schemas:core:2.0:Group"
    static final String ENTERPRISE_USER_SCHEMA = "urn:ietf:params:scim:schemas:extension:enterprise:2.0:User"
    static final String PATCH_OP_SCHEMA = "urn:ietf:params:scim:api:messages:2.0:PatchOp"
    static final String BULK_REQUEST_SCHEMA = "urn:ietf:params:scim:api:messages:2.0:BulkRequest"
    static final String BULK_RESPONSE_SCHEMA = "urn:ietf:params:scim:api:messages:2.0:BulkResponse"
    static final String ERROR_SCHEMA = "urn:ietf:params:scim:api:messages:2.0:Error"
    static final String LIST_RESPONSE_SCHEMA = "urn:ietf:params:scim:api:messages:2.0:ListResponse"
    static final String SEARCH_REQUEST_SCHEMA = "urn:ietf:params:scim:api:messages:2.0:SearchRequest"
    static final String SPC_SCHEMA = "urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig"

    // ─── Service Provider Config (loaded once) ───────────────────────────
    static boolean isSpcLoaded() {
        return state().spcLoaded
    }

    static CapabilityState getCapabilityState(String capability) {
        String override = System.getProperty("scim.capability." + capability?.toLowerCase())
        if (override != null) {
            return Boolean.parseBoolean(override) ? CapabilityState.SUPPORTED : CapabilityState.UNSUPPORTED
        }
        RuntimeState s = state()
        switch (capability?.toLowerCase()) {
            case "patch": return s.patchState ?: CapabilityState.UNKNOWN
            case "bulk": return s.bulkState ?: CapabilityState.UNKNOWN
            case "sort": return s.sortState ?: CapabilityState.UNKNOWN
            case "etag": return s.etagState ?: CapabilityState.UNKNOWN
            case "filter": return s.filterState ?: CapabilityState.UNKNOWN
            case "changepassword": return s.changePasswordState ?: CapabilityState.UNKNOWN
            case "search": return s.searchState ?: CapabilityState.UNKNOWN
            case "enterprise": return s.enterpriseState ?: CapabilityState.UNKNOWN
            case "cursorpagination": return s.cursorPaginationState ?: CapabilityState.UNKNOWN
            case "securityevents":
            case "async": return s.asyncState ?: CapabilityState.UNKNOWN
            default: return CapabilityState.UNKNOWN
        }
    }

    static String getAsyncRequestMode() {
        return state().asyncRequestMode
    }

    protected static void setCapabilityState(String capability, CapabilityState newState) {
        RuntimeState s = state()
        switch (capability?.toLowerCase()) {
            case "patch": s.patchState = newState; break
            case "bulk": s.bulkState = newState; break
            case "sort": s.sortState = newState; break
            case "etag": s.etagState = newState; break
            case "filter": s.filterState = newState; break
            case "changepassword": s.changePasswordState = newState; break
            case "search": s.searchState = newState; break
            case "enterprise": s.enterpriseState = newState; break
            case "cursorpagination": s.cursorPaginationState = newState; break
            case "securityevents":
            case "async": s.asyncState = newState; break
        }
    }

    static boolean isPatchSupported() {
        return getCapabilityState("patch") == CapabilityState.SUPPORTED
    }

    static boolean isBulkSupported() {
        return getCapabilityState("bulk") == CapabilityState.SUPPORTED
    }

    static int getBulkMaxOperations() {
        return state().bulkMaxOperations
    }

    static int getFilterMaxResults() {
        return state().filterMaxResults
    }

    static boolean isFilterSupported() {
        return getCapabilityState("filter") == CapabilityState.SUPPORTED
    }

    static boolean isEtagSupported() {
        return getCapabilityState("etag") == CapabilityState.SUPPORTED
    }

    static boolean isSortSupported() {
        return getCapabilityState("sort") == CapabilityState.SUPPORTED
    }

    /**
     * Require that the target server advertises support for the given capability.
     * If the capability is explicitly UNSUPPORTED, the test is skipped via TestAbortedException.
     * If the capability is UNKNOWN, a note is logged and the probe proceeds.
     */
    protected void requireCapability(String capability) {
        CapabilityState state = getCapabilityState(capability)
        if (state == CapabilityState.UNSUPPORTED) {
            String msg = "Skipped: server declares '${capability}' unsupported in /ServiceProviderConfig"
            ScimOutput.note(msg)
            throw new org.opentest4j.TestAbortedException(msg)
        }
        if (state == CapabilityState.UNKNOWN) {
            ScimOutput.note("Probe run: server capability '${capability}' is UNKNOWN (/ServiceProviderConfig not loaded or flag omitted)")
        }
    }

    /**
     * Ensure that /ServiceProviderConfig (and schema capability probes) have been executed.
     */
    static void ensureServiceProviderConfigLoaded() {
        if (!state().spcLoaded) {
            loadServiceProviderConfig()
        }
    }


    // ─── Dynamic data generator ──────────────────────────────────────────
    @Shared Faker faker = new Faker()

    // ─── Track created resource IDs for cleanup ──────────────────────────
    @Shared List<String> createdUserIds = []
    @Shared List<String> createdGroupIds = []

    def setupSpec() {
        refreshConfiguration()
        loadServiceProviderConfig()
    }

    static void resetRunState() {
        STATE.remove()
    }

    static void registerBootstrapProviderForShutdown(ScimBootstrapProvider provider) {
        if (provider == null) {
            return
        }
        synchronized (BOOTSTRAP_SHUTDOWN_LOCK) {
            boolean alreadyRegistered = REGISTERED_BOOTSTRAP_PROVIDERS.any { it.is(provider) }
            if (!alreadyRegistered) {
                REGISTERED_BOOTSTRAP_PROVIDERS.add(provider)
            }
            if (!bootstrapShutdownHookRegistered) {
                Runtime.runtime.addShutdownHook(new Thread(
                    ScimBaseSpec::closeBootstrapProviders,
                    "scim-bootstrap-provider-shutdown"
                ))
                bootstrapShutdownHookRegistered = true
            }
        }
    }

    static void closeBootstrapProviders() {
        List<ScimBootstrapProvider> providersToClose
        synchronized (BOOTSTRAP_SHUTDOWN_LOCK) {
            providersToClose = new ArrayList<>(REGISTERED_BOOTSTRAP_PROVIDERS)
            REGISTERED_BOOTSTRAP_PROVIDERS.clear()
        }
        for (ScimBootstrapProvider provider : providersToClose) {
            try {
                provider.close()
            } catch (Exception e) {
                System.err.println("WARNING: Failed to close ScimBootstrapProvider ${provider.class.name}: ${e.message}")
            }
        }
    }

    protected static void refreshConfiguration() {
        RuntimeState currentState = rawState()
        ValidatorConfiguration.Config configuration = ValidatorConfiguration.current()
        String explicitBaseUrl = configuration.baseUrl
        String configuredWorkspace = configuration.workspaceId
        String explicitApiUrl = configuration.apiUrl
        String configuredAuthToken = configuration.authToken
        boolean testcontainersEnabled = configuration.testcontainersEnabled

        if (ValidatorTargetConfiguration.shouldBootstrap(configuration)) {
            if (testcontainersEnabled) {
                Iterator<ScimBootstrapProvider> providers =
                    ServiceLoader.load(ScimBootstrapProvider.class, ScimBaseSpec.classLoader).iterator()
                if (!providers.hasNext()) {
                    throw new IllegalStateException(
                        "No ScimBootstrapProvider found on the classpath. " +
                        "Provide a ScimBootstrapProvider implementation via ServiceLoader, or " +
                        "configure SCIM_BASE_URL and SCIM_AUTH_TOKEN (or SCIM_API_URL, SCIM_WORKSPACE_ID, and SCIM_AUTH_TOKEN) " +
                        "to target an existing endpoint."
                    )
                }
                ScimBootstrapProvider provider = providers.next()
                registerBootstrapProviderForShutdown(provider)
                ScimRuntimeConfiguration runtimeConfiguration = provider.bootstrap()
                applyRuntimeConfiguration(currentState, runtimeConfiguration)
                return
            }

            throw new IllegalStateException(
                "No SCIM validator target configured. Provide -Dscim.baseUrl and -Dscim.authToken " +
                    "or -Dscim.apiUrl, -Dscim.workspaceId, and -Dscim.authToken, or leave Testcontainers enabled."
            )
        }

        currentState.workspaceId = configuredWorkspace
        currentState.authToken = configuredAuthToken

        if (currentState.authToken == null || currentState.authToken.isBlank()) {
            throw new IllegalStateException("SCIM_AUTH_TOKEN or -Dscim.authToken must be configured for validator runs")
        }

        if (explicitBaseUrl != null && !explicitBaseUrl.isBlank()) {
            applyExplicitBaseUrl(currentState, explicitBaseUrl, "SCIM_BASE_URL")
        } else {
            if (currentState.workspaceId == null || currentState.workspaceId.isBlank()) {
                throw new IllegalStateException("SCIM_WORKSPACE_ID or -Dscim.workspaceId must be configured when SCIM_BASE_URL is not set")
            }
            ScimUrlSecurity.validateOriginUri(explicitApiUrl, "SCIM_API_URL")
            currentState.scimApiUrl = ScimUrlSecurity.stripTrailingSlashes(explicitApiUrl.trim())
            currentState.basePath = "/ws/${currentState.workspaceId}/scim/v2"
            currentState.baseUrl = "${currentState.scimApiUrl}${currentState.basePath}"
        }
        currentState.configured = true
    }

    protected static void applyRuntimeConfiguration(RuntimeState currentState,
                                                    ScimRuntimeConfiguration runtimeConfiguration) {
        if (runtimeConfiguration == null) {
            throw new IllegalStateException("ScimBootstrapProvider.bootstrap() returned null")
        }
        if (!hasText(runtimeConfiguration.authToken)) {
            throw new IllegalStateException("ScimBootstrapProvider.bootstrap() must return a non-blank authToken")
        }
        currentState.workspaceId = runtimeConfiguration.workspaceId
        currentState.authToken = runtimeConfiguration.authToken
        if (hasText(runtimeConfiguration.baseUrl)) {
            applyExplicitBaseUrl(currentState, runtimeConfiguration.baseUrl, "ScimBootstrapProvider.baseUrl")
        } else {
            if (!hasText(currentState.workspaceId)) {
                throw new IllegalStateException("ScimBootstrapProvider.bootstrap() must return a non-blank workspaceId when baseUrl is not set")
            }
            ScimUrlSecurity.validateOriginUri(runtimeConfiguration.apiUrl, "ScimBootstrapProvider.apiUrl")
            currentState.scimApiUrl = ScimUrlSecurity.stripTrailingSlashes(runtimeConfiguration.apiUrl.trim())
            currentState.basePath = "/ws/${currentState.workspaceId}/scim/v2"
            currentState.baseUrl = "${currentState.scimApiUrl}${currentState.basePath}"
        }
        currentState.configured = true
    }

    private static void applyExplicitBaseUrl(RuntimeState currentState, String explicitBaseUrl, String sourceLabel) {
        String normalizedBaseUrl = ScimUrlSecurity.stripTrailingSlashes(explicitBaseUrl.trim())
        URI uri = ScimUrlSecurity.validateOriginUri(normalizedBaseUrl, sourceLabel)
        currentState.scimApiUrl = "${uri.scheme}://${uri.rawAuthority}"
        currentState.basePath = uri.path != null && !uri.path.isBlank() ? uri.path : "/"
        currentState.baseUrl = normalizedBaseUrl
    }

    static int resolveTimeoutMs(String systemProperty,
                                String envVar,
                                int defaultValue,
                                Map<String, String> environment = System.getenv()) {
        Integer fromProperty = parsePositiveTimeout(System.getProperty(systemProperty))
        if (fromProperty != null) {
            return fromProperty
        }
        Integer fromEnv = environment != null ? parsePositiveTimeout(environment.get(envVar)) : null
        return fromEnv != null ? fromEnv : defaultValue
    }

    private static Integer parsePositiveTimeout(String rawValue) {
        if (rawValue == null || rawValue.isBlank()) {
            return null
        }
        try {
            int parsed = Integer.parseInt(rawValue.trim())
            return parsed > 0 ? parsed : null
        } catch (NumberFormatException ignored) {
            return null
        }
    }

    protected static boolean hasText(String value) {
        return value != null && !value.isBlank()
    }

    static RestAssuredConfig restAssuredConfigOverride = null

    protected static RestAssuredConfig activeRestAssuredConfig() {
        return restAssuredConfigOverride ?: SCIM_REST_ASSURED_CONFIG
    }

    /**
     * Retained as a no-op backward-compatibility shim for subclasses and callers.
     * Per-request configuration is applied via {@link #activeRestAssuredConfig()} to avoid
     * mutating global {@link RestAssured#config} across concurrent validator runs.
     */
    protected static void configureRestAssured() {
        // Intentional no-op shim; see Javadoc.
    }

    protected static RequestLoggingFilter createRedactingRequestLoggingFilter(PrintStream stream = System.out) {
        return new RequestLoggingFilter(
            LogDetail.ALL,
            true,
            stream,
            true,
            SCIM_REST_ASSURED_CONFIG.logConfig.blacklistedHeaders()
        )
    }

    protected static Filter createRedactingResponseLoggingFilter(PrintStream stream = System.out) {
        return { FilterableRequestSpecification requestSpec,
                 FilterableResponseSpecification responseSpec,
                 FilterContext context ->
            Response response = context.next(requestSpec, responseSpec)
            StringBuilder out = new StringBuilder()
            String statusLine = response.statusLine()
            if (hasText(statusLine)) {
                out.append(statusLine).append(System.lineSeparator())
            }
            Headers headers = response.getHeaders()
            if (headers != null) {
                for (Header header : headers.asList()) {
                    String value = ScimExchangeCaptureFilter.isSensitiveHeader(header.name) ?
                        "[ BLACKLISTED ]" :
                        (header.value ?: "")
                    out.append(header.name).append(": ").append(value).append(System.lineSeparator())
                }
            }
            String body = formatResponseBody(response)
            if (body != null && !body.isEmpty()) {
                out.append(System.lineSeparator()).append(body).append(System.lineSeparator())
            }
            stream.print(out.toString())
            return response
        } as Filter
    }

    private static String formatResponseBody(Response response) {
        if (response.getBody() == null) {
            return null
        }
        try {
            return response.getBody().asPrettyString()
        } catch (RuntimeException ignored) {
            return response.getBody().asString()
        }
    }

    /**
     * Load ServiceProviderConfig once across all specs.
     */
    protected static void loadServiceProviderConfig() {
        RuntimeState currentState = state()
        if (currentState.spcLoaded) return
        try {
            Response response = scimRequestQuiet()
                .get("/ServiceProviderConfig")

            if (response.statusCode() == 200) {
                def json = response.jsonPath()
                currentState.patchState = parseCapability(json.get("patch.supported"))
                currentState.bulkState = parseCapability(json.get("bulk.supported"))
                currentState.bulkMaxOperations = asInt(json.get("bulk.maxOperations"), 0)
                currentState.filterMaxResults = asInt(json.get("filter.maxResults"), 0)
                currentState.filterState = parseCapability(json.get("filter.supported"))
                currentState.etagState = parseCapability(json.get("etag.supported"))
                currentState.sortState = parseCapability(json.get("sort.supported"))
                currentState.changePasswordState = parseCapability(json.get("changePassword.supported"))

                // RFC 9865 cursor pagination
                def pag = json.get("pagination")
                if (pag != null) {
                    currentState.cursorPaginationState = parseCapability(json.get("pagination.cursor"))
                } else {
                    currentState.cursorPaginationState = CapabilityState.UNKNOWN
                }

                // RFC 9967 security events / async
                def secEvents = json.get("securityEvents")
                if (secEvents != null) {
                    String asyncReq = json.get("securityEvents.asyncRequest")?.toString()?.toLowerCase()
                    currentState.asyncRequestMode = asyncReq
                    if (asyncReq in ["request", "long"]) {
                        currentState.asyncState = CapabilityState.SUPPORTED
                    } else if (asyncReq == "none") {
                        currentState.asyncState = CapabilityState.UNSUPPORTED
                    } else {
                        currentState.asyncState = parseCapability(json.get("securityEvents.supported"))
                    }
                } else {
                    currentState.asyncState = CapabilityState.UNSUPPORTED
                    currentState.asyncRequestMode = null
                }

                currentState.spcLoaded = true
                detectAdditionalCapabilities(currentState)
            } else {
                System.err.println("WARNING: GET /ServiceProviderConfig returned status ${response.statusCode()}; optional capabilities marked UNKNOWN")
                setAllCapabilitiesUnknown(currentState)
                detectAdditionalCapabilities(currentState)
                currentState.spcLoaded = true
            }
        } catch (Exception e) {
            System.err.println("WARNING: Could not load ServiceProviderConfig: ${e.message}; optional capabilities marked UNKNOWN")
            setAllCapabilitiesUnknown(currentState)
            detectAdditionalCapabilities(currentState)
            currentState.spcLoaded = true
        }
    }

    private static void detectAdditionalCapabilities(RuntimeState currentState) {
        loadSchemaMetadata(currentState)

        // Detect enterprise user extension via cached User ResourceType, /ResourceTypes/User, or /Schemas
        try {
            Map<String, Object> userRt = currentState.resourceTypesByName.get("User")
            if (userRt != null) {
                List<String> extensions = ScimSchemaSupport.allSchemaExtensions(currentState.resourceTypesByName, "User")
                if (extensions.any { ENTERPRISE_USER_SCHEMA.equalsIgnoreCase(it) }) {
                    currentState.enterpriseState = CapabilityState.SUPPORTED
                } else {
                    currentState.enterpriseState = CapabilityState.UNSUPPORTED
                }
            } else {
                Response rtResp = scimRequestQuiet().get("/ResourceTypes/User")
                if (rtResp.statusCode() == 200) {
                    Object parsed = rtResp.jsonPath().get("")
                    Object rawExts = (parsed instanceof Map) ? ScimSchemaSupport.getIgnoreCase((Map) parsed, "schemaExtensions") : null
                    List<String> extensions = (rawExts instanceof List)
                        ? (rawExts as List).findAll { it instanceof Map }.collect { ScimSchemaSupport.getIgnoreCase((Map) it, "schema")?.toString()?.trim() }.findAll { it }
                        : []
                    if (extensions.any { ENTERPRISE_USER_SCHEMA.equalsIgnoreCase(it) }) {
                        currentState.enterpriseState = CapabilityState.SUPPORTED
                    } else {
                        currentState.enterpriseState = CapabilityState.UNSUPPORTED
                    }
                } else {
                    Response schemaResp = scimRequestQuiet().get("/Schemas/${ENTERPRISE_USER_SCHEMA}")
                    if (schemaResp.statusCode() == 200) {
                        currentState.enterpriseState = CapabilityState.SUPPORTED
                    } else if (schemaResp.statusCode() == 404) {
                        currentState.enterpriseState = CapabilityState.UNSUPPORTED
                    } else {
                        currentState.enterpriseState = CapabilityState.UNKNOWN
                    }
                }
            }
        } catch (Exception ignored) {
            currentState.enterpriseState = CapabilityState.UNKNOWN
        }

        // Detect search capability via .search endpoint probe
        try {
            Response searchResp = scimRequestQuiet()
                .body(JsonOutput.toJson([
                    schemas: ["urn:ietf:params:scim:api:messages:2.0:SearchRequest"],
                    attributes: ["id"]
                ]))
                .post("/Users/.search")
            if (searchResp.statusCode() in [200, 400]) {
                currentState.searchState = CapabilityState.SUPPORTED
            } else if (searchResp.statusCode() in [404, 405, 501]) {
                currentState.searchState = CapabilityState.UNSUPPORTED
            } else {
                currentState.searchState = CapabilityState.UNKNOWN
            }
        } catch (Exception ignored) {
            currentState.searchState = CapabilityState.UNKNOWN
        }
    }

    /**
     * Load and cache /ResourceTypes and /Schemas definitions once per validator run
     * so resource payload helpers can automatically honor required attributes and extensions.
     */
    protected static void loadSchemaMetadata(RuntimeState currentState) {
        if (currentState.schemaMetadataLoaded) {
            return
        }
        try {
            Response rtListResp = scimRequestQuiet().get("/ResourceTypes")
            if (rtListResp.statusCode() == 200) {
                Object parsed = rtListResp.jsonPath().get("")
                Object resources = (parsed instanceof Map) ? ScimSchemaSupport.getIgnoreCase((Map) parsed, "Resources") : null
                if (resources instanceof List) {
                    (resources as List).each { Object item ->
                        if (item instanceof Map) {
                            registerResourceType(currentState, (Map<String, Object>) item)
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // Best-effort discovery; fall back to individual ResourceType endpoints below
        }

        for (String rtName : ["User", "Group"]) {
            if (currentState.resourceTypesByName.get(rtName) != null) {
                continue
            }
            try {
                Response singleRt = scimRequestQuiet().get("/ResourceTypes/${rtName}")
                if (singleRt.statusCode() == 200) {
                    Object parsed = singleRt.jsonPath().get("")
                    if (parsed instanceof Map) {
                        registerResourceType(currentState, (Map<String, Object>) parsed)
                    }
                }
            } catch (Exception ignored) {
                // Best-effort discovery
            }
        }

        try {
            Response schemasResp = scimRequestQuiet().get("/Schemas")
            if (schemasResp.statusCode() == 200) {
                Object parsed = schemasResp.jsonPath().get("")
                Object resources = (parsed instanceof Map) ? ScimSchemaSupport.getIgnoreCase((Map) parsed, "Resources") : null
                if (resources instanceof List) {
                    (resources as List).each { Object item ->
                        if (item instanceof Map) {
                            registerSchemaDefinition(currentState, (Map<String, Object>) item)
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // Best-effort discovery; fall back to individual schema endpoints below
        }

        Set<String> neededSchemaIds = new LinkedHashSet<>([USER_SCHEMA, GROUP_SCHEMA])
        neededSchemaIds.addAll(ScimSchemaSupport.allSchemaExtensions(currentState.resourceTypesByName, "User"))
        neededSchemaIds.addAll(ScimSchemaSupport.allSchemaExtensions(currentState.resourceTypesByName, "Group"))
        neededSchemaIds.each { String schemaId ->
            fetchSchemaIfMissing(currentState, schemaId)
        }

        currentState.schemaMetadataLoaded = true
    }

    private static void fetchSchemaIfMissing(RuntimeState currentState, String schemaId) {
        if (!hasText(schemaId)) {
            return
        }
        String trimmed = schemaId.trim()
        if (ScimSchemaSupport.findSchema(currentState.schemasById, trimmed) != null) {
            return
        }
        String normalizedKey = trimmed.toLowerCase(Locale.ROOT)
        if (!currentState.attemptedSchemaIds.add(normalizedKey)) {
            return
        }
        try {
            Response singleSchema = scimRequestQuiet().get("/Schemas/${trimmed}")
            if (singleSchema.statusCode() == 200) {
                Object parsed = singleSchema.jsonPath().get("")
                if (parsed instanceof Map) {
                    registerSchemaDefinition(currentState, (Map<String, Object>) parsed)
                }
            }
        } catch (Exception ignored) {
            // Best-effort discovery
        }
    }

    protected static void ensureSchemasLoadedForPayload(RuntimeState currentState, Map<?, ?> payload) {
        if (payload == null) {
            return
        }
        Object rawSchemas = ScimSchemaSupport.getIgnoreCase(payload, "schemas")
        if (rawSchemas instanceof List) {
            (rawSchemas as List).each { Object entry ->
                if (entry != null) {
                    fetchSchemaIfMissing(currentState, entry.toString())
                }
            }
        }
    }

    private static void registerResourceType(RuntimeState currentState, Map<String, Object> rt) {
        String name = ScimSchemaSupport.getIgnoreCase(rt, "name")?.toString()?.trim()
        String endpoint = ScimSchemaSupport.getIgnoreCase(rt, "endpoint")?.toString()?.trim()?.replaceFirst("^/", "")
        if ("User".equalsIgnoreCase(name) || "Users".equalsIgnoreCase(endpoint)) {
            currentState.resourceTypesByName.put("User", rt)
        } else if ("Group".equalsIgnoreCase(name) || "Groups".equalsIgnoreCase(endpoint)) {
            currentState.resourceTypesByName.put("Group", rt)
        } else if (hasText(name)) {
            currentState.resourceTypesByName.put(name, rt)
        }
    }

    private static void registerSchemaDefinition(RuntimeState currentState, Map<String, Object> schema) {
        String id = ScimSchemaSupport.getIgnoreCase(schema, "id")?.toString()?.trim()
        if (hasText(id)) {
            currentState.schemasById.put(id, schema)
        }
    }

    protected static void ensureSchemaMetadataLoaded() {
        RuntimeState currentState = state()
        if (!currentState.schemaMetadataLoaded) {
            loadSchemaMetadata(currentState)
        }
    }

    private static void setAllCapabilitiesUnknown(RuntimeState state) {
        state.patchState = CapabilityState.UNKNOWN
        state.bulkState = CapabilityState.UNKNOWN
        state.filterState = CapabilityState.UNKNOWN
        state.etagState = CapabilityState.UNKNOWN
        state.sortState = CapabilityState.UNKNOWN
        state.changePasswordState = CapabilityState.UNKNOWN
        state.searchState = CapabilityState.UNKNOWN
        state.enterpriseState = CapabilityState.UNKNOWN
        state.cursorPaginationState = CapabilityState.UNKNOWN
        state.asyncState = CapabilityState.UNKNOWN
        state.asyncRequestMode = null
    }

    private static CapabilityState parseCapability(Object val) {
        if (val == null) return CapabilityState.UNKNOWN
        if (val instanceof Boolean) return ((Boolean) val) ? CapabilityState.SUPPORTED : CapabilityState.UNSUPPORTED
        if (val instanceof String) {
            String s = ((String) val).trim().toLowerCase()
            if (s == "true") return CapabilityState.SUPPORTED
            if (s == "false") return CapabilityState.UNSUPPORTED
        }
        return CapabilityState.UNKNOWN
    }

    protected static boolean asBoolean(Object value, boolean defaultValue = false) {
        if (value == null) return defaultValue
        if (value instanceof Boolean) return (Boolean) value
        if (value instanceof String) {
            String normalized = ((String) value).trim().toLowerCase()
            if (normalized == "true") return true
            if (normalized == "false") return false
        }
        return defaultValue
    }

    protected static int asInt(Object value, int defaultValue = 0) {
        if (value == null) return defaultValue
        if (value instanceof Number) return ((Number) value).intValue()
        if (value instanceof String) {
            try {
                return Integer.parseInt(((String) value).trim())
            } catch (NumberFormatException ignored) {
                return defaultValue
            }
        }
        return defaultValue
    }

    /**
     * Build a REST Assured request with default SCIM headers.
     */
    protected RequestSpecification scimRequest() {
        RuntimeState currentState = state()
        RequestSpecification req = RestAssured.given()
            .config(activeRestAssuredConfig())
            .baseUri(currentState.scimApiUrl)
            .basePath(currentState.basePath)
            .filter(new ScimExchangeCaptureFilter())
            .header("Authorization", "Bearer ${currentState.authToken}")
            .contentType(SCIM_CONTENT_TYPE)
            .accept(SCIM_CONTENT_TYPE)

        // Only attach RestAssured console logging when not capturing exchanges
        if (!ScimRunContext.isCaptureEnabled()) {
            req = req
                .filter(createRedactingRequestLoggingFilter(System.out))
                .filter(createRedactingResponseLoggingFilter(System.out))
        }

        return req.filter(new RateLimitRetryFilter())
    }

    /**
     * Build a REST Assured request without logging (for cleanup operations).
     */
    protected static RequestSpecification scimRequestQuiet() {
        RuntimeState currentState = state()
        return RestAssured.given()
            .config(activeRestAssuredConfig())
            .baseUri(currentState.scimApiUrl)
            .basePath(currentState.basePath)
            .filter(new ScimExchangeCaptureFilter())
            .filter(new RateLimitRetryFilter())
            .header("Authorization", "Bearer ${currentState.authToken}")
            .contentType(SCIM_CONTENT_TYPE)
            .accept(SCIM_CONTENT_TYPE)
    }

    /**
     * Build a REST Assured request without an Authorization header.
     */
    protected static RequestSpecification scimRequestAnonymous() {
        RuntimeState currentState = state()
        return RestAssured.given()
            .config(activeRestAssuredConfig())
            .baseUri(currentState.scimApiUrl)
            .basePath(currentState.basePath)
            .filter(new ScimExchangeCaptureFilter())
            .filter(new RateLimitRetryFilter())
            .contentType(SCIM_CONTENT_TYPE)
            .accept(SCIM_CONTENT_TYPE)
    }

    private static RuntimeState rawState() {
        RuntimeState currentState = STATE.get()
        if (currentState == null) {
            currentState = new RuntimeState()
            STATE.set(currentState)
        }
        return currentState
    }

    protected static RuntimeState state() {
        RuntimeState currentState = rawState()
        if (!currentState.configured) {
            refreshConfiguration()
        }
        return currentState
    }

    protected static final class RuntimeState {
        boolean configured
        String scimApiUrl
        String baseUrl
        String basePath
        String authToken
        String workspaceId
        boolean spcLoaded
        CapabilityState patchState = CapabilityState.UNKNOWN
        CapabilityState bulkState = CapabilityState.UNKNOWN
        int bulkMaxOperations
        int filterMaxResults
        CapabilityState filterState = CapabilityState.UNKNOWN
        CapabilityState etagState = CapabilityState.UNKNOWN
        CapabilityState sortState = CapabilityState.UNKNOWN
        CapabilityState changePasswordState = CapabilityState.UNKNOWN
        CapabilityState searchState = CapabilityState.UNKNOWN
        CapabilityState enterpriseState = CapabilityState.UNKNOWN
        CapabilityState cursorPaginationState = CapabilityState.UNKNOWN
        CapabilityState asyncState = CapabilityState.UNKNOWN
        String asyncRequestMode
        boolean schemaMetadataLoaded
        Map<String, Map<String, Object>> schemasById = new LinkedHashMap<>()
        Map<String, Map<String, Object>> resourceTypesByName = new LinkedHashMap<>()
        Set<String> attemptedSchemaIds = new LinkedHashSet<>()
    }

    /**
     * Check whether the target server's User schema declares the given attribute (or sub-attribute)
     * as client-required ({@code required: true} and not {@code readOnly}).
     */
    protected boolean isUserAttrRequired(String... pathSegments) {
        ensureSchemaMetadataLoaded()
        return ScimSchemaSupport.isAttributeRequired(state().schemasById, USER_SCHEMA, pathSegments)
    }

    /**
     * Check whether the target server's Group schema declares the given attribute (or sub-attribute)
     * as client-required ({@code required: true} and not {@code readOnly}).
     */
    protected boolean isGroupAttrRequired(String... pathSegments) {
        ensureSchemaMetadataLoaded()
        return ScimSchemaSupport.isAttributeRequired(state().schemasById, GROUP_SCHEMA, pathSegments)
    }

    /**
     * Return readWrite, non-required top-level User attributes from {@code candidates}.
     */
    protected List<String> findOptionalUserAttributes(List<String> candidates) {
        ensureSchemaMetadataLoaded()
        return ScimSchemaSupport.findOptionalWritableAttributes(state().schemasById, USER_SCHEMA, candidates)
    }

    /**
     * Return readWrite, non-required sub-attributes of {@code complexAttrName} on the User schema.
     */
    protected List<String> findOptionalUserSubAttributes(String complexAttrName, List<String> candidates) {
        ensureSchemaMetadataLoaded()
        return ScimSchemaSupport.findOptionalWritableSubAttributes(state().schemasById, USER_SCHEMA, complexAttrName, candidates)
    }

    /**
     * Return writable (readWrite or immutable), returned, single-valued string sub-attributes
     * of {@code complexAttrName} on the User schema.
     */
    protected List<String> findWritableUserSubAttributes(String complexAttrName, List<String> candidates) {
        ensureSchemaMetadataLoaded()
        return ScimSchemaSupport.findWritableSubAttributes(state().schemasById, USER_SCHEMA, complexAttrName, candidates)
    }

    /**
     * Enrich a User payload map with all writable {@code required: true} attributes and required
     * schema extensions declared by the target server's {@code /Schemas} and {@code /ResourceTypes}.
     */
    protected Map<String, Object> applyRequiredUserAttributes(Map<String, Object> payload,
                                                              String uniqueSuffix = uniqueTag(),
                                                              boolean includeRequiredExtensions = true,
                                                              boolean fillComplexSubAttributes = true) {
        ensureSchemaMetadataLoaded()
        RuntimeState currentState = state()
        ensureSchemasLoadedForPayload(currentState, payload)
        return ScimSchemaSupport.applyRequiredSchemaAttributes(
            payload,
            "User",
            USER_SCHEMA,
            currentState.schemasById,
            currentState.resourceTypesByName,
            uniqueSuffix,
            faker,
            currentState.baseUrl,
            includeRequiredExtensions,
            fillComplexSubAttributes
        )
    }

    /**
     * Enrich a Group payload map with all writable {@code required: true} attributes and required
     * schema extensions declared by the target server's {@code /Schemas} and {@code /ResourceTypes}.
     */
    protected Map<String, Object> applyRequiredGroupAttributes(Map<String, Object> payload,
                                                               String uniqueSuffix = uniqueTag(),
                                                               boolean includeRequiredExtensions = true,
                                                               boolean fillComplexSubAttributes = true) {
        ensureSchemaMetadataLoaded()
        RuntimeState currentState = state()
        ensureSchemasLoadedForPayload(currentState, payload)
        return ScimSchemaSupport.applyRequiredSchemaAttributes(
            payload,
            "Group",
            GROUP_SCHEMA,
            currentState.schemasById,
            currentState.resourceTypesByName,
            uniqueSuffix,
            faker,
            currentState.baseUrl,
            includeRequiredExtensions,
            fillComplexSubAttributes
        )
    }

    /**
     * Build a minimal schema-compliant SCIM User payload containing {@code schemas}, {@code userName},
     * any caller-provided overrides, and all target-schema required attributes and extensions.
     */
    protected Map<String, Object> buildUserPayload(Map overrides = [:],
                                                   boolean includeRequiredExtensions = true,
                                                   boolean fillComplexSubAttributes = true) {
        String uniqueSuffix = UUID.randomUUID().toString().substring(0, 8)
        Map<String, Object> payload = new LinkedHashMap<>()
        payload.put("schemas", [USER_SCHEMA])
        payload.put("userName", "testuser_${uniqueSuffix}_${faker.name().username()}@test.com".toString())
        if (overrides != null) {
            overrides.each { k, v ->
                payload.put(k.toString(), v)
            }
        }
        return applyRequiredUserAttributes(payload, uniqueSuffix, includeRequiredExtensions, fillComplexSubAttributes)
    }

    /**
     * Build a schema-compliant SCIM User PUT payload for an existing user ({@code Map}, {@code Response},
     * or {@code String id}), preserving existing values of {@code immutable} attributes unless explicitly
     * overridden in {@code overrides}, and synthesizing any remaining required attributes/extensions.
     */
    protected Map<String, Object> buildUserPutPayload(Object existingUserOrId,
                                                      Map overrides = [:],
                                                      boolean includeRequiredExtensions = true,
                                                      boolean fillComplexSubAttributes = true) {
        ensureSchemaMetadataLoaded()
        RuntimeState currentState = state()
        ensureSchemasLoadedForPayload(currentState, overrides)

        List<String> extraSchemas = extractSchemaUrns(overrides)
        Map<String, Object> existingMap = resolveExistingResourceForPut(
            existingUserOrId, "/Users", "User", USER_SCHEMA, currentState, extraSchemas
        )
        if (existingMap != null) {
            ensureSchemasLoadedForPayload(currentState, existingMap)
        }

        String uniqueSuffix = UUID.randomUUID().toString().substring(0, 8)
        Map<String, Object> payload = new LinkedHashMap<>()
        payload.put("schemas", [USER_SCHEMA])
        String fallbackUserName = (existingMap != null ? ScimSchemaSupport.getIgnoreCase(existingMap, "userName")?.toString() : null)
            ?: "testuser_${uniqueSuffix}_${faker.name().username()}@test.com".toString()
        payload.put("userName", fallbackUserName)
        if (overrides != null) {
            overrides.each { k, v ->
                payload.put(k.toString(), v)
            }
        }
        if (existingMap != null) {
            ScimSchemaSupport.preserveImmutableValues(
                payload, existingMap, "User", USER_SCHEMA,
                currentState.schemasById, currentState.resourceTypesByName, overrides
            )
        }
        return applyRequiredUserAttributes(payload, uniqueSuffix, includeRequiredExtensions, fillComplexSubAttributes)
    }

    /**
     * Build a minimal schema-compliant SCIM Group payload containing {@code schemas}, {@code displayName},
     * any caller-provided overrides, and all target-schema required attributes and extensions.
     */
    protected Map<String, Object> buildGroupPayload(Map overrides = [:],
                                                    boolean includeRequiredExtensions = true,
                                                    boolean fillComplexSubAttributes = true) {
        String uniqueSuffix = UUID.randomUUID().toString().substring(0, 8)
        Map<String, Object> payload = new LinkedHashMap<>()
        payload.put("schemas", [GROUP_SCHEMA])
        payload.put("displayName", "testgroup_${uniqueSuffix}".toString())
        if (overrides != null) {
            overrides.each { k, v ->
                payload.put(k.toString(), v)
            }
        }
        return applyRequiredGroupAttributes(payload, uniqueSuffix, includeRequiredExtensions, fillComplexSubAttributes)
    }

    /**
     * Build a schema-compliant SCIM Group PUT payload for an existing group ({@code Map}, {@code Response},
     * or {@code String id}), preserving existing values of {@code immutable} attributes unless explicitly
     * overridden in {@code overrides}, and synthesizing any remaining required attributes/extensions.
     */
    protected Map<String, Object> buildGroupPutPayload(Object existingGroupOrId,
                                                       Map overrides = [:],
                                                       boolean includeRequiredExtensions = true,
                                                       boolean fillComplexSubAttributes = true) {
        ensureSchemaMetadataLoaded()
        RuntimeState currentState = state()
        ensureSchemasLoadedForPayload(currentState, overrides)

        List<String> extraSchemas = extractSchemaUrns(overrides)
        Map<String, Object> existingMap = resolveExistingResourceForPut(
            existingGroupOrId, "/Groups", "Group", GROUP_SCHEMA, currentState, extraSchemas
        )
        if (existingMap != null) {
            ensureSchemasLoadedForPayload(currentState, existingMap)
        }

        String uniqueSuffix = UUID.randomUUID().toString().substring(0, 8)
        Map<String, Object> payload = new LinkedHashMap<>()
        payload.put("schemas", [GROUP_SCHEMA])
        String fallbackDisplayName = (existingMap != null ? ScimSchemaSupport.getIgnoreCase(existingMap, "displayName")?.toString() : null)
            ?: "testgroup_${uniqueSuffix}".toString()
        payload.put("displayName", fallbackDisplayName)
        if (overrides != null) {
            overrides.each { k, v ->
                payload.put(k.toString(), v)
            }
        }
        if (existingMap != null) {
            ScimSchemaSupport.preserveImmutableValues(
                payload, existingMap, "Group", GROUP_SCHEMA,
                currentState.schemasById, currentState.resourceTypesByName, overrides
            )
        }
        return applyRequiredGroupAttributes(payload, uniqueSuffix, includeRequiredExtensions, fillComplexSubAttributes)
    }

    private static List<String> extractSchemaUrns(Map<?, ?> map) {
        if (map == null) {
            return []
        }
        Object rawSchemas = ScimSchemaSupport.getIgnoreCase(map, "schemas")
        if (!(rawSchemas instanceof List)) {
            return []
        }
        return (rawSchemas as List).collect { it?.toString()?.trim() }.findAll { hasText(it) }
    }

    private static Map<String, Object> resolveExistingResourceForPut(Object existingOrId,
                                                                     String endpoint,
                                                                     String resourceTypeName,
                                                                     String coreSchemaUrn,
                                                                     RuntimeState currentState,
                                                                     Collection<String> extraSchemaUrns) {
        if (existingOrId == null) {
            return null
        }
        if (existingOrId instanceof Map) {
            return (Map<String, Object>) existingOrId
        }
        if (existingOrId instanceof Response) {
            Response resp = (Response) existingOrId
            if (resp.statusCode() in [200, 201]) {
                try {
                    Object parsed = resp.jsonPath().get("")
                    if (parsed instanceof Map) {
                        return (Map<String, Object>) parsed
                    }
                } catch (Exception ignored) {
                    return null
                }
            }
            return null
        }
        String id = existingOrId.toString()?.trim()
        if (!hasText(id)) {
            return null
        }
        if (!ScimSchemaSupport.hasWritableImmutableAttributes(
            resourceTypeName, coreSchemaUrn, currentState.schemasById, currentState.resourceTypesByName, extraSchemaUrns
        )) {
            return null
        }
        try {
            Response fetched = scimRequestQuiet().get("${endpoint}/${id}")
            if (fetched.statusCode() == 200) {
                Object parsed = fetched.jsonPath().get("")
                if (parsed instanceof Map) {
                    return (Map<String, Object>) parsed
                }
            }
        } catch (Exception ignored) {
            // Best-effort lookup
        }
        return null
    }

    /**
     * Create a minimal SCIM User (honoring target schema required attributes) and return the response.
     */
    protected Response createUser(Map overrides = [:]) {
        String uniqueSuffix = UUID.randomUUID().toString().substring(0, 8)
        Map<String, Object> payload = new LinkedHashMap<>()
        payload.put("schemas", [USER_SCHEMA])
        payload.put("userName", overrides?.userName ?: "testuser_${uniqueSuffix}_${faker.name().username()}@test.com".toString())
        payload.put("emails", overrides?.emails ?: [
            [value: "user_${uniqueSuffix}@test.com".toString(), type: "work", primary: true]
        ])

        // 'enterprise' is only meaningful for createFullUser; copying it verbatim would
        // emit a bogus top-level "enterprise" member, so it is filtered here as well.
        overrides?.each { k, v ->
            if (k != 'enterprise') {
                payload.put(k.toString(), v)
            }
        }

        applyRequiredUserAttributes(payload, uniqueSuffix)

        Response response = scimRequestQuiet()
            .body(JsonOutput.toJson(payload))
            .post("/Users")

        if (response.statusCode() == 201) {
            String id = response.jsonPath().getString("id")
            if (id) createdUserIds << id
        }
        return response
    }

    /**
     * Create a full SCIM User with enterprise extension (honoring target schema required attributes) and return the response.
     */
    protected Response createFullUser(Map overrides = [:]) {
        String uniqueSuffix = UUID.randomUUID().toString().substring(0, 8)
        String fakeEmail = "work_${uniqueSuffix}@${faker.internet().domainName()}"
        String homeEmail = "home_${uniqueSuffix}@${faker.internet().domainName()}"

        Object explicitInclude = overrides?.get("includeEnterprise")
        boolean includeEnterprise = (explicitInclude != null) ?
            Boolean.valueOf(explicitInclude.toString()) :
            (getCapabilityState("enterprise") == CapabilityState.SUPPORTED)

        List<String> schemas = [USER_SCHEMA]
        if (includeEnterprise) {
            schemas << ENTERPRISE_USER_SCHEMA
        }

        Map<String, Object> payload = new LinkedHashMap<>([
            schemas     : schemas,
            userName    : overrides?.userName ?: "fulluser_${uniqueSuffix}_${faker.name().username()}@test.com".toString(),
            displayName : overrides?.displayName ?: faker.name().fullName(),
            active      : overrides?.containsKey('active') ? overrides.active : true,
            name        : overrides?.name ?: [
                givenName : faker.name().firstName(),
                familyName: faker.name().lastName()
            ],
            emails      : overrides?.emails ?: [
                [value: fakeEmail, type: "work", primary: true],
                [value: homeEmail, type: "home", primary: false]
            ]
        ])

        if (includeEnterprise) {
            payload[ENTERPRISE_USER_SCHEMA] = overrides?.enterprise ?: [
                employeeNumber: faker.number().digits(6),
                department    : faker.commerce().department()
            ]
        }

        overrides?.each { k, v ->
            if (k != 'enterprise' && k != 'schemas' && k != 'includeEnterprise') {
                payload.put(k.toString(), v)
            }
        }

        applyRequiredUserAttributes(payload, uniqueSuffix)

        Response response = scimRequestQuiet()
            .body(JsonOutput.toJson(payload))
            .post("/Users")

        if (response.statusCode() == 201) {
            String id = response.jsonPath().getString("id")
            if (id) createdUserIds << id
        }
        return response
    }

    /**
     * Create a SCIM Group (honoring target schema required attributes) and return the response.
     */
    protected Response createGroup(String displayName, List<String> memberIds = []) {
        Map<String, Object> overrides = new LinkedHashMap<>([displayName: displayName])
        if (memberIds) {
            overrides.members = memberIds.collect { [value: it] }
        }
        Map<String, Object> payload = buildGroupPayload(overrides)

        Response response = scimRequestQuiet()
            .body(JsonOutput.toJson(payload))
            .post("/Groups")

        if (response.statusCode() == 201) {
            String id = response.jsonPath().getString("id")
            if (id) createdGroupIds << id
        }
        return response
    }

    /**
     * Track a user ID for cleanup if a raw POST unexpectedly returned HTTP 201.
     */
    protected void trackUserIfCreated(Response response) {
        if (response != null && response.statusCode() == 201) {
            try {
                String id = response.jsonPath().getString("id")
                if (id && !createdUserIds.contains(id)) createdUserIds << id
            } catch (Exception ignored) {}
        }
    }

    /**
     * Delete a user by ID (silently, for cleanup).
     */
    protected void deleteUser(String id) {
        if (!id) return
        try {
            scimRequestQuiet().delete("/Users/${id}")
        } catch (Exception ignored) {}
    }

    /**
     * Delete a group by ID (silently, for cleanup).
     */
    protected void deleteGroup(String id) {
        if (!id) return
        try {
            scimRequestQuiet().delete("/Groups/${id}")
        } catch (Exception ignored) {}
    }

    /**
     * Clean up all tracked resources.
     */
    def cleanupSpec() {
        createdGroupIds.each { deleteGroup(it) }
        createdUserIds.each { deleteUser(it) }
        createdGroupIds.clear()
        createdUserIds.clear()
    }

    /**
     * Build a PATCH operation payload.
     */
    protected Map buildPatchOp(List<Map> operations) {
        return [
            schemas   : [PATCH_OP_SCHEMA],
            Operations: operations
        ]
    }

    /**
     * Assert that a PATCH response conforms to RFC 7644 §3.5.2:
     * When no attributes/excludedAttributes projection is requested,
     * the server MAY return 200 (OK) with updated resource representation or 204 (No Content).
     */
    protected void assertPatchSuccess(Response response) {
        assert response.statusCode() in [200, 204] :
            "Expected HTTP 200 or 204 for unprojected PATCH response, but got ${response.statusCode()} (RFC 7644 §3.5.2)"
        if (response.statusCode() == 200) {
            assert response.body().asString()?.trim() :
                "PATCH 200 OK response MUST contain updated resource representation in body (RFC 7644 §3.5.2)"
        }
    }

    /**
     * Resolve resource representation after an unprojected PATCH response (RFC 7644 §3.5.2).
     * If response is 200 OK, returns response.
     * If response is 204 No Content, issues a GET to the specified resourcePath and returns that Response.
     */
    protected Response resolvePatchRepresentation(Response patchResponse, String resourcePath) {
        assert patchResponse.statusCode() in [200, 204] :
            "Expected HTTP 200 or 204 for PATCH, but got ${patchResponse.statusCode()} (RFC 7644 §3.5.2)"
        if (patchResponse.statusCode() == 200) {
            return patchResponse
        }
        return scimRequestQuiet().get(resourcePath)
    }

    /**
     * Assert standard SCIM error response body structure.
     * RFC 7644 §3.12:
     * - HTTP status code matches expectedStatus
     * - schemas MUST contain "urn:ietf:params:scim:api:messages:2.0:Error"
     * - status attribute MUST match HTTP status code as a JSON String
     * - When expectedScimTypes varargs are provided, scimType MUST be non-null and match one of them.
     */
    protected void assertScimError(Response response, int expectedStatus, String... expectedScimTypes) {
        assert response.statusCode() == expectedStatus :
            "HTTP status ${response.statusCode()} != expected ${expectedStatus}"
        String rawBody = response.body()?.asString()
        assert rawBody != null && !rawBody.isBlank() :
            "Expected SCIM Error JSON body for HTTP ${expectedStatus}, but response body was empty (RFC 7644 §3.12)"
        def json
        def parsedRoot
        try {
            json = response.jsonPath()
            parsedRoot = json.get("")
        } catch (Exception e) {
            assert false :
                "Expected valid SCIM Error JSON body for HTTP ${expectedStatus}, but failed to parse JSON (${e.class.simpleName}: ${e.message}). Body: ${rawBody.take(200)} (RFC 7644 §3.12)"
        }
        assert parsedRoot instanceof Map :
            "Expected SCIM Error JSON object for HTTP ${expectedStatus}, but got ${parsedRoot?.getClass()?.simpleName}: ${rawBody.take(200)} (RFC 7644 §3.12)"
        def schemas = json.getList("schemas")
        assert schemas != null && schemas.contains(ERROR_SCHEMA) :
            "Response schemas ${schemas} must contain ${ERROR_SCHEMA} (RFC 7644 §3.12)"
        def rawStatus = json.get("status")
        assert rawStatus instanceof String :
            "SCIM error status attribute '${rawStatus}' must be a JSON String, but was ${rawStatus?.getClass()?.name} (RFC 7644 §3.12)"
        assert rawStatus == expectedStatus as String :
            "SCIM error status attribute '${rawStatus}' must equal '${expectedStatus}' (RFC 7644 §3.12)"
        if (expectedScimTypes != null && expectedScimTypes.length > 0) {
            assertScimType(response, expectedScimTypes)
        }
    }

    /**
     * Assert required SCIM detail error keyword(s) per RFC 7644 §3.12.
     * scimType MUST be non-null, non-blank, and match one of expectedScimTypes.
     */
    protected void assertScimType(Response response, String... expectedScimTypes) {
        List<String> expected = expectedScimTypes as List<String>
        String scimType = response.jsonPath().getString("scimType")
        assert scimType != null && !scimType.isBlank() :
            "Required scimType is missing; expected one of ${expected} (RFC 7644 §3.12)"
        assert expected.contains(scimType) :
            "Expected scimType one of ${expected} but got '${scimType}' (RFC 7644 §3.12)"
    }

    /**
     * Assert optional SCIM detail error keyword(s) per RFC 7644 §3.12.
     * When present, scimType must match one of allowedScimTypes. When omitted, check passes.
     */
    protected void assertOptionalScimType(Response response, String... allowedScimTypes) {
        List<String> allowed = allowedScimTypes as List<String>
        String scimType = response.jsonPath().getString("scimType")
        if (scimType != null && !scimType.isBlank()) {
            assert allowed.contains(scimType) :
                "Expected scimType one of ${allowed} or omitted, but got '${scimType}' (RFC 7644 §3.12)"
        }
    }

    /**
     * Assert standard SCIM error with optional scimType per RFC 7644 §3.12.
     * When allowedScimTypes are specified, scimType MAY be omitted or MUST match one of allowedScimTypes.
     */
    protected void assertScimErrorOptionalType(Response response, int expectedStatus, String... allowedScimTypes) {
        assertScimError(response, expectedStatus)
        if (allowedScimTypes != null && allowedScimTypes.length > 0) {
            assertOptionalScimType(response, allowedScimTypes)
        }
    }

    /**
     * Common helper for generating unique tags/identifiers across specifications.
     */
    protected static String uniqueTag(String prefix = "test") {
        String token = UUID.randomUUID().toString().replace("-", "").substring(0, 8)
        return prefix ? "${prefix}_${token}" : token
    }

    protected static String uniqueTag(int length) {
        String clean = UUID.randomUUID().toString().replace("-", "")
        return length <= clean.length() ? clean.substring(0, length) : clean
    }

    protected static String uniq(String prefix = "test") {
        return uniqueTag(prefix)
    }

    /**
     * Finds a writable, top-level, single-valued attribute declared with mutability="immutable"
     * on the User or Group schema (excluding multi-valued Group.members).
     * Returns [resource: "User"|"Group", endpoint: "/Users"|"/Groups", schema: ..., name: ..., type: ...]
     * or null if the server declares none.
     */
    protected Map findSingleValuedImmutableAttribute(boolean requireOptional = false) {
        List<Map<String, String>> candidates = [
            [resource: "User", endpoint: "/Users", schema: USER_SCHEMA],
            [resource: "Group", endpoint: "/Groups", schema: GROUP_SCHEMA]
        ]
        for (Map<String, String> candidate : candidates) {
            try {
                Response response = scimRequestQuiet().get("/Schemas/${candidate.schema}")
                if (response.statusCode() != 200) {
                    continue
                }
                def attributes = response.jsonPath().get("attributes")
                if (!(attributes instanceof List)) {
                    continue
                }
                for (def attr : attributes) {
                    if (!(attr instanceof Map)) {
                        continue
                    }
                    String name = attr.name?.toString()?.trim()
                    if (!name) {
                        continue
                    }
                    String mutability = attr.mutability?.toString()?.trim()?.toLowerCase(Locale.ROOT)
                    String returned = effectiveAttrReturned(attr).trim().toLowerCase(Locale.ROOT)
                    boolean multiValued = asBoolean(attr.multiValued, false)
                    String type = attr.type?.toString()?.trim()?.toLowerCase(Locale.ROOT)
                    boolean required = asBoolean(attr.required, false)
                    if (mutability == "immutable"
                        && !multiValued
                        && !(returned in ["never", "request"])
                        && (type in ["string", "boolean", "integer"])
                        && (!requireOptional || !required)) {
                        return [
                            resource: candidate.resource,
                            endpoint: candidate.endpoint,
                            schema  : candidate.schema,
                            name    : name,
                            type    : type
                        ]
                    }
                }
            } catch (Exception ignored) {
                // Continue probing remaining candidate schemas
            }
        }
        return null
    }

    /**
     * Fetches the full /Schemas Resources list, asserting HTTP 200 and non-empty Resources.
     */
    protected List<Map> fetchSchemaResources() {
        Response r = scimRequest().get("/Schemas")
        assert r.statusCode() == 200 : "RFC 7644 4: GET /Schemas must return 200 but was ${r.statusCode()}"
        List<Map> resources = r.jsonPath().getList("Resources")
        assert resources != null && !resources.isEmpty() : "RFC 7644 4: GET /Schemas must list supported schemas"
        return resources
    }

    /**
     * Fetches a specific schema resource by URN from /Schemas.
     */
    protected Map fetchSchemaById(String schemaId, String rfcRef) {
        Map schema = fetchSchemaResources().find { it.id == schemaId }
        assert schema != null : "${rfcRef}: /Schemas must include schema ${schemaId}"
        return schema
    }

    /**
     * Flattens all top-level and nested sub-attributes across the given schema resources.
     */
    protected static List<Map> flattenSchemaAttributes(List<Map> schemas) {
        List<Map> out = []
        schemas.each { Map s -> walkSchemaAttrs(s.id as String, s.attributes as List<Map>, s.id as String, 1, out) }
        return out
    }

    private static void walkSchemaAttrs(String schemaId, List<Map> attrs, String prefix, int depth, List<Map> out) {
        attrs?.each { Map a ->
            String path = "${prefix}:${a.name}"
            out << [schema: schemaId, path: path, depth: depth, attr: a]
            if (a.subAttributes instanceof List) {
                walkSchemaAttrs(schemaId, a.subAttributes as List<Map>, path, depth + 1, out)
            }
        }
    }

    protected static Map findSchemaAttr(List<Map> attrs, String name) {
        return attrs?.find { Map a -> a.name?.toString()?.equalsIgnoreCase(name) }
    }

    protected static String effectiveAttrType(Map attr) {
        return attr.containsKey("type") ? (attr.type as String) : "string"
    }

    protected static boolean effectiveAttrMultiValued(Map attr) {
        if (!attr.containsKey("multiValued")) {
            return false
        }
        assert attr.multiValued instanceof Boolean :
            "RFC 7643 7: ${attr.name}.multiValued must be a Boolean but was ${attr.multiValued?.getClass()?.simpleName} (${attr.multiValued})"
        return attr.multiValued as Boolean
    }

    protected static String effectiveAttrMutability(Map attr) {
        return attr.containsKey("mutability") ? (attr.mutability as String) : "readWrite"
    }

    protected static String effectiveAttrReturned(Map attr) {
        return attr.containsKey("returned") ? (attr.returned as String) : "default"
    }

    protected static boolean isWritableSchemaAttr(Map attr) {
        String mut = effectiveAttrMutability(attr)
        return mut != "readOnly" && mut != "writeOnly"
    }

    protected static void assertAttrTypeAndPlurality(Map attr, String path, String expectedType, boolean expectedMultiValued, String rfcRef) {
        String actualType = effectiveAttrType(attr)
        assert actualType == expectedType :
            "${rfcRef}: ${path} must have effective type='${expectedType}' but was '${actualType}'"
        boolean actualMultiValued = effectiveAttrMultiValued(attr)
        assert actualMultiValued == expectedMultiValued :
            "${rfcRef}: ${path} must have multiValued=${expectedMultiValued} but was ${actualMultiValued}"
    }

    protected Map fetchUserDocument(String userId) {
        Response r = scimRequest().get("/Users/${userId}")
        assert r.statusCode() == 200 : "RFC 7644 3.4.1: GET /Users/${userId} must return 200 but was ${r.statusCode()}"
        return r.jsonPath().getMap("")
    }

    protected static List immutableAttrTestValues(Map attr) {
        switch (attr.type) {
            case "boolean":
                return [true, false]
            case "integer":
                return [101, 202]
            default:
                return ["imm_v1_${uniqueTag('im')}@test.com".toString(), "imm_v2_${uniqueTag('im')}@test.com".toString()]
        }
    }

    protected Response createResourceForTarget(Map attr, Map extra = [:], String groupPrefix = "res_imm_") {
        if (attr.resource == "User") {
            return createUser(extra)
        }
        Map<String, Object> overrides = new LinkedHashMap<>([
            displayName: "${groupPrefix}${uniqueTag('g')}".toString()
        ])
        if (extra != null) {
            overrides.putAll(extra)
        }
        Map<String, Object> payload = buildGroupPayload(overrides)
        Response response = scimRequestQuiet()
            .body(JsonOutput.toJson(payload))
            .post("/Groups")
        if (response.statusCode() == 201) {
            String id = response.jsonPath().getString("id")
            if (id) {
                createdGroupIds << id
            }
        }
        return response
    }

    protected Response createResourceWithTopLevelAttr(Map attr, Object value, String groupPrefix = "res_imm_") {
        return createResourceForTarget(attr, [(attr.name): value], groupPrefix)
    }

    protected Map setupImmutableResourceForPutTest() {
        Map attr = findSingleValuedImmutableAttribute()
        if (attr == null) {
            throw new TestAbortedException("Server declares no writable single-valued immutable attribute on User/Group")
        }
        List values = immutableAttrTestValues(attr)
        def v1 = values[0]
        def v2 = values[1]
        Response created = createResourceWithTopLevelAttr(attr, v1)
        assert created.statusCode() == 201 : "RFC 7644 3.3: POST ${attr.endpoint} must return 201 but was ${created.statusCode()}"
        String id = created.jsonPath().getString("id")
        Map body = scimRequest().get("${attr.endpoint}/${id}").jsonPath().getMap("")
        if (body[attr.name] != v1) {
            throw new TestAbortedException("Server did not persist client-supplied immutable ${attr.resource}.${attr.name}='${v1}' (got '${body[attr.name]}'); may be server-assigned")
        }
        return [attr: attr, id: id, v1: v1, v2: v2, body: body]
    }

    /**
     * Returns true iff the host is loopback, link-local, RFC 1918 site-local,
     * IPv6 unique-local (fc00::/7), or a local-only hostname (localhost, *.local, *.internal).
     */
    protected static boolean isLocalOrPrivateHost(String host) {
        if (host == null || host.isBlank()) {
            return false
        }
        String h = host.trim()
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1).trim()
        }
        if (h.isEmpty()) {
            return false
        }
        h = h.toLowerCase(Locale.ROOT)
        if (h == "localhost" || h.endsWith(".local") || h.endsWith(".internal")) {
            return true
        }
        try {
            InetAddress addr = InetAddress.getByName(h)
            return addr.isLoopbackAddress()
                || addr.isSiteLocalAddress()
                || addr.isLinkLocalAddress()
                || (addr instanceof Inet6Address && ((addr.address[0] & 0xfe) == 0xfc))
        } catch (UnknownHostException ignored) {
            return false
        }
    }
}
