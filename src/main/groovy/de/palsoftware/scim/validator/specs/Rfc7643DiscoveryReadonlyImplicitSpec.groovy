package de.palsoftware.scim.validator.specs

import de.palsoftware.scim.validator.base.ScimBaseSpec
import de.palsoftware.scim.validator.base.spec.SpecRef
import groovy.json.JsonOutput
import io.restassured.response.Response

/**
 * RFC 7643 §5, §6, and §7: Implicit read-only enforcement checks for SCIM discovery endpoints
 * (/ServiceProviderConfig, /ResourceTypes, and /Schemas).
 *
 * SAFETY: All probes are strictly non-destructive so running against live user SCIM servers
 * cannot alter server configuration or corrupt metadata:
 * - /ServiceProviderConfig (singleton): unchanged snapshot for POST and PUT; unchanged-value no-op PATCH.
 * - /ResourceTypes and /Schemas (collections): unique urn:example:scim:validator:probe:... dummy POST;
 *   unchanged snapshot for PUT; unchanged-value no-op PATCH.
 * - DELETE is intentionally NOT probed on discovery resources. Note: if a non-compliant server
 *   unexpectedly accepts a dummy probe POST on /ResourceTypes or /Schemas, the test fails and
 *   intentionally does not issue DELETE against discovery endpoints.
 */
class Rfc7643DiscoveryReadonlyImplicitSpec extends ScimBaseSpec {

    private static final List<Integer> READONLY_REJECT_STATUSES = [400, 403, 404, 405, 501]
    private static final String RESOURCE_TYPE_SCHEMA = "urn:ietf:params:scim:schemas:core:2.0:ResourceType"
    private static final String SCHEMA_DEFINITION_SCHEMA = "urn:ietf:params:scim:schemas:core:2.0:Schema"

    // RFC 7643 section 5 (Service Provider Configuration Schema), implicit MUST (negative), lines 1486-1486
    // All attributes have a mutability of "readOnly".
    @SpecRef("RFC7643-5-imp-42f2a3")
    def "RFC7643-5-imp-42f2a3: /ServiceProviderConfig rejects non-destructive POST, PUT, and PATCH and remains unchanged"() {
        given: "the exact unchanged snapshot from GET /ServiceProviderConfig"
        Map before = fetchJsonMap("/ServiceProviderConfig", "RFC 7643 5")
        String snapshotJson = JsonOutput.toJson(before)
        Map noOpPatch = buildSpcNoOpPatch(before)

        when: "non-destructive POST, PUT, and PATCH probes are sent to /ServiceProviderConfig"
        Response postResp = scimRequest()
            .body(snapshotJson)
            .post("/ServiceProviderConfig")
        Response putResp = scimRequest()
            .body(snapshotJson)
            .put("/ServiceProviderConfig")
        Response patchResp = scimRequest()
            .body(JsonOutput.toJson(noOpPatch))
            .patch("/ServiceProviderConfig")

        then: "all write attempts are rejected with 400, 403, 404, 405, or 501 (never 2xx or 500)"
        assertReadOnlyRejected(postResp, "POST", "/ServiceProviderConfig", "RFC 7643 5")
        assertReadOnlyRejected(putResp, "PUT", "/ServiceProviderConfig", "RFC 7643 5")
        assertReadOnlyRejected(patchResp, "PATCH", "/ServiceProviderConfig", "RFC 7643 5")

        and: "follow-up GET /ServiceProviderConfig equals the pre-probe snapshot"
        Map after = fetchJsonMap("/ServiceProviderConfig", "RFC 7643 5")
        assert after == before :
            "RFC 7643 5: /ServiceProviderConfig changed after read-only probes; before=${before}, after=${after}"
    }

