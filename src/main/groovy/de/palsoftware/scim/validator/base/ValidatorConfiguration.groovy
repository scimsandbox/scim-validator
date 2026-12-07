package de.palsoftware.scim.validator.base

import groovy.yaml.YamlSlurper

final class ValidatorConfiguration {

    private static final String CONFIG_RESOURCE = "/validator-application.yml"
    private static final Map<String, String> SYSTEM_PROPERTY_ALIASES = Map.ofEntries(
        Map.entry("SCIM_BASE_URL", "scim.baseUrl"),
        Map.entry("SCIM_API_URL", "scim.apiUrl"),
        Map.entry("SCIM_WORKSPACE_ID", "scim.workspaceId"),
        Map.entry("SCIM_AUTH_TOKEN", "scim.authToken"),
        Map.entry("SCIM_HTTP_RETRY_429_MAX_RETRIES", "scim.http.retry429MaxRetries"),
        Map.entry("SCIM_HTTP_RETRY_429_MAX_WAIT_SECONDS", "scim.http.retry429MaxWaitSeconds"),
        Map.entry("SCIM_RFC9967_POLL_TIMEOUT_MS", "scim.rfc9967.pollTimeoutMs"),
        Map.entry("SCIM_RFC9967_POLL_INTERVAL_MS", "scim.rfc9967.pollIntervalMs"),
        Map.entry("SCIM_TESTCONTAINERS_ENABLED", "scim.testcontainers.enabled"),
        Map.entry("SCIM_VALIDATOR_POSTGRES_IMAGE", "scim.testcontainers.postgresImage"),
        Map.entry("SCIM_VALIDATOR_INIT_IMAGE", "scim.testcontainers.initImage"),
        Map.entry("SCIM_VALIDATOR_API_IMAGE", "scim.testcontainers.apiImage"),
        Map.entry("SCIM_VALIDATOR_RATE_LIMIT_ENABLED", "scim.testcontainers.rateLimitEnabled")
    )
    private static final Config DEFAULT_CONFIG = load()
    private static final InheritableThreadLocal<Config> CURRENT_OVERRIDE = new InheritableThreadLocal<>()

    private ValidatorConfiguration() {
    }

    static Config current() {
        Config override = CURRENT_OVERRIDE.get()
        return override != null ? override : DEFAULT_CONFIG
    }

    static void useRunOverrides(String baseUrl, String authToken) {
        Config base = DEFAULT_CONFIG
        CURRENT_OVERRIDE.set(new Config(
            hasText(baseUrl) ? baseUrl.trim() : base.baseUrl,
            base.apiUrl,
            base.workspaceId,
            hasText(authToken) ? authToken.trim() : base.authToken,
            base.testcontainersEnabled,
            base.postgresImage,
            base.initImage,
            base.apiImage,
            base.postgres,
            base.api,
            base.httpRetry,
            base.rfc9967Poll
        ))
    }

    static void clearRunOverrides() {
        CURRENT_OVERRIDE.remove()
    }

    private static Config load() {
        InputStream inputStream = ValidatorConfiguration.getResourceAsStream(CONFIG_RESOURCE)
        if (inputStream == null) {
            throw new IllegalStateException("Missing validator configuration resource ${CONFIG_RESOURCE}")
        }

        Map<String, Object> root = (Map<String, Object>) new YamlSlurper().parse(inputStream)
        return parseConfig(root)
    }

