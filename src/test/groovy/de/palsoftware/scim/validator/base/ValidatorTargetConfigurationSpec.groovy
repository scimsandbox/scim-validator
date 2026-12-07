package de.palsoftware.scim.validator.base

import spock.lang.Specification

class ValidatorTargetConfigurationSpec extends Specification {

    def "uses managed runtime when no usable target is configured"() {
        expect:
        ValidatorTargetConfiguration.shouldBootstrap(config(
            "",
            "http://localhost:8080",
            "",
            ""
        ))
    }

    def "does not use managed runtime when a full base url target is configured"() {
        expect:
        !ValidatorTargetConfiguration.shouldBootstrap(config(
            "http://localhost:8080/ws/demo/scim/v2",
            "http://localhost:8080",
            "",
            "token"
        ))
    }

    def "does not use managed runtime when api url workspace and token are configured"() {
        expect:
        !ValidatorTargetConfiguration.shouldBootstrap(config(
            "",
            "http://localhost:8080",
            "demo",
            "token"
        ))
    }

    def "defaults testcontainers api rate limiting to disabled and honors system property override"() {
        given:
        String aliasPropertyKey = "scim.testcontainers.rateLimitEnabled"
        String envPropertyKey = "SCIM_VALIDATOR_RATE_LIMIT_ENABLED"
        String previousAliasValue = System.getProperty(aliasPropertyKey)
        String previousEnvPropertyValue = System.getProperty(envPropertyKey)
        String envFallback = System.getenv(envPropertyKey)
        boolean expectedUnsetValue = envFallback != null && !envFallback.isBlank()
            ? Boolean.parseBoolean(envFallback)
            : false

        when:
        System.clearProperty(aliasPropertyKey)
        System.clearProperty(envPropertyKey)
        ValidatorConfiguration.Config defaultLoaded = ValidatorConfiguration.load()

        System.setProperty(aliasPropertyKey, "false")
        ValidatorConfiguration.Config disabledLoaded = ValidatorConfiguration.load()

        System.setProperty(aliasPropertyKey, "true")
        ValidatorConfiguration.Config enabledLoaded = ValidatorConfiguration.load()

        then:
        defaultLoaded.api.rateLimitEnabled == expectedUnsetValue
        !disabledLoaded.api.rateLimitEnabled
        enabledLoaded.api.rateLimitEnabled

        cleanup:
        restoreSystemProperty(aliasPropertyKey, previousAliasValue)
        restoreSystemProperty(envPropertyKey, previousEnvPropertyValue)
    }

