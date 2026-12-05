package de.palsoftware.scim.validator.base

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import de.palsoftware.scim.validator.specs.Rfc9967SecuritySpec
import groovy.json.JsonOutput
import org.junit.platform.engine.discovery.DiscoverySelectors
import org.junit.platform.launcher.LauncherDiscoveryRequest
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.platform.launcher.listeners.SummaryGeneratingListener
import org.junit.platform.launcher.listeners.TestExecutionSummary
import spock.lang.Specification

import java.nio.charset.StandardCharsets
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

    private static TestExecutionSummary runFeature(String targetBaseUrl) {
        ScimBaseSpec.resetRunState()
        ValidatorConfiguration.useRunOverrides(targetBaseUrl, VALID_TOKEN)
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
                bulk                 : [supported: false, maxOperations: 0, maxPayloadSize: 0],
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
            if (attempt == 1) {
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

        if (method == "GET" && path == "/Users") {
            sendJson(ex, 200, [
                schemas     : ["urn:ietf:params:scim:api:messages:2.0:ListResponse"],
                totalResults: 0,
                startIndex  : 1,
                itemsPerPage: 0,
                Resources   : []
            ])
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
}