    // RFC 7643 section 6 (ResourceType Schema), implicit MUST (negative), lines 1605-1607
    // Resource type resources are READ-ONLY and identified using the following schema URI:
    // "urn:ietf:params:scim:schemas:core:2.0:ResourceType".
    @SpecRef("RFC7643-6-imp-1e55bf")
    def "RFC7643-6-imp-1e55bf: /ResourceTypes rejects non-destructive POST, PUT, and PATCH and remains unchanged"() {
        given: "the pre-probe snapshots of /ResourceTypes and /ResourceTypes/User"
        List<Map> listBefore = fetchResourcesList("/ResourceTypes", "RFC 7643 6")
        String userRtPath = resolveUserResourceTypePath(listBefore)
        Map userRtBefore = fetchJsonMap(userRtPath, "RFC 7643 6")

        String tag = uniqueTag("rt")
        String probeId = "urn:example:scim:validator:probe:resourcetype:${tag}"
        Map dummyResourceType = [
            schemas    : [RESOURCE_TYPE_SCHEMA],
            id         : probeId,
            name       : "ValidatorProbe_${tag}".toString(),
            endpoint   : "/ValidatorProbe_${tag}".toString(),
            description: "Non-destructive SCIM compliance validator read-only probe",
            schema     : USER_SCHEMA
        ]
        Map noOpPatch = buildPatchOp([
            [op: "replace", path: "name", value: userRtBefore["name"] ?: "User"]
        ])

        when: "non-destructive dummy POST /ResourceTypes, unchanged-snapshot PUT, and no-op PATCH are sent"
        Response postResp = scimRequest()
            .body(JsonOutput.toJson(dummyResourceType))
            .post("/ResourceTypes")
        Response putResp = scimRequest()
            .body(JsonOutput.toJson(userRtBefore))
            .put(userRtPath)
        Response patchResp = scimRequest()
            .body(JsonOutput.toJson(noOpPatch))
            .patch(userRtPath)

        then: "all write attempts are rejected with 400, 403, 404, 405, or 501 (never 2xx or 500)"
        assertReadOnlyRejected(postResp, "POST", "/ResourceTypes", "RFC 7643 6")
        assertReadOnlyRejected(putResp, "PUT", userRtPath, "RFC 7643 6")
        assertReadOnlyRejected(patchResp, "PATCH", userRtPath, "RFC 7643 6")

        and: "follow-up GET responses match pre-probe snapshots"
        Map userRtAfter = fetchJsonMap(userRtPath, "RFC 7643 6")
        assert userRtAfter == userRtBefore :
            "RFC 7643 6: ${userRtPath} changed after read-only probes; before=${userRtBefore}, after=${userRtAfter}"
        List<Map> listAfter = fetchResourcesList("/ResourceTypes", "RFC 7643 6")
        assert listAfter == listBefore :
            "RFC 7643 6: /ResourceTypes collection changed after read-only probes"
        assert !listAfter.any { it["id"] == probeId } :
            "RFC 7643 6: probe ResourceType ${probeId} must not be created on read-only /ResourceTypes"
    }

    // RFC 7643 section 7 (Schema Definition), implicit MUST (negative), lines 1669-1670
    // "Schema" resources are not modifiable, and their associated attributes have a mutability of "readOnly".
    @SpecRef("RFC7643-7-imp-737695")
    def "RFC7643-7-imp-737695: /Schemas rejects non-destructive POST, PUT, and PATCH and remains unchanged"() {
        given: "the pre-probe snapshots of /Schemas and /Schemas/{USER_SCHEMA}"
        List<Map> schemasBefore = fetchResourcesList("/Schemas", "RFC 7643 7")
        String userSchemaPath = "/Schemas/${USER_SCHEMA}"
        Map userSchemaBefore = fetchJsonMap(userSchemaPath, "RFC 7643 7")

        String tag = uniqueTag("sc")
        String probeId = "urn:example:scim:validator:probe:schema:${tag}"
        Map dummySchema = [
            schemas    : [SCHEMA_DEFINITION_SCHEMA],
            id         : probeId,
            name       : "ValidatorProbeSchema_${tag}".toString(),
            description: "Non-destructive SCIM compliance validator read-only probe",
            attributes : [
                [
                    name       : "probeAttribute",
                    type       : "string",
                    multiValued: false,
                    required   : false,
                    caseExact  : false,
                    mutability : "readWrite",
                    returned   : "default",
                    uniqueness : "none"
                ]
            ]
        ]
        Map noOpPatch = userSchemaBefore.containsKey("name") ?
            buildPatchOp([[op: "replace", path: "name", value: userSchemaBefore["name"]]]) :
            buildPatchOp([[op: "replace", path: "id", value: USER_SCHEMA]])

        when: "non-destructive dummy POST /Schemas, unchanged-snapshot PUT, and no-op PATCH are sent"
        Response postResp = scimRequest()
            .body(JsonOutput.toJson(dummySchema))
            .post("/Schemas")
        Response putResp = scimRequest()
            .body(JsonOutput.toJson(userSchemaBefore))
            .put(userSchemaPath)
        Response patchResp = scimRequest()
            .body(JsonOutput.toJson(noOpPatch))
            .patch(userSchemaPath)

        then: "all write attempts are rejected with 400, 403, 404, 405, or 501 (never 2xx or 500)"
        assertReadOnlyRejected(postResp, "POST", "/Schemas", "RFC 7643 7")
        assertReadOnlyRejected(putResp, "PUT", userSchemaPath, "RFC 7643 7")
        assertReadOnlyRejected(patchResp, "PATCH", userSchemaPath, "RFC 7643 7")

        and: "follow-up GET responses match pre-probe snapshots"
        Map userSchemaAfter = fetchJsonMap(userSchemaPath, "RFC 7643 7")
        assert userSchemaAfter == userSchemaBefore :
            "RFC 7643 7: ${userSchemaPath} changed after read-only probes; before=${userSchemaBefore}, after=${userSchemaAfter}"
        List<Map> schemasAfter = fetchResourcesList("/Schemas", "RFC 7643 7")
        assert schemasAfter == schemasBefore :
            "RFC 7643 7: /Schemas collection changed after read-only probes"
        assert !schemasAfter.any { it["id"] == probeId } :
            "RFC 7643 7: probe Schema ${probeId} must not be created on read-only /Schemas"
    }