    static Config parseConfig(Map<String, Object> root) {
        return new Config(
            stringValue(root, "scim.base-url"),
            stringValue(root, "scim.api-url"),
            stringValue(root, "scim.workspace-id"),
            stringValue(root, "scim.auth-token"),
            booleanValue(root, "scim.testcontainers.enabled"),
            stringValue(root, "scim.testcontainers.postgres-image"),
            stringValue(root, "scim.testcontainers.init-image"),
            stringValue(root, "scim.testcontainers.api-image"),
            new PostgresConfig(
                stringValue(root, "scim.testcontainers.postgres.alias"),
                stringValue(root, "scim.testcontainers.postgres.database-name"),
                stringValue(root, "scim.testcontainers.postgres.username"),
                stringValue(root, "scim.testcontainers.postgres.password")
            ),
            new ApiConfig(
                intValue(root, "scim.testcontainers.api.port"),
                optionalBooleanValue(
                    root,
                    "scim.testcontainers.api.rate-limit-enabled",
                    "SCIM_VALIDATOR_RATE_LIMIT_ENABLED",
                    false
                )
            ),
            new HttpRetryConfig(
                optionalIntValue(
                    root,
                    "scim.http.retry-on-429.max-retries",
                    "SCIM_HTTP_RETRY_429_MAX_RETRIES",
                    HttpRetryConfig.DEFAULT_MAX_RETRIES
                ),
                optionalIntValue(
                    root,
                    "scim.http.retry-on-429.max-wait-seconds",
                    "SCIM_HTTP_RETRY_429_MAX_WAIT_SECONDS",
                    HttpRetryConfig.DEFAULT_MAX_WAIT_SECONDS
                )
            ),
            new Rfc9967PollConfig(
                optionalIntValue(
                    root,
                    "scim.rfc9967.poll.timeout-ms",
                    "SCIM_RFC9967_POLL_TIMEOUT_MS",
                    Rfc9967PollConfig.DEFAULT_TIMEOUT_MS
                ),
                optionalIntValue(
                    root,
                    "scim.rfc9967.poll.interval-ms",
                    "SCIM_RFC9967_POLL_INTERVAL_MS",
                    Rfc9967PollConfig.DEFAULT_INTERVAL_MS
                )
            )
        )
    }

    private static String stringValue(Map<String, Object> root, String path) {
        Object value = requiredValue(root, path)
        if (!(value instanceof CharSequence) && !(value instanceof Number) && !(value instanceof Boolean)) {
            throw new IllegalStateException("Unsupported configuration value for ${path}: ${value}")
        }
        return resolveValue(value.toString())
    }

