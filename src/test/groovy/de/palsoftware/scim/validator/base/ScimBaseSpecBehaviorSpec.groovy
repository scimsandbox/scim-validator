package de.palsoftware.scim.validator.base

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import io.restassured.RestAssured
import io.restassured.config.RestAssuredConfig
import io.restassured.config.SSLConfig
import io.restassured.response.Response
import io.restassured.specification.FilterableRequestSpecification
import org.junit.platform.engine.discovery.DiscoverySelectors
import org.junit.platform.launcher.LauncherDiscoveryRequest
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.platform.launcher.listeners.SummaryGeneratingListener
import org.junit.platform.launcher.listeners.TestExecutionSummary
import spock.lang.Specification

import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference

class ScimBaseSpecBehaviorSpec extends Specification {

    def cleanup() {
        ScimBaseSpec.restAssuredConfigOverride = null
        ScimBaseSpec.resetRunState()
        ValidatorConfiguration.clearRunOverrides()
    }

    def "pure static helpers work with no target configured and testcontainers disabled without triggering bootstrap"() {
        given:
        setCustomConfigOverride(new ValidatorConfiguration.Config(
            "",
            "http://localhost:8080",
            "",
            "",
            false,
            "postgres:17-alpine3.23",
            "init:test",
            "api:test",
            new ValidatorConfiguration.PostgresConfig("pg", "db", "u", "p"),
            new ValidatorConfiguration.ApiConfig(8080, false)
        ))
        ScimBaseSpec.resetRunState()

        expect:
        ScimBaseSpec.isWritableSchemaAttr([name: "displayName"])
        !ScimBaseSpec.isWritableSchemaAttr([name: "id", mutability: "readOnly"])
        ScimBaseSpec.isLocalOrPrivateHost("127.0.0.1")
        !ScimBaseSpec.isLocalOrPrivateHost("8.8.8.8")
        ScimBaseSpec.effectiveAttrType([name: "a"]) == "string"

        when: "runtime state is lazily accessed with no target configured and testcontainers disabled"
        ScimBaseSpec.getBASE_URL()

        then: "lazy initialization fails only when runtime state is actually requested"
        IllegalStateException ex = thrown()
        ex.message.contains("No SCIM validator target configured")
    }