    // ---------------------------------------------------------------------------------------------
    // helpers
    // ---------------------------------------------------------------------------------------------

    private Map fetchJsonMap(String path, String rfcRef) {
        Response r = scimRequestQuiet().get(path)
        assert r.statusCode() == 200 : "${rfcRef}: GET ${path} must return 200 but was ${r.statusCode()}"
        Map body = r.jsonPath().getMap("")
        assert body != null : "${rfcRef}: GET ${path} must return a JSON object"
        return body
    }

    private List<Map> fetchResourcesList(String path, String rfcRef) {
        Response r = scimRequestQuiet().get(path)
        assert r.statusCode() == 200 : "${rfcRef}: GET ${path} must return 200 but was ${r.statusCode()}"
        List<Map> resources = r.jsonPath().getList("Resources")
        assert resources != null && !resources.isEmpty() :
            "${rfcRef}: GET ${path} must return a non-empty Resources list"
        return resources
    }

    private String resolveUserResourceTypePath(List<Map> resourceTypes) {
        Response direct = scimRequestQuiet().get("/ResourceTypes/User")
        if (direct.statusCode() == 200) {
            return "/ResourceTypes/User"
        }
        Map userRt = resourceTypes.find {
            it["name"] == "User" || it["endpoint"]?.toString()?.replaceFirst("^/", "") == "Users"
        }
        if (userRt != null && userRt["id"] instanceof String && !(userRt["id"] as String).isBlank()) {
            return "/ResourceTypes/${userRt["id"]}"
        }
        return "/ResourceTypes/User"
    }

    private Map buildSpcNoOpPatch(Map spcSnapshot) {
        if (spcSnapshot["patch"] instanceof Map && (spcSnapshot["patch"] as Map).containsKey("supported")) {
            return buildPatchOp([
                [op: "replace", path: "patch.supported", value: (spcSnapshot["patch"] as Map)["supported"]]
            ])
        }
        if (spcSnapshot["etag"] instanceof Map && (spcSnapshot["etag"] as Map).containsKey("supported")) {
            return buildPatchOp([
                [op: "replace", path: "etag.supported", value: (spcSnapshot["etag"] as Map)["supported"]]
            ])
        }
        return buildPatchOp([
            [op: "replace", path: "documentationUri", value: spcSnapshot["documentationUri"] ?: ""]
        ])
    }

    private static void assertReadOnlyRejected(Response response, String method, String path, String rfcRef) {
        int status = response.statusCode()
        assert status in READONLY_REJECT_STATUSES :
            "${rfcRef}: ${method} ${path} on read-only discovery resource must return one of ${READONLY_REJECT_STATUSES} (never 2xx or 500), but got HTTP ${status}"
    }
}
