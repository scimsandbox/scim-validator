package de.palsoftware.scim.validator.base

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import de.palsoftware.scim.validator.specs.Rfc9967SecuritySpec
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import io.restassured.response.Response
import org.junit.platform.engine.discovery.DiscoverySelectors
import org.junit.platform.launcher.LauncherDiscoveryRequest
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.platform.launcher.listeners.SummaryGeneratingListener
import org.junit.platform.launcher.listeners.TestExecutionSummary
import spock.lang.Specification

import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression tests for RFC 9967 security specs when an asynchronous completion event
 * is not immediately ready on the first GET to Location.
 */
class Rfc9967SecurityPollingSpec extends Specification {

    private static final String VALID_TOKEN = "mock-token"
    private static final String FEATURE_NAME =
        "RFC9967-5-e3dca4: To mitigate this, access to event recovery and forwarding MUST be limited to the parties needed to support..."

    private HttpServer server
    private String baseUrl
    private final AtomicInteger authorizedEventGets = new AtomicInteger(0)
    private final AtomicInteger bulkOpGets = new AtomicInteger(0)
    private final AtomicInteger userPollGets = new AtomicInteger(0)
    private final AtomicBoolean neverReadyMode = new AtomicBoolean(false)
    private final AtomicBoolean userAppearMode = new AtomicBoolean(false)
    private final List<String> deletedGroupIds = new CopyOnWriteArrayList<>()
    private final List<String> deletedUserIds = new CopyOnWriteArrayList<>()
    private volatile String createdBulkGroupDisplayName = null
    private volatile String createdBulkUserName = null

    def setup() {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        baseUrl = "http://127.0.0.1:${server.address.port}/scim/v2"
        server.createContext("/scim/v2") { HttpExchange ex -> handleRequest(ex) }
        server.start()
    }

    def cleanup() {
        ScimBaseSpec.resetRunState()
        ScimRunContext.endRun()
        ValidatorConfiguration.clearRunOverrides()
        server?.stop(0)
        deletedGroupIds.clear()
        deletedUserIds.clear()
        createdBulkGroupDisplayName = null
        createdBulkUserName = null
        neverReadyMode.set(false)
        userAppearMode.set(false)
    }

    def "RFC9967-5-e3dca4 polls Location through 202 Accepted until the completion event returns 200"() {
        given:
        authorizedEventGets.set(0)

        when:
        TestExecutionSummary summary = runFeature(baseUrl)

        then:
        assert summary.failures.isEmpty() : summary.failures.collect { "${it.testIdentifier.displayName}: ${it.exception}" }.join("\n")
        summary.testsSucceededCount == 1
        summary.testsFailedCount == 0
        summary.testsAbortedCount == 0
        authorizedEventGets.get() == 2
    }

    def "asyncBulk(true) returning 202 tracks asyncGroupDisplayNames and cleanupSpec deletes created group and users"() {
        given:
        bulkOpGets.set(0)
        usePollOverrides(baseUrl, 500, 20)
        ScimBaseSpec.resetRunState()

        when:
        TestExecutionSummary summary = runSpecClass(AsyncBulkCleanupProbe)

        then:
        assert summary.failures.isEmpty() : summary.failures.collect { "${it.testIdentifier.displayName}: ${it.exception}" }.join("\n")
        summary.testsSucceededCount == 1
        summary.testsFailedCount == 0
        bulkOpGets.get() == 3
        deletedGroupIds == ["grp-async-1"]
        deletedUserIds == ["usr-async-1"]
    }

    def "configurable polling fails with descriptive timeout message on getLocation and bulkOperationSet and returns null on findUserId"() {
        given:
        neverReadyMode.set(true)
        userPollGets.set(0)
        usePollOverrides(baseUrl, 60, 20)
        ScimBaseSpec.resetRunState()
        PollingTimeoutProbe.onUserAppearSwitch = {
            userAppearMode.set(true)
            usePollOverrides(baseUrl, 500, 15)
        }

        when:
        TestExecutionSummary summary = runSpecClass(PollingTimeoutProbe)

        then:
        assert summary.failures.isEmpty() : summary.failures.collect { "${it.testIdentifier.displayName}: ${it.exception}" }.join("\n")
        summary.testsSucceededCount == 1
        summary.testsFailedCount == 0
        userPollGets.get() == 2
        deletedUserIds.contains("usr-appeared-1")

        cleanup:
        PollingTimeoutProbe.onUserAppearSwitch = null
    }

