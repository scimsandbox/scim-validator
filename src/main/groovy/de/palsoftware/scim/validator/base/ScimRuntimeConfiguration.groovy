package de.palsoftware.scim.validator.base

/**
 * Holds the resolved SCIM API coordinates produced by the bootstrap process.
 * Returned by a {@link ScimBootstrapProvider} implementation and consumed by
 * {@link ScimBaseSpec#refreshConfiguration()}.
 */
final class ScimRuntimeConfiguration {
    final String apiUrl
    final String workspaceId
    final String authToken
    final String baseUrl

    ScimRuntimeConfiguration(String apiUrl, String workspaceId, String authToken) {
        this(apiUrl, workspaceId, authToken, null)
    }

    private ScimRuntimeConfiguration(String apiUrl, String workspaceId, String authToken, String baseUrl) {
        this.apiUrl = apiUrl
        this.workspaceId = workspaceId
        this.authToken = authToken
        this.baseUrl = baseUrl
    }

    static ScimRuntimeConfiguration forBaseUrl(String baseUrl, String authToken) {
        return new ScimRuntimeConfiguration(null, null, authToken, baseUrl)
    }
}