    def "loads HTTP 429 retry and RFC 9967 polling defaults and honors system property overrides"() {
        given:
        Map<String, String> keys = [
            "scim.http.retry429MaxRetries"      : System.getProperty("scim.http.retry429MaxRetries"),
            "SCIM_HTTP_RETRY_429_MAX_RETRIES"   : System.getProperty("SCIM_HTTP_RETRY_429_MAX_RETRIES"),
            "scim.http.retry429MaxWaitSeconds"  : System.getProperty("scim.http.retry429MaxWaitSeconds"),
            "SCIM_HTTP_RETRY_429_MAX_WAIT_SECONDS": System.getProperty("SCIM_HTTP_RETRY_429_MAX_WAIT_SECONDS"),
            "scim.rfc9967.pollTimeoutMs"        : System.getProperty("scim.rfc9967.pollTimeoutMs"),
            "SCIM_RFC9967_POLL_TIMEOUT_MS"      : System.getProperty("SCIM_RFC9967_POLL_TIMEOUT_MS"),
            "scim.rfc9967.pollIntervalMs"       : System.getProperty("scim.rfc9967.pollIntervalMs"),
            "SCIM_RFC9967_POLL_INTERVAL_MS"     : System.getProperty("SCIM_RFC9967_POLL_INTERVAL_MS")
        ]

        when:
        keys.keySet().each { System.clearProperty(it) }
        ValidatorConfiguration.Config defaults = ValidatorConfiguration.load()

        System.setProperty("scim.http.retry429MaxRetries", "5")
        System.setProperty("scim.http.retry429MaxWaitSeconds", "30")
        System.setProperty("scim.rfc9967.pollTimeoutMs", "8000")
        System.setProperty("scim.rfc9967.pollIntervalMs", "100")
        ValidatorConfiguration.Config overridden = ValidatorConfiguration.load()

        System.setProperty("scim.http.retry429MaxRetries", "-1")
        System.setProperty("scim.http.retry429MaxWaitSeconds", "-5")
        System.setProperty("scim.rfc9967.pollTimeoutMs", "0")
        System.setProperty("scim.rfc9967.pollIntervalMs", "0")
        ValidatorConfiguration.Config clamped = ValidatorConfiguration.load()

        then:
        defaults.httpRetry.maxRetries == 3
        defaults.httpRetry.maxWaitSeconds == 15
        defaults.rfc9967Poll.timeoutMs == 5000
        defaults.rfc9967Poll.intervalMs == 250

        overridden.httpRetry.maxRetries == 5
        overridden.httpRetry.maxWaitSeconds == 30
        overridden.rfc9967Poll.timeoutMs == 8000
        overridden.rfc9967Poll.intervalMs == 100

        clamped.httpRetry.maxRetries == 0
        clamped.httpRetry.maxWaitSeconds == 0
        clamped.rfc9967Poll.timeoutMs == 1
        clamped.rfc9967Poll.intervalMs == 1

        and: "direct constructor calls also clamp invalid non-positive values"
        new ValidatorConfiguration.HttpRetryConfig(-2, -10).maxRetries == 0
        new ValidatorConfiguration.HttpRetryConfig(-2, -10).maxWaitSeconds == 0
        new ValidatorConfiguration.Rfc9967PollConfig(0, -5).timeoutMs == 1
        new ValidatorConfiguration.Rfc9967PollConfig(0, -5).intervalMs == 1

        cleanup:
        keys.each { k, v -> restoreSystemProperty(k, v) }
    }