    private static TestExecutionSummary runSpecClass(Class<?> specClass) {
        ScimRunContext.beginRun("rfc9967-probe-${UUID.randomUUID()}")
        try {
            LauncherDiscoveryRequest request = LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectClass(specClass))
                .build()
            SummaryGeneratingListener listener = new SummaryGeneratingListener()
            LauncherFactory.create().execute(request, listener)
            return listener.summary
        } finally {
            ScimBaseSpec.resetRunState()
            ScimRunContext.endRun()
            ValidatorConfiguration.clearRunOverrides()
        }
    }

    private static void usePollOverrides(String targetBaseUrl, int timeoutMs, int intervalMs) {
        ValidatorConfiguration.clearRunOverrides()
        ValidatorConfiguration.Config base = ValidatorConfiguration.current()
        def field = ValidatorConfiguration.class.getDeclaredField("CURRENT_OVERRIDE")
        field.setAccessible(true)
        InheritableThreadLocal<ValidatorConfiguration.Config> currentOverride =
            (InheritableThreadLocal<ValidatorConfiguration.Config>) field.get(null)
        currentOverride.set(new ValidatorConfiguration.Config(
            targetBaseUrl,
            base.apiUrl,
            base.workspaceId,
            VALID_TOKEN,
            base.testcontainersEnabled,
            base.postgresImage,
            base.initImage,
            base.apiImage,
            base.postgres,
            base.api,
            base.httpRetry,
            new ValidatorConfiguration.Rfc9967PollConfig(timeoutMs, intervalMs)
        ))
    }

    private static TestExecutionSummary runFeature(String targetBaseUrl) {
        ValidatorConfiguration.useRunOverrides(targetBaseUrl, VALID_TOKEN)
        ScimBaseSpec.resetRunState()
        ScimRunContext.beginRun("rfc9967-poll-run-${UUID.randomUUID()}")
        try {
            LauncherDiscoveryRequest request = LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectMethod(Rfc9967SecuritySpec, FEATURE_NAME))
                .build()
            SummaryGeneratingListener listener = new SummaryGeneratingListener()
            LauncherFactory.create().execute(request, listener)
            return listener.summary
        } finally {
            ScimBaseSpec.resetRunState()
            ScimRunContext.endRun()
            ValidatorConfiguration.clearRunOverrides()
        }
    }

    private void handleRequest(HttpExchange ex) {
        String method = ex.requestMethod
        String path = ex.requestURI.path.replaceFirst("^/scim/v2", "")
        String auth = ex.requestHeaders.getFirst("Authorization")

        if (method == "GET" && path == "/ServiceProviderConfig") {
            sendJson(ex, 200, [
                schemas              : ["urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig"],
                patch                : [supported: false],
                bulk                 : [supported: true, maxOperations: 100, maxPayloadSize: 1048576],
                filter               : [supported: true, maxResults: 200],
                changePassword       : [supported: false],
                sort                 : [supported: false],
                etag                 : [supported: false],
                securityEvents       : [supported: true, asyncRequest: "request"],
                authenticationSchemes: [[name: "Bearer", description: "Bearer", type: "oauthbearertoken"]]
            ])
            return
        }

        if (method == "POST" && path == "/Users") {
            ex.responseHeaders.set("Location", "/scim/v2/Events/txn-1")
            ex.responseHeaders.set("Set-Txn", "txn-1")
            ex.sendResponseHeaders(202, -1)
            ex.close()
            return
        }

        if (method == "POST" && path == "/Bulk") {
            String raw = new String(ex.requestBody.readAllBytes(), StandardCharsets.UTF_8)
            Map body = new JsonSlurper().parseText(raw) as Map
            List<Map> ops = (body.Operations as List<Map>) ?: []
            Map grpOp = ops.find { it.path == "/Groups" }
            Map usrOp = ops.find { it.path == "/Users" }
            if (grpOp?.data instanceof Map) {
                createdBulkGroupDisplayName = (grpOp.data as Map).displayName as String
            }
            if (usrOp?.data instanceof Map) {
                createdBulkUserName = (usrOp.data as Map).userName as String
            }
            ex.responseHeaders.set("Location", "/scim/v2/Events/bulk-txn-1")
            ex.responseHeaders.set("Set-Txn", "bulk-txn-1")
            ex.sendResponseHeaders(202, -1)
            ex.close()
            return
        }

        if (method == "GET" && path == "/Events/bulk-txn-1:0") {
            int attempt = bulkOpGets.incrementAndGet()
            if (neverReadyMode.get() || attempt == 1) {
                ex.sendResponseHeaders(404, -1)
                ex.close()
                return
            }
            if (attempt == 2) {
                ex.sendResponseHeaders(202, -1)
                ex.close()
                return
            }
            sendJson(ex, 200, [
                jti   : "evt-bulk-0",
                iat   : 1700000000L,
                iss   : baseUrl,
                txn   : "bulk-txn-1:0",
                events: [
                    "urn:ietf:params:scim:event:misc:asyncresp": [status: 201]
                ]
            ])
            return
        }

        if (method == "GET" && path == "/Events/txn-1") {
            if (auth != "Bearer ${VALID_TOKEN}") {
                ex.responseHeaders.set("WWW-Authenticate", 'Bearer realm="scim"')
                sendJson(ex, 401, [
                    schemas: ["urn:ietf:params:scim:api:messages:2.0:Error"],
                    status : "401",
                    detail : "Unauthorized"
                ])
                return
            }
            int attempt = authorizedEventGets.incrementAndGet()
            if (neverReadyMode.get() || attempt == 1) {
                ex.sendResponseHeaders(202, -1)
                ex.close()
                return
            }
            sendJson(ex, 200, [
                jti   : "evt-1",
                iat   : 1700000000L,
                iss   : baseUrl,
                txn   : "txn-1",
                events: [
                    "urn:ietf:params:scim:event:misc:asyncresp": [status: 201]
                ]
            ])
            return
        }

        if (method == "GET" && path == "/Groups") {
            String query = URLDecoder.decode(ex.requestURI.rawQuery ?: "", StandardCharsets.UTF_8)
            List<Map> resources = []
            if (createdBulkGroupDisplayName && query.contains(createdBulkGroupDisplayName)) {
                resources << [id: "grp-async-1", displayName: createdBulkGroupDisplayName]
            }
            sendJson(ex, 200, [
                schemas     : ["urn:ietf:params:scim:api:messages:2.0:ListResponse"],
                totalResults: resources.size(),
                startIndex  : 1,
                itemsPerPage: resources.size(),
                Resources   : resources
            ])
            return
        }

        if (method == "DELETE" && path.startsWith("/Groups/")) {
            deletedGroupIds << path.substring("/Groups/".length())
            ex.sendResponseHeaders(204, -1)
            ex.close()
            return
        }

        if (method == "GET" && path == "/Users") {
            String query = URLDecoder.decode(ex.requestURI.rawQuery ?: "", StandardCharsets.UTF_8)
            List<Map> resources = []
            if (userAppearMode.get() && query.contains("eventually-appears")) {
                if (userPollGets.incrementAndGet() >= 2) {
                    resources << [id: "usr-appeared-1", userName: "eventually-appears"]
                }
            } else if (createdBulkUserName && query.contains(createdBulkUserName)) {
                resources << [id: "usr-async-1", userName: createdBulkUserName]
            }
            sendJson(ex, 200, [
                schemas     : ["urn:ietf:params:scim:api:messages:2.0:ListResponse"],
                totalResults: resources.size(),
                startIndex  : 1,
                itemsPerPage: resources.size(),
                Resources   : resources
            ])
            return
        }

        if (method == "DELETE" && path.startsWith("/Users/")) {
            deletedUserIds << path.substring("/Users/".length())
            ex.sendResponseHeaders(204, -1)
            ex.close()
            return
        }

        sendJson(ex, 404, [
            schemas: ["urn:ietf:params:scim:api:messages:2.0:Error"],
            status : "404",
            detail : "Not found: ${method} ${path}"
        ])
    }

    private static void sendJson(HttpExchange ex, int status, Map body) {
        byte[] bytes = JsonOutput.toJson(body).getBytes(StandardCharsets.UTF_8)
        ex.responseHeaders.set("Content-Type", "application/scim+json")
        ex.sendResponseHeaders(status, bytes.length)
        ex.responseBody.write(bytes)
        ex.close()
    }

    static class AsyncBulkCleanupProbe extends Rfc9967BaseSpec {
        def "tracks async 202 bulk group and polls operation event"() {
            when:
            Map bulk = asyncBulk(true)
            Map claims = bulkOperationSet(bulk, 0)

            then:
            !bulk.synchronous
            bulk.txn == "bulk-txn-1"
            asyncGroupDisplayNames.size() == 1
            asyncGroupDisplayNames[0].startsWith("w9967_grp_")
            asyncUserNames.size() == 2
            claims != null
            claims.txn == "bulk-txn-1:0"
        }
    }

    static class PollingTimeoutProbe extends Rfc9967BaseSpec {
        static Closure onUserAppearSwitch

        def "verifies configurable timeout and polling behavior across getLocation, bulkOperationSet, and findUserId"() {
            when:
            Response accepted = asyncRequest("POST", "/Users", [schemas: [USER_SCHEMA], userName: uniqueUserName()])
            getLocation(accepted)

            then:
            AssertionError locErr = thrown()
            locErr.message =~ /Timed out after \d+ms \(poll timeout 60ms\)/
            locErr.message.contains("SCIM_RFC9967_POLL_TIMEOUT_MS")

            when:
            Map bulk = asyncBulk(false)
            bulkOperationSet(bulk, 0)

            then:
            AssertionError bulkErr = thrown()
            bulkErr.message =~ /Timed out after \d+ms \(poll timeout 60ms\)/
            bulkErr.message.contains("bulk operation event #0")

            when:
            String missingId = findUserId("never-appears")

            then:
            missingId == null

            when:
            onUserAppearSwitch?.call()
            String foundId = findUserId("eventually-appears")

            then:
            foundId == "usr-appeared-1"
            createdUserIds.contains("usr-appeared-1")
        }
    }
}