    def "ScimRuntimeConfiguration.forBaseUrl and ScimBootstrapProvider.close work cleanly with ScimBaseSpec"() {
        given:
        ScimRuntimeConfiguration baseUrlCfg = ScimRuntimeConfiguration.forBaseUrl("https://scim.example.test/custom/v2/", "tok-base")
        ScimRuntimeConfiguration rootOnlyCfg = ScimRuntimeConfiguration.forBaseUrl("https://scim.example.test", "tok-root")
        ScimRuntimeConfiguration legacyCfg = new ScimRuntimeConfiguration("http://localhost:8080/", "ws-42", "tok-ws")
        ScimBootstrapProvider provider = { -> baseUrlCfg } as ScimBootstrapProvider

        expect:
        baseUrlCfg.baseUrl == "https://scim.example.test/custom/v2/"
        baseUrlCfg.authToken == "tok-base"
        baseUrlCfg.apiUrl == null
        baseUrlCfg.workspaceId == null
        provider instanceof AutoCloseable

        when: "provider is used in try-with-resources with default no-op close()"
        ScimRuntimeConfiguration fromProvider
        try (ScimBootstrapProvider p = provider) {
            fromProvider = p.bootstrap()
        }
        ScimBaseSpec.RuntimeState baseState = new ScimBaseSpec.RuntimeState()
        TestBehaviorHarness.applyConfig(baseState, fromProvider)

        ScimBaseSpec.RuntimeState rootState = new ScimBaseSpec.RuntimeState()
        TestBehaviorHarness.applyConfig(rootState, rootOnlyCfg)

        ScimBaseSpec.RuntimeState legacyState = new ScimBaseSpec.RuntimeState()
        TestBehaviorHarness.applyConfig(legacyState, legacyCfg)

        then:
        baseState.configured
        baseState.scimApiUrl == "https://scim.example.test"
        baseState.basePath == "/custom/v2"
        baseState.baseUrl == "https://scim.example.test/custom/v2"
        baseState.authToken == "tok-base"

        rootState.configured
        rootState.scimApiUrl == "https://scim.example.test"
        rootState.basePath == "/"
        rootState.baseUrl == "https://scim.example.test"

        legacyState.configured
        legacyState.scimApiUrl == "http://localhost:8080"
        legacyState.basePath == "/ws/ws-42/scim/v2"
        legacyState.baseUrl == "http://localhost:8080/ws/ws-42/scim/v2"
        legacyState.workspaceId == "ws-42"

        when: "null runtime configuration is rejected"
        TestBehaviorHarness.applyConfig(new ScimBaseSpec.RuntimeState(), null)

        then:
        thrown(IllegalStateException)

        when: "blank authToken in runtime configuration is rejected"
        TestBehaviorHarness.applyConfig(new ScimBaseSpec.RuntimeState(), ScimRuntimeConfiguration.forBaseUrl("https://scim.example.test/v2", " "))

        then:
        thrown(IllegalStateException)

        when: "blank workspaceId in derived apiUrl runtime configuration is rejected"
        TestBehaviorHarness.applyConfig(new ScimBaseSpec.RuntimeState(), new ScimRuntimeConfiguration("http://localhost:8080", " ", "tok-ws"))

        then:
        IllegalStateException wsEx = thrown()
        wsEx.message.contains("workspaceId")

        when: "invalid SPI baseUrl reports ScimBootstrapProvider.baseUrl rather than SCIM_BASE_URL"
        TestBehaviorHarness.applyConfig(new ScimBaseSpec.RuntimeState(), ScimRuntimeConfiguration.forBaseUrl("ftp://invalid", "tok"))

        then:
        IllegalArgumentException baseUrlEx = thrown()
        baseUrlEx.message.contains("ScimBootstrapProvider.baseUrl")
        !baseUrlEx.message.contains("SCIM_BASE_URL")

        when: "invalid SPI apiUrl reports ScimBootstrapProvider.apiUrl rather than SCIM_API_URL"
        TestBehaviorHarness.applyConfig(new ScimBaseSpec.RuntimeState(), new ScimRuntimeConfiguration("ftp://invalid", "ws-1", "tok"))

        then:
        IllegalArgumentException apiUrlEx = thrown()
        apiUrlEx.message.contains("ScimBootstrapProvider.apiUrl")
        !apiUrlEx.message.contains("SCIM_API_URL")
    }

    def "bootstrapped ScimBootstrapProvider instances are retained, deduplicated, closed on shutdown, and isolate close failures"() {
        given:
        def lockField = ScimBaseSpec.class.getDeclaredField("BOOTSTRAP_SHUTDOWN_LOCK")
        lockField.setAccessible(true)
        Object shutdownLock = lockField.get(null)
        def providersField = ScimBaseSpec.class.getDeclaredField("REGISTERED_BOOTSTRAP_PROVIDERS")
        providersField.setAccessible(true)
        List<ScimBootstrapProvider> registeredProviders = (List<ScimBootstrapProvider>) providersField.get(null)
        List<ScimBootstrapProvider> savedProviders
        synchronized (shutdownLock) {
            savedProviders = new ArrayList<>(registeredProviders)
            registeredProviders.clear()
        }

        List<String> closedEvents = []
        ScimBootstrapProvider first = new ScimBootstrapProvider() {
            @Override
            ScimRuntimeConfiguration bootstrap() {
                return ScimRuntimeConfiguration.forBaseUrl("https://first.example.test/scim/v2", "tok")
            }

            @Override
            void close() {
                closedEvents << "first"
            }
        }
        ScimBootstrapProvider failing = new ScimBootstrapProvider() {
            @Override
            ScimRuntimeConfiguration bootstrap() {
                return ScimRuntimeConfiguration.forBaseUrl("https://failing.example.test/scim/v2", "tok")
            }

            @Override
            void close() {
                closedEvents << "failing"
                throw new RuntimeException("simulated close failure")
            }
        }
        ScimBootstrapProvider third = new ScimBootstrapProvider() {
            @Override
            ScimRuntimeConfiguration bootstrap() {
                return ScimRuntimeConfiguration.forBaseUrl("https://third.example.test/scim/v2", "tok")
            }

            @Override
            void close() {
                closedEvents << "third"
            }
        }

        when:
        ScimBaseSpec.registerBootstrapProviderForShutdown(null)
        ScimBaseSpec.registerBootstrapProviderForShutdown(first)
        ScimBaseSpec.registerBootstrapProviderForShutdown(first)
        ScimBaseSpec.registerBootstrapProviderForShutdown(failing)
        ScimBaseSpec.registerBootstrapProviderForShutdown(third)
        ScimBaseSpec.closeBootstrapProviders()
        ScimBaseSpec.closeBootstrapProviders()

        then:
        closedEvents == ["first", "failing", "third"]

        cleanup:
        synchronized (shutdownLock) {
            registeredProviders.clear()
            registeredProviders.addAll(savedProviders)
        }
    }

