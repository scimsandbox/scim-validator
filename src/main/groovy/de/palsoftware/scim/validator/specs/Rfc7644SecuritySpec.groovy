package de.palsoftware.scim.validator.specs

import de.palsoftware.scim.validator.base.ScimBaseSpec
import de.palsoftware.scim.validator.base.spec.SpecRef
import io.restassured.response.Response
import org.opentest4j.TestAbortedException

import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * RFC 7644: SCIM Protocol
 *
 * One feature per requirement of requirements-rfc7644.yaml (area "Security considerations"). Features start as
 * skeletons: @Ignore'd until the body is written. Do not rename the features or change the
 * @SpecRef ids; spec-sources/check_spec_coverage.py enforces exactly one feature per requirement.
 */
class Rfc7644SecuritySpec extends ScimBaseSpec {

    private static final int TLS_PROBE_TIMEOUT_MS = 5_000

    private static String performTlsHandshake(URI uri, List<String> enabledProtocols = null) {
        String host = uri.host
        int port = uri.port > 0 ? uri.port : 443
        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault()
        SSLSocket socket = (SSLSocket) factory.createSocket()
        try {
            socket.connect(new InetSocketAddress(host, port), TLS_PROBE_TIMEOUT_MS)
            socket.setSoTimeout(TLS_PROBE_TIMEOUT_MS)
            if (host && !host.startsWith("[") && !host.contains(":") && !host.matches(/^\d+\.\d+\.\d+\.\d+$/)) {
                try {
                    SSLParameters sslParams = socket.getSSLParameters()
                    sslParams.setServerNames([new SNIHostName(host)])
                    socket.setSSLParameters(sslParams)
                } catch (IllegalArgumentException ignored) {
                    // Non-DNS hostnames do not use SNI
                }
            }
            if (enabledProtocols != null && !enabledProtocols.isEmpty()) {
                socket.setEnabledProtocols(enabledProtocols as String[])
            }
            socket.startHandshake()
            assert socket.session?.valid : "RFC 7644 7.2: TLS handshake did not establish a valid session with ${host}:${port}"
            return socket.session.protocol
        } finally {
            try {
                socket.close()
            } catch (Exception ignored) {
            }
        }
    }

    // RFC 7644 section 7.2 (TLS Support Considerations), MUST, lines 4344-4346
    // Therefore, SCIM clients and service providers MUST require the use of a transport-layer security mechanism when communicating with SCIM service providers.
    @SpecRef("RFC7644-7.2-011e97")
    def "RFC7644-7.2-011e97: Therefore, SCIM clients and service providers MUST require the use of a transport-layer security mechanism..."() {
        given: "the configured SCIM base URL"
        URI uri = new URI(state().baseUrl)

        when: "transport-layer security is evaluated for the target endpoint"
        if (uri.scheme?.toLowerCase(Locale.ROOT) != "https") {
            if (isLocalOrPrivateHost(uri.host)) {
                throw new TestAbortedException("Local/private target '${state().baseUrl}' uses plain HTTP; skipping TLS requirement")
            }
            assert false : "RFC 7644 7.2: public SCIM service provider '${state().baseUrl}' MUST require transport-layer security (HTTPS), not plain HTTP"
        }

        Response spc = scimRequest().get("/ServiceProviderConfig")
        String negotiatedProtocol = performTlsHandshake(uri)

        then: "HTTPS ServiceProviderConfig succeeds and a TLS handshake completes cleanly"
        assert spc.statusCode() == 200 :
            "RFC 7644 7.2: HTTPS GET /ServiceProviderConfig must return 200, got ${spc.statusCode()}"
        assert negotiatedProtocol :
            "RFC 7644 7.2: TLS handshake must negotiate a protocol"
    }

    // RFC 7644 section 7.2 (TLS Support Considerations), MUST, lines 4346-4349
    // The SCIM service provider MUST support TLS 1.2 [RFC5246]
    @SpecRef("RFC7644-7.2-b2c3cc")
    def "RFC7644-7.2-b2c3cc: The SCIM service provider MUST support TLS 1.2 [RFC5246]"() {
        given: "the configured SCIM base URL"
        URI uri = new URI(state().baseUrl)

        when: "TLS 1.2 support is probed exclusively on the target endpoint"
        if (uri.scheme?.toLowerCase(Locale.ROOT) != "https") {
            if (isLocalOrPrivateHost(uri.host)) {
                throw new TestAbortedException("Local/private target '${state().baseUrl}' uses plain HTTP; cannot probe TLS 1.2")
            }
            assert false : "RFC 7644 7.2: public SCIM server MUST support TLS 1.2, but target uses plain HTTP"
        }

        String negotiatedProtocol = performTlsHandshake(uri, ["TLSv1.2"])

        then: "the server completes a TLS 1.2 handshake"
        assert negotiatedProtocol == "TLSv1.2" :
            "RFC 7644 7.2: SCIM service provider MUST support TLS 1.2, but negotiated '${negotiatedProtocol}'"
    }

