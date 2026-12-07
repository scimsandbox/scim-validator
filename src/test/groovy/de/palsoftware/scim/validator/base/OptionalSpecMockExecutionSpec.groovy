package de.palsoftware.scim.validator.base

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import de.palsoftware.scim.validator.specs.Rfc7643GroupEnterpriseSchemaImplicitSpec
import de.palsoftware.scim.validator.specs.Rfc7643ResourceTypeSpec
import de.palsoftware.scim.validator.specs.Rfc7643SchemaCharacteristicsImplicitSpec
import de.palsoftware.scim.validator.specs.Rfc7643SchemaDefinitionSpec
import de.palsoftware.scim.validator.specs.Rfc7643UserSchemaImplicitSpec
import de.palsoftware.scim.validator.specs.Rfc7644FilteringImplicitSpec
import de.palsoftware.scim.validator.specs.Rfc7644PatchSpec
import de.palsoftware.scim.validator.specs.Rfc7644ResourcesSpec
import de.palsoftware.scim.validator.specs.Rfc7644SecuritySpec
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import io.restassured.config.SSLConfig
import org.junit.platform.engine.discovery.DiscoverySelectors
import org.junit.platform.launcher.LauncherDiscoveryRequest
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.platform.launcher.listeners.SummaryGeneratingListener
import org.junit.platform.launcher.listeners.TestExecutionSummary
import spock.lang.Specification

import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Executes conditional/optional compliance specs against lightweight in-JVM mock SCIM 2.0
 * HTTP/HTTPS servers declaring optional schema features (single-valued immutable attributes,
 * returned="request"/"never", required schemaExtensions, writable integer attributes, TLS 1.2,
 * and sensitive filter policies) not exposed by the default Go reference server.
 */
class OptionalSpecMockExecutionSpec extends Specification {

    private static final String USER_SCHEMA = "urn:ietf:params:scim:schemas:core:2.0:User"
    private static final String GROUP_SCHEMA = "urn:ietf:params:scim:schemas:core:2.0:Group"
    private static final String ENTERPRISE_SCHEMA = "urn:ietf:params:scim:schemas:extension:enterprise:2.0:User"
    private static final String REQ_EXT_SCHEMA = "urn:example:scim:ext:req:2.0:User"
    private static final String REQ_GROUP_EXT_SCHEMA = "urn:example:scim:ext:req:2.0:Group"
    private static final String LIST_SCHEMA = "urn:ietf:params:scim:api:messages:2.0:ListResponse"
    private static final String ERROR_SCHEMA = "urn:ietf:params:scim:api:messages:2.0:Error"

    private HttpServer server
    private String baseUrl
    private final Map<String, Map<String, Object>> users = new ConcurrentHashMap<>()
    private final Map<String, Map<String, Object>> groups = new ConcurrentHashMap<>()
    private final AtomicBoolean requiredExtEnabled = new AtomicBoolean(false)
    private final AtomicBoolean groupImmutableMode = new AtomicBoolean(false)
    private final AtomicBoolean extIntegerMode = new AtomicBoolean(false)
    private final AtomicBoolean serverAssignedImmutableMode = new AtomicBoolean(false)
    private final AtomicInteger groupPatchMutRejects = new AtomicInteger(0)
    private final AtomicInteger passwordFilterStatus = new AtomicInteger(403)

    def setup() {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        int port = server.address.port
        baseUrl = "http://127.0.0.1:${port}/scim/v2"
        server.createContext("/scim/v2") { HttpExchange ex -> handleRequest(ex, baseUrl) }
        server.start()
    }

    def cleanup() {
        Rfc7644SecuritySpec.tlsProbeSocketFactory = null
        ScimBaseSpec.restAssuredConfigOverride = null
        ScimBaseSpec.resetRunState()
        ScimRunContext.endRun()
        ValidatorConfiguration.clearRunOverrides()
        server?.stop(0)
        users.clear()
        groups.clear()
    }

