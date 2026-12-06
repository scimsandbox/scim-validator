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