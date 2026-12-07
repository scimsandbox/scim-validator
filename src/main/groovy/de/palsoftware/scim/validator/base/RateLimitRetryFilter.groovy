package de.palsoftware.scim.validator.base

import io.restassured.filter.Filter
import io.restassured.filter.FilterContext
import io.restassured.internal.filter.FilterContextImpl
import io.restassured.internal.filter.SendRequestFilter
import io.restassured.response.Response
import io.restassured.specification.FilterableRequestSpecification
import io.restassured.specification.FilterableResponseSpecification

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/**
 * Bounded HTTP 429 (Too Many Requests) retry filter for idempotent SCIM requests.
 * Honors Retry-After (delta-seconds or RFC 7231 HTTP-date), falls back to bounded
 * exponential backoff, and stops immediately on thread interruption.
 */
class RateLimitRetryFilter implements Filter {

    static final Set<String> IDEMPOTENT_METHODS = Set.of("GET", "HEAD", "OPTIONS", "PUT", "DELETE")
    private static final long MAX_RETRY_AFTER_SECONDS = 9_223_372_036_854_775L

    @FunctionalInterface
    static interface Sleeper {
        void sleep(long millis) throws InterruptedException
    }

    private final int maxRetries
    private final int maxWaitSeconds
    private final Sleeper sleeper
    private final Clock clock

    RateLimitRetryFilter() {
        this(
            ValidatorConfiguration.current().httpRetry.maxRetries,
            ValidatorConfiguration.current().httpRetry.maxWaitSeconds
        )
    }

    RateLimitRetryFilter(int maxRetries, int maxWaitSeconds) {
        this(maxRetries, maxWaitSeconds, { long ms -> Thread.sleep(ms) } as Sleeper, Clock.systemUTC())
    }

    RateLimitRetryFilter(int maxRetries, int maxWaitSeconds, Sleeper sleeper, Clock clock) {
        this.maxRetries = Math.max(0, maxRetries)
        this.maxWaitSeconds = Math.max(0, maxWaitSeconds)
        this.sleeper = sleeper
        this.clock = clock
    }

    @Override
    Response filter(FilterableRequestSpecification requestSpec,
                    FilterableResponseSpecification responseSpec,
                    FilterContext context) {
        Response response = context.next(requestSpec, responseSpec)
        if (maxRetries <= 0 || !isIdempotent(requestSpec.getMethod())) {
            return response
        }

        int attempt = 0
        while (response.statusCode() == 429 && attempt < maxRetries) {
            if (Thread.currentThread().isInterrupted()) {
                return response
            }
            long delayMs = computeDelayMs(response.getHeader("Retry-After"), attempt)
            // Release the underlying Apache HttpClient connection before issuing the retry
            response.asByteArray()
            attempt++
            ScimOutput.note(
                "HTTP 429 on ${requestSpec.getMethod()} ${requestSpec.getURI()}; " +
                    "retrying (attempt ${attempt}/${maxRetries}) after ${delayMs}ms"
            )
            if (delayMs > 0L) {
                try {
                    sleeper.sleep(delayMs)
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt()
                    return response
                }
            }
            response = replayRequest(requestSpec, responseSpec, context)
        }
        return response
    }

    /**
     * Replays the HTTP request directly via {@link SendRequestFilter} using a fresh
     * {@link FilterContextImpl} with an empty remaining filter iterator.
     *
     * <p>Filter-chain contract: filters registered <em>before</em> {@code RateLimitRetryFilter}
     * (such as {@link ScimExchangeCaptureFilter}, redacting log filters, or host-pinning filters
     * like {@code PinnedTargetHttpSupport.PinnedRestAssuredFilter}) wrap/mutate the request once
     * before retries and observe the final response after retries complete, whereas filters
     * appended <em>after</em> {@code RateLimitRetryFilter} only observe the initial attempt.</p>
     */
    private static Response replayRequest(FilterableRequestSpecification requestSpec,
                                          FilterableResponseSpecification responseSpec,
                                          FilterContext context) {
        FilterContextImpl original = (FilterContextImpl) context
        FilterContextImpl retryContext = new FilterContextImpl(
            requestSpec.getURI(),
            requestSpec.getUserDefinedPath(),
            requestSpec.getDerivedPath(),
            stripQueryString(original.getInternalRequestURI()),
            requestSpec.getUserDefinedPath(),
            new Object[0],
            requestSpec.getMethod(),
            original.getAssertionClosure(),
            Collections.emptyIterator(),
            original.getProperties()
        )
        return new SendRequestFilter().filter(requestSpec, responseSpec, retryContext)
    }

    private static String stripQueryString(String uri) {
        int queryIndex = uri.indexOf('?')
        return queryIndex >= 0 ? uri.substring(0, queryIndex) : uri
    }

    static boolean isIdempotent(String method) {
        return method != null && IDEMPOTENT_METHODS.contains(method.trim().toUpperCase(Locale.ROOT))
    }

    long computeDelayMs(String retryAfterHeader, int attempt) {
        long maxWaitMs = maxWaitSeconds * 1000L
        if (maxWaitMs <= 0L) {
            return 0L
        }
        Long parsedMs = parseRetryAfterMs(retryAfterHeader, clock)
        long rawDelayMs = parsedMs != null ? parsedMs : (1000L << Math.min(attempt, 10))
        return Math.max(0L, Math.min(rawDelayMs, maxWaitMs))
    }

    static Long parseRetryAfterMs(String retryAfterHeader, Clock clock) {
        if (retryAfterHeader == null || retryAfterHeader.isBlank()) {
            return null
        }
        String trimmed = retryAfterHeader.trim()
        try {
            long seconds = Long.parseLong(trimmed)
            return seconds >= 0L ? Math.min(seconds, MAX_RETRY_AFTER_SECONDS) * 1000L : 0L
        } catch (NumberFormatException ignored) {
            // Fall through to RFC 7231 HTTP-date parsing
        }
        try {
            Instant retryAt = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
            long diffMs = Duration.between(clock.instant(), retryAt).toMillis()
            return Math.max(0L, diffMs)
        } catch (DateTimeParseException ignored) {
            return null
        }
    }
}