    // RFC 7644 section 7.4 (Bearer Token and Cookie Considerations), MUST, lines 4380-4381
    // As with all SCIM communications, bearer tokens and HTTP cookies MUST be exchanged using TLS.
    @SpecRef("RFC7644-7.4-fa50f2")
    def "RFC7644-7.4-fa50f2: As with all SCIM communications, bearer tokens and HTTP cookies MUST be exchanged using TLS."() {
        given: "the configured SCIM base URL"
        URI uri = new URI(state().baseUrl)

        when: "bearer-token exchange over TLS is checked"
        if (uri.scheme?.toLowerCase(Locale.ROOT) != "https") {
            if (isLocalOrPrivateHost(uri.host)) {
                throw new TestAbortedException("Local/private target '${state().baseUrl}' uses plain HTTP; skipping bearer-token-over-TLS check")
            }
            assert false : "RFC 7644 7.4: bearer tokens MUST be exchanged using TLS, but public target uses plain HTTP"
        }

        Response r = scimRequest().queryParam("count", 1).get("/Users")

        then: "an authenticated bearer request succeeds over HTTPS"
        assert r.statusCode() == 200 :
            "RFC 7644 7.4: authenticated GET /Users?count=1 over HTTPS must return 200, got ${r.statusCode()}"
    }

    // RFC 7644 section 7.5.2 (Disclosure of Sensitive Information in URIs), SHOULD, lines 4441-4443
    // Servers that receive HTTP GET requests using filters that contain sensitive or confidential personal information SHOULD respond with HTTP status code 403 to indicate that the operation is forbidden.
    @SpecRef("RFC7644-7.5.2-8e40db")
    def "RFC7644-7.5.2-8e40db: Servers that receive HTTP GET requests using filters that contain sensitive or confidential personal information..."() {
        given: "filtering is supported by the service provider"
        if (!isFilterSupported()) {
            throw new TestAbortedException("Filtering is not supported")
        }

        when: "an HTTP GET query filters on the sensitive password attribute"
        Response r = scimRequest().queryParam("filter", 'password eq "secret-probe"').get("/Users")
        String rawBody = r.body()?.asString() ?: ""

        then: "the server handles the sensitive filter safely without leaking sensitive values or password attributes"
        assert r.statusCode() != 500 :
            "RFC 7644 7.5.2: GET /Users with sensitive password filter must not return 500"
        assert !rawBody.contains("secret-probe") :
            "RFC 7644 7.5.2: response body must not echo sensitive filter value 'secret-probe'"

        if (r.statusCode() == 403) {
            assertScimErrorOptionalType(r, 403, "sensitive")
            assert r.jsonPath().get("password") == null :
                "RFC 7644 7.5.2: 403 error response must not expose a 'password' field"
        } else if (r.statusCode() == 400) {
            assertScimErrorOptionalType(r, 400, "sensitive", "invalidFilter")
            assert r.jsonPath().get("password") == null :
                "RFC 7644 7.5.2: 400 error response must not expose a 'password' field"
        } else if (r.statusCode() == 200) {
            assert !rawBody.contains('"password"') :
                "RFC 7644 7.5.2: 200 response body must not leak 'password' attribute"
            assert !(r.jsonPath().getList("Resources")?.any { it instanceof Map && it.containsKey("password") }) :
                "RFC 7644 7.5.2: returned User resources must never include 'password'"
            throw new TestAbortedException("Server allows GET filter on password without leaking password; RFC 7644 7.5.2 403 policy is deployment-dependent")
        } else {
            assert false :
                "RFC 7644 7.5.2: unexpected HTTP status ${r.statusCode()} for GET /Users?filter=password eq \"secret-probe\" (expected 403, 400, or 200)"
        }
    }

    // RFC 7644 section 7.8 (Case-Insensitive Comparison and International Languages), MUST, lines 4553-4555
    // When comparing Unicode strings such as those in query filters or testing for uniqueness of usernames and passwords, strings MUST be appropriately prepared before comparison.
    @SpecRef("RFC7644-7.8-432b0b")
    def "RFC7644-7.8-432b0b: When comparing Unicode strings such as those in query filters or testing for uniqueness of usernames and..."() {
        given: "a user name in precomposed (NFC) form and the same name in decomposed (NFD) form"
        String prefix = "w7u${UUID.randomUUID().toString().substring(0, 8)}"
        String nfc = "${prefix}-caf\u00e9"
        String nfd = "${prefix}-cafe\u0301"
        assert nfc != nfd

        when: "the NFC user is created"
        Response first = createUser(userName: nfc)
        assert first.statusCode() == 201 : "setup: create failed with ${first.statusCode()}"
        String firstId = first.jsonPath().getString("id")

        and: "the same name is filtered for in decomposed form"
        Response filtered = scimRequest().queryParam("filter", "userName eq \"${nfd}\"").get("/Users")

        and: "a second user with the decomposed name is created"
        Response second = createUser(userName: nfd)

        then: "the strings were prepared before comparison"
        assert filtered.statusCode() == 200 : "RFC 7644 7.8: filter must succeed, status ${filtered.statusCode()}"
        assert filtered.jsonPath().getList("Resources.id")?.contains(firstId) :
            "RFC 7644 7.8: filter with the NFD form of a stored NFC userName must match it"
        assert second.statusCode() == 409 : "RFC 7644 7.8: userName that differs only in Unicode normalization must conflict (409) but was ${second.statusCode()}"
    }

}