    private static boolean booleanValue(Map<String, Object> root, String path) {
        String value = stringValue(root, path)
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Blank boolean configuration value for ${path}")
        }
        return Boolean.parseBoolean(value)
    }

    private static int intValue(Map<String, Object> root, String path) {
        String value = stringValue(root, path)
        try {
            return Integer.parseInt(value)
        } catch (NumberFormatException exception) {
            throw new IllegalStateException("Invalid integer configuration value for ${path}: ${value}", exception)
        }
    }

    private static boolean optionalBooleanValue(Map<String, Object> root,
                                                String path,
                                                String envVarName,
                                                boolean defaultValue) {
        if (hasPath(root, path)) {
            return booleanValue(root, path)
        }
        return Boolean.parseBoolean(resolveValue("\${${envVarName}:${defaultValue}}"))
    }

    private static int optionalIntValue(Map<String, Object> root,
                                        String path,
                                        String envVarName,
                                        int defaultValue) {
        if (hasPath(root, path)) {
            return intValue(root, path)
        }
        String resolved = resolveValue("\${${envVarName}:${defaultValue}}")
        try {
            return Integer.parseInt(resolved)
        } catch (NumberFormatException exception) {
            throw new IllegalStateException("Invalid integer configuration value for ${path}: ${resolved}", exception)
        }
    }

    private static boolean hasPath(Map<String, Object> root, String path) {
        Object current = root
        for (String segment : path.split("\\.")) {
            if (!(current instanceof Map) || !((Map<?, ?>) current).containsKey(segment)) {
                return false
            }
            current = ((Map<?, ?>) current).get(segment)
        }
        return current != null
    }

    private static Object requiredValue(Map<String, Object> root, String path) {
        Object current = root
        for (String segment : path.split("\\.")) {
            if (!(current instanceof Map) || !((Map<?, ?>) current).containsKey(segment)) {
                throw new IllegalStateException("Missing validator configuration key ${path}")
            }
            current = ((Map<?, ?>) current).get(segment)
        }
        return current
    }

    private static String resolveValue(String rawValue) {
        if (rawValue == null) {
            return null
        }
        def matcher = rawValue =~ /^\$\{([^:}]+)(?::([^}]*))?\}$/
        if (!matcher.matches()) {
            return rawValue
        }

        String variableName = matcher.group(1)
        String defaultValue = matcher.groupCount() >= 2 ? matcher.group(2) : null
        String systemValue = System.getProperty(variableName)
        if (systemValue != null && !systemValue.isBlank()) {
            return systemValue
        }
        String aliasedSystemValue = aliasedSystemPropertyValue(variableName)
        if (aliasedSystemValue != null && !aliasedSystemValue.isBlank()) {
            return aliasedSystemValue
        }
        String environmentValue = System.getenv(variableName)
        if (environmentValue != null && !environmentValue.isBlank()) {
            return environmentValue
        }
        return defaultValue
    }

    private static String aliasedSystemPropertyValue(String variableName) {
        String propertyName = SYSTEM_PROPERTY_ALIASES.get(variableName)
        if (propertyName == null) {
            return null
        }
        return System.getProperty(propertyName)
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank()
    }

    static final class Config {
        final String baseUrl
        final String apiUrl
        final String workspaceId
        final String authToken
        final boolean testcontainersEnabled
        final String postgresImage
        final String initImage
        final String apiImage
        final PostgresConfig postgres
        final ApiConfig api
        final HttpRetryConfig httpRetry
        final Rfc9967PollConfig rfc9967Poll

        Config(String baseUrl,
               String apiUrl,
               String workspaceId,
               String authToken,
               boolean testcontainersEnabled,
               String postgresImage,
               String initImage,
               String apiImage,
               PostgresConfig postgres,
               ApiConfig api) {
            this(
                baseUrl,
                apiUrl,
                workspaceId,
                authToken,
                testcontainersEnabled,
                postgresImage,
                initImage,
                apiImage,
                postgres,
                api,
                new HttpRetryConfig(HttpRetryConfig.DEFAULT_MAX_RETRIES, HttpRetryConfig.DEFAULT_MAX_WAIT_SECONDS),
                new Rfc9967PollConfig(Rfc9967PollConfig.DEFAULT_TIMEOUT_MS, Rfc9967PollConfig.DEFAULT_INTERVAL_MS)
            )
        }

        Config(String baseUrl,
               String apiUrl,
               String workspaceId,
               String authToken,
               boolean testcontainersEnabled,
               String postgresImage,
               String initImage,
               String apiImage,
               PostgresConfig postgres,
               ApiConfig api,
               HttpRetryConfig httpRetry,
               Rfc9967PollConfig rfc9967Poll) {
            this.baseUrl = baseUrl
            this.apiUrl = apiUrl
            this.workspaceId = workspaceId
            this.authToken = authToken
            this.testcontainersEnabled = testcontainersEnabled
            this.postgresImage = postgresImage
            this.initImage = initImage
            this.apiImage = apiImage
            this.postgres = postgres
            this.api = api
            this.httpRetry = httpRetry
            this.rfc9967Poll = rfc9967Poll
        }
    }

    static final class HttpRetryConfig {
        static final int DEFAULT_MAX_RETRIES = 3
        static final int DEFAULT_MAX_WAIT_SECONDS = 15

        final int maxRetries
        final int maxWaitSeconds

        HttpRetryConfig(int maxRetries, int maxWaitSeconds) {
            this.maxRetries = Math.max(0, maxRetries)
            this.maxWaitSeconds = Math.max(0, maxWaitSeconds)
        }
    }

    static final class Rfc9967PollConfig {
        static final int DEFAULT_TIMEOUT_MS = 5_000
        static final int DEFAULT_INTERVAL_MS = 250

        final int timeoutMs
        final int intervalMs

        Rfc9967PollConfig(int timeoutMs, int intervalMs) {
            this.timeoutMs = Math.max(1, timeoutMs)
            this.intervalMs = Math.max(1, intervalMs)
        }
    }

    static final class PostgresConfig {
        final String alias
        final String databaseName
        final String username
        final String password

        PostgresConfig(String alias, String databaseName, String username, String password) {
            this.alias = alias
            this.databaseName = databaseName
            this.username = username
            this.password = password
        }
    }

    static final class ApiConfig {
        final int port
        final boolean rateLimitEnabled

        ApiConfig(int port, boolean rateLimitEnabled) {
            this.port = port
            this.rateLimitEnabled = rateLimitEnabled
        }
    }
}