    def "legacy YAML missing optional retry, polling, and rate-limit keys uses defaults and honors system property overrides"() {
        given:
        Map<String, String> keys = [
            "scim.http.retry429MaxRetries"        : System.getProperty("scim.http.retry429MaxRetries"),
            "SCIM_HTTP_RETRY_429_MAX_RETRIES"     : System.getProperty("SCIM_HTTP_RETRY_429_MAX_RETRIES"),
            "scim.http.retry429MaxWaitSeconds"    : System.getProperty("scim.http.retry429MaxWaitSeconds"),
            "SCIM_HTTP_RETRY_429_MAX_WAIT_SECONDS": System.getProperty("SCIM_HTTP_RETRY_429_MAX_WAIT_SECONDS"),
            "scim.rfc9967.pollTimeoutMs"          : System.getProperty("scim.rfc9967.pollTimeoutMs"),
            "SCIM_RFC9967_POLL_TIMEOUT_MS"        : System.getProperty("SCIM_RFC9967_POLL_TIMEOUT_MS"),
            "scim.rfc9967.pollIntervalMs"         : System.getProperty("scim.rfc9967.pollIntervalMs"),
            "SCIM_RFC9967_POLL_INTERVAL_MS"       : System.getProperty("SCIM_RFC9967_POLL_INTERVAL_MS"),
            "scim.testcontainers.rateLimitEnabled": System.getProperty("scim.testcontainers.rateLimitEnabled"),
            "SCIM_VALIDATOR_RATE_LIMIT_ENABLED"   : System.getProperty("SCIM_VALIDATOR_RATE_LIMIT_ENABLED")
        ]
        Map<String, Object> legacyYamlRoot = [
            scim: [
                "base-url"     : "",
                "api-url"      : "http://localhost:8080",
                "workspace-id" : "",
                "auth-token"   : "",
                "testcontainers": [
                    "enabled"       : "true",
                    "postgres-image": "postgres:17-alpine3.23",
                    "init-image"    : "init:latest",
                    "api-image"     : "api:latest",
                    "postgres"      : [
                        "alias"        : "pg",
                        "database-name": "scim",
                        "username"     : "u",
                        "password"     : "p"
                    ],
                    "api"           : [
                        "port": 8080
                    ]
                ]
            ]
        ]

        when: "all optional keys are absent from YAML and no system properties are set"
        keys.keySet().each { System.clearProperty(it) }
        ValidatorConfiguration.Config defaults = ValidatorConfiguration.parseConfig(legacyYamlRoot)

        and: "non-map intermediate YAML nodes and null values also fall back safely"
        Map<String, Object> nonMapYamlRoot = [
            scim: [
                "base-url"      : "",
                "api-url"       : "http://localhost:8080",
                "workspace-id"  : "",
                "auth-token"    : "",
                "http"          : "not-a-map",
                "rfc9967"       : [poll: ["timeout-ms": null]],
                "testcontainers": [
                    "enabled"       : "true",
                    "postgres-image": "postgres:17-alpine3.23",
                    "init-image"    : "init:latest",
                    "api-image"     : "api:latest",
                    "postgres"      : [
                        "alias"        : "pg",
                        "database-name": "scim",
                        "username"     : "u",
                        "password"     : "p"
                    ],
                    "api"           : [
                        "port"              : 8080,
                        "rate-limit-enabled": null
                    ]
                ]
            ]
        ]
        ValidatorConfiguration.Config fallbackFromNonMap = ValidatorConfiguration.parseConfig(nonMapYamlRoot)

        and: "system properties override missing YAML keys"
        System.setProperty("scim.http.retry429MaxRetries", "6")
        System.setProperty("SCIM_HTTP_RETRY_429_MAX_WAIT_SECONDS", "25")
        System.setProperty("scim.rfc9967.pollTimeoutMs", "9000")
        System.setProperty("SCIM_RFC9967_POLL_INTERVAL_MS", "125")
        System.setProperty("scim.testcontainers.rateLimitEnabled", "true")
        ValidatorConfiguration.Config overridden = ValidatorConfiguration.parseConfig(legacyYamlRoot)

        then:
        defaults.httpRetry.maxRetries == ValidatorConfiguration.HttpRetryConfig.DEFAULT_MAX_RETRIES
        defaults.httpRetry.maxWaitSeconds == ValidatorConfiguration.HttpRetryConfig.DEFAULT_MAX_WAIT_SECONDS
        defaults.rfc9967Poll.timeoutMs == ValidatorConfiguration.Rfc9967PollConfig.DEFAULT_TIMEOUT_MS
        defaults.rfc9967Poll.intervalMs == ValidatorConfiguration.Rfc9967PollConfig.DEFAULT_INTERVAL_MS
        !defaults.api.rateLimitEnabled

        fallbackFromNonMap.httpRetry.maxRetries == ValidatorConfiguration.HttpRetryConfig.DEFAULT_MAX_RETRIES
        fallbackFromNonMap.rfc9967Poll.timeoutMs == ValidatorConfiguration.Rfc9967PollConfig.DEFAULT_TIMEOUT_MS
        !fallbackFromNonMap.api.rateLimitEnabled

        overridden.httpRetry.maxRetries == 6
        overridden.httpRetry.maxWaitSeconds == 25
        overridden.rfc9967Poll.timeoutMs == 9000
        overridden.rfc9967Poll.intervalMs == 125
        overridden.api.rateLimitEnabled

        when: "an invalid non-integer system property is supplied for a missing optional integer key"
        System.setProperty("scim.http.retry429MaxRetries", "not-an-int")
        ValidatorConfiguration.parseConfig(legacyYamlRoot)

        then:
        IllegalStateException invalidEx = thrown()
        invalidEx.message.contains("scim.http.retry-on-429.max-retries")

        cleanup:
        keys.each { k, v -> restoreSystemProperty(k, v) }
    }

    private static void restoreSystemProperty(String key, String previousValue) {
        if (previousValue == null) {
            System.clearProperty(key)
        } else {
            System.setProperty(key, previousValue)
        }
    }

    private static ValidatorConfiguration.Config config(String baseUrl,
                                                        String apiUrl,
                                                        String workspaceId,
                                                        String authToken) {
        return new ValidatorConfiguration.Config(
            baseUrl,
            apiUrl,
            workspaceId,
            authToken,
            true,
            "postgres:17-alpine3.23",
            "scim-server-api-flyway:compose",
            "scim-server-api:compose",
            new ValidatorConfiguration.PostgresConfig(
                "validator-postgres",
                "scimplayground",
                "scim_playground",
                "scim_playground"
            ),
            new ValidatorConfiguration.ApiConfig(8080, false)
        )
    }
}