package de.palsoftware.scim.validator.base

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.restassured.RestAssured
import io.restassured.filter.Filter
import io.restassured.filter.FilterContext
import io.restassured.response.Response
import io.restassured.specification.FilterableRequestSpecification
import io.restassured.specification.FilterableResponseSpecification
import spock.lang.Specification

import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class RateLimitRetryFilterSpec extends Specification {

    private HttpServer server
    private String baseUrl
    private final AtomicInteger serverHits = new AtomicInteger(0)
    private final List<String> observedRawQueries = new CopyOnWriteArrayList<>()
    private final List<String> observedBeforeHeaders = new CopyOnWriteArrayList<>()
    private volatile int fail429Count = 0
    private volatile String retryAfterValue = null

    def setup() {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        baseUrl = "http://127.0.0.1:${server.address.port}/scim/v2"
        server.createContext("/scim/v2") { HttpExchange ex ->
            observedRawQueries << (ex.requestURI.rawQuery ?: "")
            observedBeforeHeaders << (ex.requestHeaders.getFirst("X-Before-Filter") ?: "")
            int hit = serverHits.incrementAndGet()
            if (hit <= fail429Count) {
                if (retryAfterValue != null) {
                    ex.responseHeaders.set("Retry-After", retryAfterValue)
                }
                byte[] body = '{"status":"429"}'.getBytes(StandardCharsets.UTF_8)
                ex.responseHeaders.set("Content-Type", "application/scim+json")
                ex.sendResponseHeaders(429, body.length)
                ex.responseBody.write(body)
                ex.close()
                return
            }
            byte[] body = '{"ok":true}'.getBytes(StandardCharsets.UTF_8)
            ex.responseHeaders.set("Content-Type", "application/scim+json")
            ex.sendResponseHeaders(200, body.length)
            ex.responseBody.write(body)
            ex.close()
        }
        server.start()
    }

    def cleanup() {
        Thread.interrupted()
        ScimRunContext.endRun()
        server?.stop(0)
    }

    def "GET 429 with Retry-After delta-seconds retries and succeeds, recording one final exchange"() {
        given:
        fail429Count = 2
        retryAfterValue = "2"
        List<Long> sleeps = new CopyOnWriteArrayList<>()
        Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC)
        RateLimitRetryFilter filter = new RateLimitRetryFilter(3, 15, { long ms -> sleeps << ms }, clock)
        ScimRunContext.beginRun("retry-test-run")
        ScimRunContext.beginTest("retry-test-case")

        when:
        Response response = RestAssured.given()
            .baseUri(baseUrl)
            .filter(new ScimExchangeCaptureFilter())
            .filter(filter)
            .get("/Users")

        then:
        response.statusCode() == 200
        serverHits.get() == 3
        sleeps == [2000L, 2000L]
        ScimRunContext.getForTest("retry-test-case").size() == 1
        ScimRunContext.getForTest("retry-test-case")[0].responseStatus == 200
    }

    def "GET 429 retries do not duplicate inline or explicit query parameters across attempts"() {
        given:
        fail429Count = 2
        retryAfterValue = "0"
        RateLimitRetryFilter filter = new RateLimitRetryFilter(3, 15, { long ms -> }, Clock.systemUTC())

        when: "inline query string is passed to get()"
        Response inlineResp = RestAssured.given()
            .baseUri(baseUrl)
            .filter(filter)
            .get("/Users?count=1")
        List<String> inlineQueries = new ArrayList<>(observedRawQueries)

        and: "explicit queryParam is passed without inline query string"
        observedRawQueries.clear()
        serverHits.set(0)
        fail429Count = 1
        Response paramResp = RestAssured.given()
            .baseUri(baseUrl)
            .filter(filter)
            .queryParam("count", "1")
            .get("/Users")
        List<String> paramQueries = new ArrayList<>(observedRawQueries)

        and: "both explicit queryParam and inline query string are combined"
        observedRawQueries.clear()
        serverHits.set(0)
        fail429Count = 1
        Response mixedResp = RestAssured.given()
            .baseUri(baseUrl)
            .filter(filter)
            .queryParam("a", "1")
            .get("/Users?b=2")
        List<String> mixedQueries = new ArrayList<>(observedRawQueries)

        then:
        inlineResp.statusCode() == 200
        inlineQueries == ["count=1", "count=1", "count=1"]

        paramResp.statusCode() == 200
        paramQueries == ["count=1", "count=1"]

        mixedResp.statusCode() == 200
        mixedQueries.size() == 2
        mixedQueries.every { String q -> (q.split("&") as List).sort() == ["a=1", "b=2"] }
    }

    def "GET 429 with RFC 7231 HTTP-date Retry-After honors computed delay and succeeds"() {
        given:
        Instant now = Instant.parse("2026-01-01T12:00:00Z")
        Clock clock = Clock.fixed(now, ZoneOffset.UTC)
        String httpDate = DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.ofInstant(now.plusSeconds(4), ZoneOffset.UTC))
        fail429Count = 1
        retryAfterValue = httpDate
        List<Long> sleeps = new CopyOnWriteArrayList<>()
        RateLimitRetryFilter filter = new RateLimitRetryFilter(2, 15, { long ms -> sleeps << ms }, clock)

        when:
        Response response = RestAssured.given()
            .baseUri(baseUrl)
            .filter(filter)
            .get("/Users")

        then:
        response.statusCode() == 200
        serverHits.get() == 2
        sleeps == [4000L]
    }

    def "POST and PATCH 429 responses are never retried"() {
        given:
        fail429Count = 5
        retryAfterValue = "0"
        RateLimitRetryFilter filter = new RateLimitRetryFilter(3, 15, { long ms -> }, Clock.systemUTC())

        when:
        Response postResp = RestAssured.given().baseUri(baseUrl).filter(filter).body("{}").post("/Users")
        int hitsAfterPost = serverHits.get()
        Response patchResp = RestAssured.given().baseUri(baseUrl).filter(filter).body("{}").patch("/Users/1")

        then:
        postResp.statusCode() == 429
        hitsAfterPost == 1
        patchResp.statusCode() == 429
        serverHits.get() == 2
    }

    def "PUT and DELETE 429 responses are retried as idempotent methods"() {
        given:
        fail429Count = 1
        retryAfterValue = "0"
        RateLimitRetryFilter filter = new RateLimitRetryFilter(2, 15, { long ms -> }, Clock.systemUTC())

        when:
        Response putResp = RestAssured.given().baseUri(baseUrl).filter(filter).body("{}").put("/Users/1")
        serverHits.set(0)
        Response deleteResp = RestAssured.given().baseUri(baseUrl).filter(filter).delete("/Users/1")

        then:
        putResp.statusCode() == 200
        deleteResp.statusCode() == 200
        serverHits.get() == 2
    }

    def "max-retries cap stops retrying and returns 429, and maxRetries=0 disables retries"() {
        given:
        fail429Count = 10
        retryAfterValue = "0"
        List<Long> sleeps = new CopyOnWriteArrayList<>()
        RateLimitRetryFilter capped = new RateLimitRetryFilter(2, 15, { long ms -> sleeps << ms }, Clock.systemUTC())
        RateLimitRetryFilter disabled = new RateLimitRetryFilter(0, 15, { long ms -> sleeps << ms }, Clock.systemUTC())

        when:
        Response cappedResp = RestAssured.given().baseUri(baseUrl).filter(capped).get("/Users")
        int hitsCapped = serverHits.get()
        serverHits.set(0)
        Response disabledResp = RestAssured.given().baseUri(baseUrl).filter(disabled).get("/Users")

        then:
        cappedResp.statusCode() == 429
        hitsCapped == 3
        disabledResp.statusCode() == 429
        serverHits.get() == 1
    }

    def "InterruptedException during retry sleep restores interrupt flag and returns 429 immediately"() {
        given:
        fail429Count = 5
        retryAfterValue = "3"
        RateLimitRetryFilter filter = new RateLimitRetryFilter(3, 15, { long ms ->
            throw new InterruptedException("cancelled")
        }, Clock.systemUTC())

        when:
        Response response = RestAssured.given().baseUri(baseUrl).filter(filter).get("/Users")
        boolean wasInterrupted = Thread.interrupted()

        then:
        response.statusCode() == 429
        serverHits.get() == 1
        wasInterrupted
    }

    def "already interrupted thread skips retry and returns 429 immediately"() {
        given:
        fail429Count = 5
        retryAfterValue = "0"
        RateLimitRetryFilter filter = new RateLimitRetryFilter(3, 15, { long ms -> }, Clock.systemUTC())
        Thread.currentThread().interrupt()

        when:
        Response response = RestAssured.given().baseUri(baseUrl).filter(filter).get("/Users")
        boolean wasInterrupted = Thread.interrupted()

        then:
        response.statusCode() == 429
        serverHits.get() == 1
        wasInterrupted
    }

    def "computeDelayMs handles exponential backoff fallback, clamping, zero maxWait, past HTTP-date, and malformed headers"() {
        given:
        Instant now = Instant.parse("2026-01-01T12:00:00Z")
        Clock clock = Clock.fixed(now, ZoneOffset.UTC)
        RateLimitRetryFilter filter = new RateLimitRetryFilter(3, 5, { long ms -> }, clock)
        RateLimitRetryFilter zeroWait = new RateLimitRetryFilter(3, 0, { long ms -> }, clock)
        String pastDate = DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.ofInstant(now.minusSeconds(10), ZoneOffset.UTC))

        expect:
        filter.computeDelayMs(null, 0) == 1000L
        filter.computeDelayMs("", 1) == 2000L
        filter.computeDelayMs("not-a-date", 2) == 4000L
        filter.computeDelayMs("not-a-date", 3) == 5000L
        filter.computeDelayMs("999", 0) == 5000L
        filter.computeDelayMs("-5", 0) == 0L
        filter.computeDelayMs(pastDate, 0) == 0L
        zeroWait.computeDelayMs("10", 0) == 0L

        and:
        RateLimitRetryFilter.isIdempotent("get")
        RateLimitRetryFilter.isIdempotent("HEAD")
        RateLimitRetryFilter.isIdempotent("OPTIONS")
        !RateLimitRetryFilter.isIdempotent("POST")
        !RateLimitRetryFilter.isIdempotent(null)

        and: "default constructor works cleanly with ValidatorConfiguration defaults"
        new RateLimitRetryFilter() != null
    }

    def "filter-chain replay contract: filters before retry filter wrap retries and observe final 200 while filters after only observe initial attempt"() {
        given:
        fail429Count = 2
        retryAfterValue = "0"
        AtomicInteger beforeCalls = new AtomicInteger(0)
        AtomicInteger beforeObservedStatus = new AtomicInteger(0)
        AtomicInteger afterCalls = new AtomicInteger(0)
        AtomicInteger afterObservedStatus = new AtomicInteger(0)
        Filter beforeFilter = { FilterableRequestSpecification req, FilterableResponseSpecification res, FilterContext ctx ->
            beforeCalls.incrementAndGet()
            req.header("X-Before-Filter", "applied-once")
            Response r = ctx.next(req, res)
            beforeObservedStatus.set(r.statusCode())
            return r
        } as Filter
        Filter afterFilter = { FilterableRequestSpecification req, FilterableResponseSpecification res, FilterContext ctx ->
            afterCalls.incrementAndGet()
            Response r = ctx.next(req, res)
            afterObservedStatus.set(r.statusCode())
            return r
        } as Filter
        RateLimitRetryFilter retryFilter = new RateLimitRetryFilter(3, 15, { long ms -> }, Clock.systemUTC())

        when:
        Response response = RestAssured.given()
            .baseUri(baseUrl)
            .filter(beforeFilter)
            .filter(retryFilter)
            .filter(afterFilter)
            .get("/Users")

        then:
        response.statusCode() == 200
        serverHits.get() == 3
        beforeCalls.get() == 1
        beforeObservedStatus.get() == 200
        observedBeforeHeaders == ["applied-once", "applied-once", "applied-once"]
        afterCalls.get() == 1
        afterObservedStatus.get() == 429
    }
}
