package de.palsoftware.scim.validator.specs

import de.palsoftware.scim.validator.base.ScimBaseSpec
import de.palsoftware.scim.validator.base.spec.RequiresCapability
import de.palsoftware.scim.validator.base.spec.SpecRef
import groovy.json.JsonOutput
import io.restassured.response.Response

/**
 * Implicit PATCH requirements from RFC 7644 §3.5.2 and §3.12 Table 9 (invalidPath).
 */
class Rfc7644PatchImplicitSpec extends ScimBaseSpec {

    // ─── helpers ─────────────────────────────────────────────────────────

    private Response patchUser(String id, List<Map> operations) {
        return scimRequestQuiet()
            .body(JsonOutput.toJson(buildPatchOp(operations)))
            .patch("/Users/${id}")
    }

    private Map getUser(String id) {
        Response r = scimRequestQuiet().get("/Users/${id}")
        assert r.statusCode() == 200 : "GET /Users/${id} must return 200 but was ${r.statusCode()}"
        return r.jsonPath().getMap("")
    }

    // ─── features ────────────────────────────────────────────────────────

    // RFC 7644 section 3.12 (Table 9 invalidPath) / section 3.5.2 (Figure 7 PATH ABNF), implicit MUST (negative), lines 3868-3870
    // The "path" attribute was invalid or malformed (see Figure 7).
    @SpecRef("RFC7644-3.12-imp-415857")
    @RequiresCapability("patch")
    def "RFC7644-3.12-imp-415857: PATCH requests with syntactically malformed path attributes are rejected with HTTP 400 and leave the resource unmodified"() {
        given: "an existing User resource"
        Response created = createFullUser([title: "BeforeInvalidPath", includeEnterprise: false])
        assert created.statusCode() == 201 :
            "Setup: POST /Users must return 201 but was ${created.statusCode()}: ${created.body().asString().take(300)}"
        String id = created.jsonPath().getString("id")
        Map before = getUser(id)

        when: "sending PATCH requests with syntactically malformed path values violating Figure 7 ABNF"
        Response rUnclosed = patchUser(id, [[op: "replace", path: "emails[type eq", value: "bad1@test.com"]])
        Response rEmptyBrackets = patchUser(id, [[op: "replace", path: "emails[].value", value: "bad2@test.com"]])
        Response rMalformedDotted = patchUser(id, [[op: "replace", path: "..invalid..path", value: "bad3"]])
        Map after = getUser(id)

        then: "each malformed path is rejected with HTTP 400 and a valid SCIM Error body"
        assertScimErrorOptionalType(rUnclosed, 400, "invalidPath", "invalidFilter", "invalidSyntax")
        assertScimErrorOptionalType(rEmptyBrackets, 400, "invalidPath", "invalidFilter", "invalidSyntax")
        assertScimErrorOptionalType(rMalformedDotted, 400, "invalidPath", "invalidSyntax")

        and: "the target User resource was not modified"
        assert after.userName == before.userName : "RFC 7644 3.5.2: malformed PATCH path must not alter userName"
        assert after.title == before.title : "RFC 7644 3.5.2: malformed PATCH path must not alter title"
        assert after.emails == before.emails : "RFC 7644 3.5.2: malformed PATCH path must not alter emails"
        assert after.meta?.lastModified == before.meta?.lastModified :
            "RFC 7644 3.5.2: malformed PATCH path must leave resource untouched (lastModified changed from ${before.meta?.lastModified} to ${after.meta?.lastModified})"
    }
}