    def "optional immutable, returned=request/never, omitted-default, and integer filter specs execute and pass against mock server"() {
        given:
        requiredExtEnabled.set(false)
        groupImmutableMode.set(false)
        extIntegerMode.set(false)
        serverAssignedImmutableMode.set(false)
        groupPatchMutRejects.set(0)
        passwordFilterStatus.set(403)

        when:
        TestExecutionSummary summary = runSpecMethods(baseUrl, [
            [Rfc7643SchemaDefinitionSpec, "RFC7643-7-031493: attributes.mutability: The attribute SHALL NOT be updated."],
            [Rfc7643SchemaCharacteristicsImplicitSpec, "RFC7643-2.2-imp-97b4cd: Attribute characteristic defaults and boolean flag types per RFC 7643 2.2"],
            [Rfc7643SchemaCharacteristicsImplicitSpec, "RFC7643-7-imp-9a1eb1: returned='request' attributes are echoed on POST, omitted on default GET, and returned when requested via attributes"],
            [Rfc7643UserSchemaImplicitSpec, "RFC7643-4.1-imp-596ef2: Declared User singular attributes match RFC 7643 4.1.1 type/plurality and writable attributes round-trip"],
            [Rfc7643UserSchemaImplicitSpec, "RFC7643-4.1.2-imp-cf40b1: Declared User multi-valued attributes match RFC 7643 4.1.2 type/plurality and writable entitlements/roles round-trip"],
            [Rfc7643GroupEnterpriseSchemaImplicitSpec, "RFC7643-4.2-imp-aace92: Group schema declares displayName as singular string and any declared members match RFC 7643 4.2 types and plurality"],
            [Rfc7643GroupEnterpriseSchemaImplicitSpec, "RFC7643-4.3-imp-13ab8c: Declared Enterprise User attributes match RFC 7643 4.3 types/plurality and writable string attributes round-trip"],
            [Rfc7644ResourcesSpec, "RFC7644-3.5.1-2e5206: immutable: If one or more values are already set for the attribute, the input value(s) MUST match,"],
            [Rfc7644ResourcesSpec, "RFC7644-3.5.1-019f75: immutable: or HTTP status code 400 SHOULD be returned with a 'scimType' error code of 'mutability'."],
            [Rfc7644PatchSpec, "RFC7644-3.5.2-0c04e7: For example, a client MUST NOT modify an attribute that has mutability 'readOnly' or 'immutable'."],
            [Rfc7644PatchSpec, "RFC7644-3.5.2-0cc87d: However, a client MAY 'add' a value to an 'immutable' attribute if the attribute had no previous value."],
            [Rfc7644FilteringImplicitSpec, "RFC7644-3.4.2.2-imp-cbe740: Ordering operators (gt, ge, lt, le) on integer attributes compare by numeric value"],
            [Rfc7644SecuritySpec, "RFC7644-7.5.2-8e40db: Servers that receive HTTP GET requests using filters that contain sensitive or confidential personal information..."]
        ])

        then:
        assert summary.failures.isEmpty() : summary.failures.collect { "${it.testIdentifier.displayName}: ${it.exception}" }.join("\n")
        summary.testsSucceededCount == 13
        summary.testsFailedCount == 0
        summary.testsAbortedCount == 0
    }

    def "Group-level immutable attribute and extension-schema integer filter branches execute cleanly"() {
        given:
        requiredExtEnabled.set(false)
        groupImmutableMode.set(true)
        extIntegerMode.set(true)
        serverAssignedImmutableMode.set(false)
        groupPatchMutRejects.set(0)
        passwordFilterStatus.set(400)

        when:
        TestExecutionSummary summary = runSpecMethods(baseUrl, [
            [Rfc7643SchemaDefinitionSpec, "RFC7643-7-031493: attributes.mutability: The attribute SHALL NOT be updated."],
            [Rfc7644FilteringImplicitSpec, "RFC7644-3.4.2.2-imp-cbe740: Ordering operators (gt, ge, lt, le) on integer attributes compare by numeric value"],
            [Rfc7644SecuritySpec, "RFC7644-7.5.2-8e40db: Servers that receive HTTP GET requests using filters that contain sensitive or confidential personal information..."]
        ])

        then:
        assert summary.failures.isEmpty() : summary.failures.collect { "${it.testIdentifier.displayName}: ${it.exception}" }.join("\n")
        summary.testsSucceededCount == 3
        summary.testsFailedCount == 0
        summary.testsAbortedCount == 0
        groupPatchMutRejects.get() == 1
    }