    def "scimRequestAnonymous honors restAssuredConfigOverride and configureRestAssured does not mutate global RestAssured.config"() {
        given:
        ValidatorConfiguration.useRunOverrides("https://override.example.test/scim/v2", "tok-1")
        ScimBaseSpec.resetRunState()
        RestAssuredConfig globalBefore = RestAssured.config
        RestAssuredConfig customOverride = ScimBaseSpec.SCIM_REST_ASSURED_CONFIG.sslConfig(
            SSLConfig.sslConfig().relaxedHTTPSValidation()
        )
        ScimBaseSpec.restAssuredConfigOverride = customOverride

        when:
        TestBehaviorHarness.invokeConfigureRestAssured()
        FilterableRequestSpecification anonReq = TestBehaviorHarness.buildAnonymousRequest()

        then:
        RestAssured.config.is(globalBefore)
        anonReq.config.is(customOverride)
        anonReq.definedFilters.collect { it.class.simpleName }.contains("RateLimitRetryFilter")
    }

    def "createFullUser accepts unmodifiable overrides map without mutating it and trackUserIfCreated tracks only valid 201 ids"() {
        given:
        AtomicReference<Map> capturedBody = new AtomicReference<>()
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        String url = "http://127.0.0.1:${server.address.port}/scim/v2"
        server.createContext("/scim/v2") { HttpExchange ex ->
            String path = ex.requestURI.path
            if (ex.requestMethod == "GET" && path.endsWith("/ServiceProviderConfig")) {
                byte[] resp = JsonOutput.toJson([
                    schemas              : ["urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig"],
                    patch                : [supported: false],
                    bulk                 : [supported: false],
                    filter               : [supported: false],
                    changePassword       : [supported: false],
                    sort                 : [supported: false],
                    etag                 : [supported: false],
                    authenticationSchemes: []
                ]).getBytes(StandardCharsets.UTF_8)
                ex.responseHeaders.set("Content-Type", "application/scim+json")
                ex.sendResponseHeaders(200, resp.length)
                ex.responseBody.write(resp)
                ex.close()
                return
            }
            if (ex.requestMethod == "DELETE" && path.contains("/Users/")) {
                ex.sendResponseHeaders(204, -1)
                ex.close()
                return
            }
            if (path.endsWith("/Users")) {
                String raw = new String(ex.requestBody.readAllBytes(), StandardCharsets.UTF_8)
                capturedBody.set(new JsonSlurper().parseText(raw) as Map)
                byte[] resp = JsonOutput.toJson([id: "u-created-1"]).getBytes(StandardCharsets.UTF_8)
                ex.responseHeaders.set("Content-Type", "application/scim+json")
                ex.sendResponseHeaders(201, resp.length)
                ex.responseBody.write(resp)
                ex.close()
                return
            }
            if (path.endsWith("/NewUser201")) {
                byte[] resp = JsonOutput.toJson([id: "u-raw-2"]).getBytes(StandardCharsets.UTF_8)
                ex.responseHeaders.set("Content-Type", "application/scim+json")
                ex.sendResponseHeaders(201, resp.length)
                ex.responseBody.write(resp)
                ex.close()
                return
            }
            if (path.endsWith("/BadJson201")) {
                byte[] resp = "not-json".getBytes(StandardCharsets.UTF_8)
                ex.responseHeaders.set("Content-Type", "application/scim+json")
                ex.sendResponseHeaders(201, resp.length)
                ex.responseBody.write(resp)
                ex.close()
                return
            }
            if (path.endsWith("/NoId201")) {
                byte[] resp = "{}".getBytes(StandardCharsets.UTF_8)
                ex.responseHeaders.set("Content-Type", "application/scim+json")
                ex.sendResponseHeaders(201, resp.length)
                ex.responseBody.write(resp)
                ex.close()
                return
            }
            byte[] resp = '{"status":"400"}'.getBytes(StandardCharsets.UTF_8)
            ex.responseHeaders.set("Content-Type", "application/scim+json")
            ex.sendResponseHeaders(400, resp.length)
            ex.responseBody.write(resp)
            ex.close()
        }
        server.start()
        ValidatorConfiguration.useRunOverrides(url, "mock-token")
        ScimBaseSpec.resetRunState()
        CreateFullUserProbe.targetUrl = url

        when:
        LauncherDiscoveryRequest request = LauncherDiscoveryRequestBuilder.request()
            .selectors(DiscoverySelectors.selectClass(CreateFullUserProbe))
            .build()
        SummaryGeneratingListener listener = new SummaryGeneratingListener()
        LauncherFactory.create().execute(request, listener)
        TestExecutionSummary summary = listener.summary

        then:
        assert summary.failures.isEmpty() : summary.failures.collect { "${it.testIdentifier.displayName}: ${it.exception}" }.join("\n")
        summary.testsSucceededCount == 1
        summary.testsFailedCount == 0
        (capturedBody.get().schemas as List).contains(ScimBaseSpec.ENTERPRISE_USER_SCHEMA)
        !capturedBody.get().containsKey("includeEnterprise")

        cleanup:
        CreateFullUserProbe.targetUrl = null
        server?.stop(0)
    }

