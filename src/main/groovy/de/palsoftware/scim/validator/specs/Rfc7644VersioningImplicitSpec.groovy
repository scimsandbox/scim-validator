package de.palsoftware.scim.validator.specs

import de.palsoftware.scim.validator.base.ScimBaseSpec
import de.palsoftware.scim.validator.base.spec.RequiresCapability
import de.palsoftware.scim.validator.base.spec.SpecRef
import groovy.json.JsonOutput
import io.restassured.response.Response

/**
 * Implicit resource versioning requirements from RFC 7644 §3.14 and §3.12 Table 8 (412 Precondition Failed on DELETE).
 */
class Rfc7644VersioningImplicitSpec extends ScimBaseSpec {

    // RFC 7644 section 3.12 (Table 8: 412 Precondition Failed, Applicability: PUT, PATCH, DELETE) / section 3.14, implicit MUST (positive), lines 3776-3778
    // Failed to update. Resource has changed on the server.
    @SpecRef("RFC7644-3.12-imp-333067")
    @RequiresCapability("etag")
    def "RFC7644-3.12-imp-333067: DELETE with stale If-Match returns 412 Precondition Failed without deleting, and DELETE with current If-Match succeeds with 204"() {
        given: "a User resource whose ETag has advanced after a PUT update"
        Response created = createUser()
        assert created.statusCode() == 201 :
            "Setup: POST /Users must return 201 but was ${created.statusCode()}: ${created.asString()?.take(200)}"
        String id = created.jsonPath().getString("id")
        String userName = created.jsonPath().getString("userName")
        String e1 = created.header("ETag")
        assert e1 != null && !e1.isBlank() :
            "RFC 7644 3.14: created resource has no ETag header"

        Response putResp = scimRequest()
            .body(JsonOutput.toJson(buildUserPutPayload(created, [userName: userName, displayName: "C8 ETag Delete Updated"])))
            .put("/Users/${id}")
        assert putResp.statusCode() == 200 :
            "Setup: PUT /Users/${id} must return 200 but was ${putResp.statusCode()}: ${putResp.asString()?.take(200)}"
        String e2 = putResp.header("ETag")
        assert e2 != null && !e2.isBlank() && e2 != e1 :
            "RFC 7644 3.14: PUT mutation must advance ETag (initial=${e1}, updated=${e2})"

        when: "DELETE is sent with the stale ETag e1 in If-Match"
        Response staleDel = scimRequest()
            .header("If-Match", e1)
            .delete("/Users/${id}")

        then: "the server rejects the stale DELETE with HTTP 412 and a valid SCIM Error body"
        assertScimError(staleDel, 412)

        and: "the User resource was NOT deleted"
        Response stillExists = scimRequest().get("/Users/${id}")
        assert stillExists.statusCode() == 200 :
            "RFC 7644 3.12 Table 8 / 3.14: DELETE with stale If-Match must not delete the resource, but GET returned ${stillExists.statusCode()}"

        when: "DELETE is sent with the current ETag e2 in If-Match"
        Response okDel = scimRequest()
            .header("If-Match", e2)
            .delete("/Users/${id}")

        then: "the server deletes the resource with HTTP 204"
        assert okDel.statusCode() == 204 :
            "RFC 7644 3.12 Table 8 / 3.14: DELETE with current If-Match (${e2}) must return 204 but returned ${okDel.statusCode()}: ${okDel.asString()?.take(200)}"
        createdUserIds.remove(id)
    }
}