    def "server-assigned immutable attributes cleanly abort optional immutable specs without failing tested PATCH spec"() {
        given:
        requiredExtEnabled.set(false)
        groupImmutableMode.set(false)
        extIntegerMode.set(false)
        serverAssignedImmutableMode.set(true)

        when:
        TestExecutionSummary summary = runSpecMethods(baseUrl, [
            [Rfc7643SchemaDefinitionSpec, "RFC7643-7-031493: attributes.mutability: The attribute SHALL NOT be updated."],
            [Rfc7644ResourcesSpec, "RFC7644-3.5.1-2e5206: immutable: If one or more values are already set for the attribute, the input value(s) MUST match,"],
            [Rfc7644PatchSpec, "RFC7644-3.5.2-0c04e7: For example, a client MUST NOT modify an attribute that has mutability 'readOnly' or 'immutable'."]
        ])

        then:
        assert summary.failures.isEmpty() : summary.failures.collect { "${it.testIdentifier.displayName}: ${it.exception}" }.join("\n")
        summary.testsSucceededCount == 1
        summary.testsAbortedCount == 2
        summary.testsFailedCount == 0
    }

    def "required schemaExtensions spec RFC7643-6-88ed1f executes and passes for both User and Group ResourceTypes"() {
        given:
        requiredExtEnabled.set(true)

        when:
        TestExecutionSummary summary = runSpecMethods(baseUrl, [
            [Rfc7643ResourceTypeSpec, "RFC7643-6-88ed1f: schemaExtensions.required: If true, a resource of this type MUST include this schema extension and also..."]
        ])

        then:
        assert summary.failures.isEmpty() : summary.failures.collect { "${it.testIdentifier.displayName}: ${it.exception}" }.join("\n")
        summary.testsSucceededCount == 1
        summary.testsFailedCount == 0
        summary.testsAbortedCount == 0
    }

    def "sensitive filter spec RFC7644-7.5.2-8e40db cleanly aborts when server returns 200 without leaking password"() {
        given:
        passwordFilterStatus.set(200)

        when:
        TestExecutionSummary summary = runSpecMethods(baseUrl, [
            [Rfc7644SecuritySpec, "RFC7644-7.5.2-8e40db: Servers that receive HTTP GET requests using filters that contain sensitive or confidential personal information..."]
        ])

        then:
        summary.testsAbortedCount == 1
        summary.testsFailedCount == 0
    }

    def "TLS security specs fail (not abort) on public plain-HTTP endpoints"() {
        when:
        TestExecutionSummary summary = runSpecMethods("http://public.example.com/scim/v2", [
            [Rfc7644SecuritySpec, "RFC7644-7.2-011e97: Therefore, SCIM clients and service providers MUST require the use of a transport-layer security mechanism..."],
            [Rfc7644SecuritySpec, "RFC7644-7.2-b2c3cc: The SCIM service provider MUST support TLS 1.2 [RFC5246]"],
            [Rfc7644SecuritySpec, "RFC7644-7.4-fa50f2: As with all SCIM communications, bearer tokens and HTTP cookies MUST be exchanged using TLS."]
        ])

        then:
        summary.testsFailedCount == 3
        summary.testsAbortedCount == 0
    }