    private static void setCustomConfigOverride(ValidatorConfiguration.Config config) {
        def field = ValidatorConfiguration.class.getDeclaredField("CURRENT_OVERRIDE")
        field.setAccessible(true)
        InheritableThreadLocal<ValidatorConfiguration.Config> currentOverride =
            (InheritableThreadLocal<ValidatorConfiguration.Config>) field.get(null)
        currentOverride.set(config)
    }

    private static final class TestBehaviorHarness extends ScimBaseSpec {
        static void applyConfig(RuntimeState s, ScimRuntimeConfiguration cfg) {
            applyRuntimeConfiguration(s, cfg)
        }

        static void invokeConfigureRestAssured() {
            configureRestAssured()
        }

        static FilterableRequestSpecification buildAnonymousRequest() {
            return scimRequestAnonymous() as FilterableRequestSpecification
        }
    }

    static class CreateFullUserProbe extends ScimBaseSpec {
        static String targetUrl

        def "createFullUser accepts unmodifiable map and trackUserIfCreated handles all response shapes"() {
            given:
            Map<String, Object> immutableOverrides = Map.of("includeEnterprise", true)

            when:
            Response created = createFullUser(immutableOverrides)
            Response rawCreated = RestAssured.given().baseUri(targetUrl).post("/NewUser201")
            Response badJson = RestAssured.given().baseUri(targetUrl).post("/BadJson201")
            Response noId = RestAssured.given().baseUri(targetUrl).post("/NoId201")
            Response err400 = RestAssured.given().baseUri(targetUrl).post("/Err400")
            trackUserIfCreated(created)
            trackUserIfCreated(rawCreated)
            trackUserIfCreated(rawCreated)
            trackUserIfCreated(badJson)
            trackUserIfCreated(noId)
            trackUserIfCreated(err400)
            trackUserIfCreated(null)

            then:
            created.statusCode() == 201
            immutableOverrides.get("includeEnterprise") == true
            createdUserIds == ["u-created-1", "u-raw-2"]
        }
    }
}