    def "TLS security specs execute and pass against a local TLS 1.2 HTTPS mock server"() {
        given:
        Path tempDir = Files.createTempDirectory("scim-tls-test")
        Path ksPath = tempDir.resolve("test-keystore.p12")
        char[] pass = "changeit".toCharArray()
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString()
        Process proc = new ProcessBuilder(
            keytool, "-genkeypair",
            "-alias", "localhost",
            "-keyalg", "RSA",
            "-keysize", "2048",
            "-validity", "1",
            "-storetype", "PKCS12",
            "-keystore", ksPath.toString(),
            "-storepass", new String(pass),
            "-dname", "CN=localhost",
            "-ext", "SAN=dns:localhost,ip:127.0.0.1"
        ).redirectErrorStream(true).start()
        String keytoolOutput = proc.inputStream.text
        assert proc.waitFor() == 0 : "keytool failed: ${keytoolOutput}"

        KeyStore ks = KeyStore.getInstance("PKCS12")
        ksPath.toFile().withInputStream { ks.load(it, pass) }

        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.defaultAlgorithm)
        kmf.init(ks, pass)
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.defaultAlgorithm)
        tmf.init(ks)

        SSLContext sslContext = SSLContext.getInstance("TLS")
        sslContext.init(kmf.keyManagers, tmf.trustManagers, null)

        HttpsServer httpsServer = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        httpsServer.setHttpsConfigurator(new HttpsConfigurator(sslContext))
        String httpsBaseUrl = "https://localhost:${httpsServer.address.port}/scim/v2"
        httpsServer.createContext("/scim/v2") { HttpExchange ex -> handleRequest(ex, httpsBaseUrl) }
        httpsServer.start()

        when:
        TestExecutionSummary summary
        try {
            Rfc7644SecuritySpec.tlsProbeSocketFactory = sslContext.socketFactory
            ScimBaseSpec.restAssuredConfigOverride = ScimBaseSpec.SCIM_REST_ASSURED_CONFIG.sslConfig(
                SSLConfig.sslConfig().trustStore(ksPath.toFile(), new String(pass)).trustStoreType("PKCS12")
            )
            summary = runSpecMethods(httpsBaseUrl, [
                [Rfc7644SecuritySpec, "RFC7644-7.2-011e97: Therefore, SCIM clients and service providers MUST require the use of a transport-layer security mechanism..."],
                [Rfc7644SecuritySpec, "RFC7644-7.2-b2c3cc: The SCIM service provider MUST support TLS 1.2 [RFC5246]"],
                [Rfc7644SecuritySpec, "RFC7644-7.4-fa50f2: As with all SCIM communications, bearer tokens and HTTP cookies MUST be exchanged using TLS."]
            ])
        } finally {
            Rfc7644SecuritySpec.tlsProbeSocketFactory = null
            ScimBaseSpec.restAssuredConfigOverride = null
            httpsServer.stop(0)
            Files.deleteIfExists(ksPath)
            Files.deleteIfExists(tempDir)
        }

        then:
        assert summary.failures.isEmpty() : summary.failures.collect { "${it.testIdentifier.displayName}: ${it.exception}" }.join("\n")
        summary.testsSucceededCount == 3
        summary.testsFailedCount == 0
        summary.testsAbortedCount == 0
    }

    def "ScimBaseSpec schema and immutable helper methods handle omitted defaults and all supported types"() {
        expect:
        ScimBaseSpec.immutableAttrTestValues([type: "boolean"]) == [true, false]
        ScimBaseSpec.immutableAttrTestValues([type: "integer"]) == [101, 202]
        ScimBaseSpec.immutableAttrTestValues([type: "string"]).size() == 2
        ScimBaseSpec.effectiveAttrType([name: "a"]) == "string"
        ScimBaseSpec.effectiveAttrType([name: "a", type: "integer"]) == "integer"
        !ScimBaseSpec.effectiveAttrMultiValued([name: "a"])
        ScimBaseSpec.effectiveAttrMultiValued([name: "a", multiValued: true])
        ScimBaseSpec.effectiveAttrMutability([name: "a"]) == "readWrite"
        ScimBaseSpec.effectiveAttrMutability([name: "a", mutability: "immutable"]) == "immutable"
        ScimBaseSpec.effectiveAttrReturned([name: "a"]) == "default"
        ScimBaseSpec.effectiveAttrReturned([name: "a", returned: "request"]) == "request"
        ScimBaseSpec.isWritableSchemaAttr([name: "a"])
        !ScimBaseSpec.isWritableSchemaAttr([name: "a", mutability: "readOnly"])
        !ScimBaseSpec.isWritableSchemaAttr([name: "a", mutability: "writeOnly"])
    }

    private static TestExecutionSummary runSpecMethods(String targetBaseUrl, List<List> classAndMethodPairs) {
        ValidatorConfiguration.useRunOverrides(targetBaseUrl, "mock-token")
        ScimBaseSpec.resetRunState()
        ScimRunContext.beginRun("mock-run-${UUID.randomUUID()}")
        try {
            def builder = LauncherDiscoveryRequestBuilder.request()
            classAndMethodPairs.each { List pair ->
                builder.selectors(DiscoverySelectors.selectMethod(pair[0] as Class<?>, pair[1] as String))
            }
            LauncherDiscoveryRequest request = builder.build()
            SummaryGeneratingListener listener = new SummaryGeneratingListener()
            LauncherFactory.create().execute(request, listener)
            return listener.summary
        } finally {
            ScimBaseSpec.resetRunState()
            ScimRunContext.endRun()
            ValidatorConfiguration.clearRunOverrides()
        }
    }

    private void handleRequest(HttpExchange ex, String activeBaseUrl) {
        String method = ex.requestMethod
        String path = ex.requestURI.path.replaceFirst("^/scim/v2", "")
        String query = ex.requestURI.rawQuery ?: ""

        if (method == "GET" && path == "/ServiceProviderConfig") {
            sendJson(ex, 200, [
                schemas              : ["urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig"],
                patch                : [supported: true],
                bulk                 : [supported: false, maxOperations: 0, maxPayloadSize: 0],
                filter               : [supported: true, maxResults: 200],
                changePassword       : [supported: false],
                sort                 : [supported: false],
                etag                 : [supported: true],
                authenticationSchemes: [[name: "Bearer", description: "Bearer", type: "oauthbearertoken"]]
            ])
            return
        }

        if (method == "GET" && (path == "/ResourceTypes" || path == "/ResourceTypes/User")) {
            List<Map> userExts = requiredExtEnabled.get()
                ? [[schema: REQ_EXT_SCHEMA, required: true], [schema: ENTERPRISE_SCHEMA, required: false]]
                : [[schema: ENTERPRISE_SCHEMA, required: false], [schema: REQ_EXT_SCHEMA, required: false]]
            List<Map> groupExts = requiredExtEnabled.get()
                ? [[schema: REQ_GROUP_EXT_SCHEMA, required: true]]
                : []
            Map userRt = [
                schemas         : ["urn:ietf:params:scim:schemas:core:2.0:ResourceType"],
                id              : "User",
                name            : "User",
                endpoint        : "/Users",
                schema          : USER_SCHEMA,
                schemaExtensions: userExts
            ]
            Map groupRt = [
                schemas         : ["urn:ietf:params:scim:schemas:core:2.0:ResourceType"],
                id              : "Group",
                name            : "Group",
                endpoint        : "/Groups",
                schema          : GROUP_SCHEMA,
                schemaExtensions: groupExts
            ]
            if (path == "/ResourceTypes/User") {
                sendJson(ex, 200, userRt)
            } else {
                sendJson(ex, 200, listResponse([userRt, groupRt]))
            }
            return
        }

        if (method == "GET" && path.startsWith("/Schemas")) {
            Map userSchema = buildUserSchema()
            Map groupSchema = buildGroupSchema()
            Map entSchema = buildEnterpriseSchema()
            Map extSchema = buildRequiredExtSchema()
            Map grpExtSchema = buildRequiredGroupExtSchema()
            if (path == "/Schemas") {
                sendJson(ex, 200, listResponse([userSchema, groupSchema, entSchema, extSchema, grpExtSchema]))
            } else if (path == "/Schemas/${USER_SCHEMA}") {
                sendJson(ex, 200, userSchema)
            } else if (path == "/Schemas/${GROUP_SCHEMA}") {
                sendJson(ex, 200, groupSchema)
            } else if (path == "/Schemas/${ENTERPRISE_SCHEMA}") {
                sendJson(ex, 200, entSchema)
            } else if (path == "/Schemas/${REQ_EXT_SCHEMA}") {
                sendJson(ex, 200, extSchema)
            } else if (path == "/Schemas/${REQ_GROUP_EXT_SCHEMA}") {
                sendJson(ex, 200, grpExtSchema)
            } else {
                sendError(ex, 404, null, "Schema not found")
            }
            return
        }

        if (method == "POST" && path == "/Users") {
            Map body = readJson(ex)
            if (requiredExtEnabled.get()) {
                List schemas = (body.schemas instanceof List) ? (body.schemas as List) : []
                Map extObj = (body[REQ_EXT_SCHEMA] instanceof Map) ? (body[REQ_EXT_SCHEMA] as Map) : null
                if (!schemas.contains(REQ_EXT_SCHEMA) || extObj == null || !extObj.orgCode) {
                    sendError(ex, 400, "invalidValue", "Required schema extension or orgCode missing")
                    return
                }
            }
            String id = UUID.randomUUID().toString()
            Map<String, Object> stored = new LinkedHashMap<>(body)
            if (serverAssignedImmutableMode.get() && stored.containsKey("employeeBadge")) {
                stored.employeeBadge = "server-assigned-${id.substring(0, 8)}".toString()
            }
            stored.schemas = body.schemas ?: [USER_SCHEMA]
            stored.id = id
            stored.meta = [
                resourceType: "User",
                created     : "2026-01-01T00:00:00Z",
                lastModified: "2026-01-01T00:00:00Z",
                location    : "${activeBaseUrl}/Users/${id}".toString(),
                version     : 'W/"1"'
            ]
            users[id] = stored
            sendJson(ex, 201, stored)
            return
        }

        if (method == "GET" && path == "/Users") {
            String filter = queryParam(query, "filter") ?: ""
            if (filter.contains("password")) {
                int st = passwordFilterStatus.get()
                if (st == 403) {
                    sendError(ex, 403, "sensitive", "Filtering on sensitive attribute is forbidden")
                } else if (st == 400) {
                    sendError(ex, 400, "invalidFilter", "Filtering on sensitive attribute is not allowed")
                } else {
                    sendJson(ex, 200, listResponse([]))
                }
                return
            }
            List<Map> matched = filterUsers(filter)
            sendJson(ex, 200, listResponse(matched.collect { projectUser(it, queryParam(query, "attributes")) }))
            return
        }

        if (path.startsWith("/Users/")) {
            String id = path.substring("/Users/".length())
            Map<String, Object> existing = users[id]
            if (existing == null) {
                sendError(ex, 404, null, "User not found")
                return
            }
            if (method == "GET") {
                sendJson(ex, 200, projectUser(existing, queryParam(query, "attributes")))
                return
            }
            if (method == "PUT") {
                Map body = readJson(ex)
                if (existing.employeeBadge != null && body.employeeBadge != existing.employeeBadge) {
                    sendError(ex, 400, "mutability", "Attribute 'employeeBadge' is immutable")
                    return
                }
                Map<String, Object> updated = new LinkedHashMap<>(body)
                updated.id = id
                updated.schemas = body.schemas ?: [USER_SCHEMA]
                updated.meta = existing.meta
                users[id] = updated
                sendJson(ex, 200, updated)
                return
            }
            if (method == "PATCH") {
                Map body = readJson(ex)
                List<Map> ops = (body.Operations as List<Map>) ?: []
                for (Map op : ops) {
                    String opName = op.op?.toString()?.toLowerCase(Locale.ROOT)
                    String p = op.path?.toString()
                    if (p == "id" || p == "meta.created" || (p == null && op.value instanceof Map && (op.value as Map).containsKey("id"))) {
                        sendError(ex, 400, "mutability", "readOnly attribute cannot be modified")
                        return
                    }
                    if (p == "employeeBadge") {
                        if (opName == "replace" || (opName == "add" && existing.employeeBadge != null && existing.employeeBadge != op.value)) {
                            sendError(ex, 400, "mutability", "Attribute 'employeeBadge' is immutable")
                            return
                        }
                        if (opName == "add") {
                            existing.employeeBadge = op.value
                        }
                    }
                }
                sendJson(ex, 200, existing)
                return
            }
            if (method == "DELETE") {
                users.remove(id)
                ex.sendResponseHeaders(204, -1)
                ex.close()
                return
            }
        }

        if (method == "POST" && path == "/Groups") {
            Map body = readJson(ex)
            if (requiredExtEnabled.get()) {
                List schemas = (body.schemas instanceof List) ? (body.schemas as List) : []
                Map extObj = (body[REQ_GROUP_EXT_SCHEMA] instanceof Map) ? (body[REQ_GROUP_EXT_SCHEMA] as Map) : null
                if (!schemas.contains(REQ_GROUP_EXT_SCHEMA) || extObj == null || !extObj.groupCode) {
                    sendError(ex, 400, "invalidValue", "Required group schema extension or groupCode missing")
                    return
                }
            }
            String id = UUID.randomUUID().toString()
            Map<String, Object> stored = new LinkedHashMap<>(body)
            stored.schemas = body.schemas ?: [GROUP_SCHEMA]
            stored.id = id
            stored.meta = [
                resourceType: "Group",
                created     : "2026-01-01T00:00:00Z",
                lastModified: "2026-01-01T00:00:00Z",
                location    : "${activeBaseUrl}/Groups/${id}".toString(),
                version     : 'W/"1"'
            ]
            groups[id] = stored
            sendJson(ex, 201, stored)
            return
        }

        if (path.startsWith("/Groups/")) {
            String id = path.substring("/Groups/".length())
            Map<String, Object> existing = groups[id]
            if (existing == null) {
                sendError(ex, 404, null, "Group not found")
                return
            }
            if (method == "GET") {
                sendJson(ex, 200, existing)
                return
            }
            if (method == "PUT") {
                Map body = readJson(ex)
                if (existing.groupBadge != null && body.groupBadge != existing.groupBadge) {
                    sendError(ex, 400, "mutability", "Attribute 'groupBadge' is immutable")
                    return
                }
                Map<String, Object> updated = new LinkedHashMap<>(body)
                updated.id = id
                updated.schemas = body.schemas ?: [GROUP_SCHEMA]
                updated.meta = existing.meta
                groups[id] = updated
                sendJson(ex, 200, updated)
                return
            }
            if (method == "PATCH") {
                Map body = readJson(ex)
                List<Map> ops = (body.Operations as List<Map>) ?: []
                for (Map op : ops) {
                    String opName = op.op?.toString()?.toLowerCase(Locale.ROOT)
                    String p = op.path?.toString()
                    if (p == "groupBadge") {
                        if (opName == "replace" || (opName == "add" && existing.groupBadge != null && existing.groupBadge != op.value)) {
                            groupPatchMutRejects.incrementAndGet()
                            sendError(ex, 400, "mutability", "Attribute 'groupBadge' is immutable")
                            return
                        }
                        if (opName == "add") {
                            existing.groupBadge = op.value
                        }
                    }
                }
                sendJson(ex, 200, existing)
                return
            }
            if (method == "DELETE") {
                groups.remove(id)
                ex.sendResponseHeaders(204, -1)
                ex.close()
                return
            }
        }

        sendError(ex, 404, null, "Not found: ${method} ${path}")
    }

    private List<Map> filterUsers(String filter) {
        Collection<Map<String, Object>> all = users.values()
        def swMatch = (filter =~ /userName sw "([^"]+)"/)
        String prefix = swMatch.find() ? swMatch.group(1) : null
        def cmpMatch = (filter =~ /(?:rankScore|extRank)\s+(gt|ge|lt|le)\s+(\d+)/)
        String op = null
        Integer threshold = null
        boolean isExt = filter.contains("extRank")
        if (cmpMatch.find()) {
            op = cmpMatch.group(1)
            threshold = Integer.parseInt(cmpMatch.group(2))
        }
        return all.findAll { Map u ->
            if (prefix != null && !(u.userName?.toString()?.startsWith(prefix))) {
                return false
            }
            if (op != null && threshold != null) {
                Object raw = isExt ? (u[REQ_EXT_SCHEMA] instanceof Map ? (u[REQ_EXT_SCHEMA] as Map).extRank : null) : u.rankScore
                if (!(raw instanceof Number)) return false
                int v = (raw as Number).intValue()
                switch (op) {
                    case "gt": return v > threshold
                    case "ge": return v >= threshold
                    case "lt": return v < threshold
                    case "le": return v <= threshold
                }
            }
            return true
        } as List<Map>
    }

    private static Map projectUser(Map<String, Object> user, String attributesParam) {
        Map copy = new LinkedHashMap(user)
        Set<String> requested = (attributesParam ?: "").split(",").collect { it.trim() }.findAll { it } as Set<String>
        ["requestOnlyNote", "title", "entitlements"].each { String attr ->
            if (!requested.contains(attr)) {
                copy.remove(attr)
            }
        }
        ["userType", "roles"].each { String attr ->
            copy.remove(attr)
        }
        if (copy[ENTERPRISE_SCHEMA] instanceof Map) {
            Map entCopy = new LinkedHashMap(copy[ENTERPRISE_SCHEMA] as Map)
            if (!requested.contains("${ENTERPRISE_SCHEMA}:costCenter".toString()) && !requested.contains("costCenter")) {
                entCopy.remove("costCenter")
            }
            entCopy.remove("division")
            copy[ENTERPRISE_SCHEMA] = entCopy
        }
        return copy
    }

    private Map buildUserSchema() {
        List<Map> attrs = [
            [name: "userName", type: "string", multiValued: false, required: true, caseExact: false, mutability: "readWrite", returned: "default", uniqueness: "server"],
            [name: "displayName", type: "string", multiValued: false, required: false],
            [name: "requestOnlyNote", type: "string", multiValued: false, required: false, mutability: "readWrite", returned: "request", uniqueness: "none"],
            [name: "active", type: "boolean", multiValued: false, required: false, mutability: "readWrite", returned: "default", uniqueness: "none"],
            [name: "title", type: "string", multiValued: false, required: false, mutability: "readWrite", returned: "request", uniqueness: "none"],
            [name: "userType", type: "string", multiValued: false, required: false, mutability: "readWrite", returned: "never", uniqueness: "none"],
            [
                name         : "entitlements",
                type         : "complex",
                multiValued  : true,
                required     : false,
                mutability   : "readWrite",
                returned     : "request",
                subAttributes: [
                    [name: "value", type: "string", multiValued: false, mutability: "readWrite", returned: "default"],
                    [name: "type", type: "string", multiValued: false, mutability: "readWrite", returned: "default"],
                    [name: "primary", type: "boolean", multiValued: false, mutability: "readWrite", returned: "default"]
                ]
            ],
            [
                name         : "roles",
                type         : "complex",
                multiValued  : true,
                required     : false,
                mutability   : "readWrite",
                returned     : "never",
                subAttributes: [
                    [name: "value", type: "string", multiValued: false, mutability: "readWrite", returned: "default"]
                ]
            ]
        ]
        if (!groupImmutableMode.get()) {
            attrs << [name: "secretImmutable", type: "string", multiValued: false, required: false, mutability: "immutable", returned: "never", uniqueness: "none"]
            attrs << [name: "employeeBadge", type: "string", multiValued: false, required: false, mutability: "immutable", returned: "default", uniqueness: "none"]
        }
        if (!extIntegerMode.get()) {
            attrs << [name: "rankScore", type: "integer", multiValued: false, required: false, mutability: "readWrite", returned: "default", uniqueness: "none"]
        }
        return [
            schemas   : ["urn:ietf:params:scim:schemas:core:2.0:Schema"],
            id        : USER_SCHEMA,
            name      : "User",
            attributes: attrs
        ]
    }

    private Map buildGroupSchema() {
        List<Map> attrs = [
            [name: "displayName", type: "string", multiValued: false, required: true, mutability: "readWrite", returned: "default", uniqueness: "none"]
        ]
        if (groupImmutableMode.get()) {
            attrs << [name: "groupBadge", type: "string", multiValued: false, required: false, mutability: "immutable", returned: "default", uniqueness: "none"]
        }
        return [
            schemas   : ["urn:ietf:params:scim:schemas:core:2.0:Schema"],
            id        : GROUP_SCHEMA,
            name      : "Group",
            attributes: attrs
        ]
    }

    private static Map buildEnterpriseSchema() {
        return [
            schemas   : ["urn:ietf:params:scim:schemas:core:2.0:Schema"],
            id        : ENTERPRISE_SCHEMA,
            name      : "EnterpriseUser",
            attributes: [
                [name: "employeeNumber", type: "string", multiValued: false, required: false, mutability: "readWrite", returned: "default", uniqueness: "none"],
                [name: "costCenter", type: "string", multiValued: false, required: false, mutability: "readWrite", returned: "request", uniqueness: "none"],
                [name: "division", type: "string", multiValued: false, required: false, mutability: "readWrite", returned: "never", uniqueness: "none"]
            ]
        ]
    }

    private Map buildRequiredExtSchema() {
        List<Map> attrs = [
            [name: "orgCode", type: "string", multiValued: false, required: true, mutability: "readWrite", returned: "default", uniqueness: "none"]
        ]
        if (extIntegerMode.get()) {
            attrs << [name: "extRank", type: "integer", multiValued: false, required: false, mutability: "readWrite", returned: "default", uniqueness: "none"]
        }
        return [
            schemas   : ["urn:ietf:params:scim:schemas:core:2.0:Schema"],
            id        : REQ_EXT_SCHEMA,
            name      : "RequiredExt",
            attributes: attrs
        ]
    }

    private static Map buildRequiredGroupExtSchema() {
        return [
            schemas   : ["urn:ietf:params:scim:schemas:core:2.0:Schema"],
            id        : REQ_GROUP_EXT_SCHEMA,
            name      : "RequiredGroupExt",
            attributes: [
                [name: "groupCode", type: "string", multiValued: false, required: true, mutability: "readWrite", returned: "default", uniqueness: "none"]
            ]
        ]
    }

    private static Map listResponse(List<Map> resources) {
        return [
            schemas     : [LIST_SCHEMA],
            totalResults: resources.size(),
            startIndex  : 1,
            itemsPerPage: resources.size(),
            Resources   : resources
        ]
    }

    private static Map readJson(HttpExchange ex) {
        String raw = new String(ex.requestBody.readAllBytes(), StandardCharsets.UTF_8)
        return raw ? (new JsonSlurper().parseText(raw) as Map) : [:]
    }

    private static String queryParam(String rawQuery, String key) {
        if (!rawQuery) return null
        for (String pair : rawQuery.split("&")) {
            int idx = pair.indexOf("=")
            if (idx > 0) {
                String k = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8)
                if (k == key) {
                    return URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8)
                }
            }
        }
        return null
    }

    private static void sendError(HttpExchange ex, int status, String scimType, String detail) {
        Map body = [schemas: [ERROR_SCHEMA], status: status.toString(), detail: detail]
        if (scimType) body.scimType = scimType
        sendJson(ex, status, body)
    }

    private static void sendJson(HttpExchange ex, int status, Map body) {
        byte[] bytes = JsonOutput.toJson(body).getBytes(StandardCharsets.UTF_8)
        ex.responseHeaders.set("Content-Type", "application/scim+json")
        ex.sendResponseHeaders(status, bytes.length)
        ex.responseBody.write(bytes)
        ex.close()
    }
}
