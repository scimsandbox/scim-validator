package de.palsoftware.scim.validator.specs

import de.palsoftware.scim.validator.base.ScimBaseSpec
import de.palsoftware.scim.validator.base.spec.SpecRef
import groovy.json.JsonOutput
import io.restassured.response.Response

import java.time.Instant
import java.time.OffsetDateTime

/**
 * Implicit resource lifecycle requirements from RFC 7644 §3.12 (Table 9 invalidValue for PUT)
 * and RFC 7643 §3.1 (meta.lastModified advancement on mutating PUT/PATCH).
 */
class Rfc7644LifecycleImplicitSpec extends ScimBaseSpec {

    // RFC 7644 section 3.12 (HTTP Status and Error Response Handling, Table 9 invalidValue), implicit MUST (negative), lines 3880-3888
    // A required value was missing, or the value specified was not compatible with the operation or attribute type
    // (see Section 2.2 of [RFC7643]), or resource schema (see Section 4 of [RFC7643]).
    @SpecRef("RFC7644-3.12-imp-003be8")
    def "RFC7644-3.12-imp-003be8: PUT omitting a required attribute (User.userName or Group.displayName) is rejected with 400 and preserves stored state"() {
        given: "an existing User and Group with known initial attribute values"
        String origUserName = "req_put_${uniqueTag()}@test.com"
        Response createdUser = createUser(userName: origUserName, displayName: "Before")
        assert createdUser.statusCode() == 201 : "RFC 7644 3.3: POST /Users must return 201 but was ${createdUser.statusCode()}"
        String userId = createdUser.jsonPath().getString("id")

        String origGroupName = "GrpBefore_${uniqueTag()}"
        Response createdGroup = createGroup(origGroupName)
        assert createdGroup.statusCode() == 201 : "RFC 7644 3.3: POST /Groups must return 201 but was ${createdGroup.statusCode()}"
        String groupId = createdGroup.jsonPath().getString("id")

        when: "PUT /Users/{id} omits required userName and PUT /Groups/{gid} omits required displayName"
        Map missingUserNamePut = buildUserPutPayload(createdUser, [displayName: "After"])
        missingUserNamePut.remove("userName")
        Response userPut = scimRequest()
            .body(JsonOutput.toJson(missingUserNamePut))
            .put("/Users/${userId}")
        Map missingGroupNamePut = buildGroupPutPayload(createdGroup, [members: []])
        missingGroupNamePut.remove("displayName")
        Response groupPut = scimRequest()
            .body(JsonOutput.toJson(missingGroupNamePut))
            .put("/Groups/${groupId}")

        then: "both requests are rejected with HTTP 400 and a valid SCIM Error body"
        assertScimErrorOptionalType(userPut, 400, "invalidValue", "invalidSyntax")
        assertScimErrorOptionalType(groupPut, 400, "invalidValue", "invalidSyntax")

        and: "follow-up GET confirms original User and Group values remain intact"
        Response userAfter = scimRequest().get("/Users/${userId}")
        assert userAfter.statusCode() == 200 : "RFC 7644 3.4.1: GET /Users/${userId} must return 200 but was ${userAfter.statusCode()}"
        assert userAfter.jsonPath().getString("userName") == origUserName :
            "RFC 7644 3.5.1/3.12: rejected PUT must preserve userName '${origUserName}' but was '${userAfter.jsonPath().getString('userName')}'"
        assert userAfter.jsonPath().getString("displayName") == "Before" :
            "RFC 7644 3.5.1/3.12: rejected PUT must preserve displayName 'Before' but was '${userAfter.jsonPath().getString('displayName')}'"

        Response groupAfter = scimRequest().get("/Groups/${groupId}")
        assert groupAfter.statusCode() == 200 : "RFC 7644 3.4.1: GET /Groups/${groupId} must return 200 but was ${groupAfter.statusCode()}"
        assert groupAfter.jsonPath().getString("displayName") == origGroupName :
            "RFC 7644 3.5.1/3.12: rejected PUT must preserve Group displayName '${origGroupName}' but was '${groupAfter.jsonPath().getString('displayName')}'"
    }

    // RFC 7643 section 3.1 (Common Attributes, meta.lastModified), implicit MUST (positive), lines 922-923
    // The most recent DateTime that the details of this resource were updated at the service provider.
    @SpecRef("RFC7643-3.1-imp-6f94eb")
    def "RFC7643-3.1-imp-6f94eb: meta.lastModified advances on mutating PUT (and PATCH when supported) while meta.created stays unchanged"() {
        given: "a newly created User with initial meta.created and meta.lastModified timestamps"
        String userName = "lm_${uniqueTag()}@test.com"
        Response created = createUser(userName: userName, displayName: "Initial Name", title: "Initial Title")
        assert created.statusCode() == 201 : "RFC 7644 3.3: POST /Users must return 201 but was ${created.statusCode()}"
        String id = created.jsonPath().getString("id")
        String createdTimestamp = created.jsonPath().getString("meta.created")
        String lm1Str = created.jsonPath().getString("meta.lastModified")
        assert hasText(createdTimestamp) : "RFC 7643 3.1: meta.created must be present on created resource"
        assert hasText(lm1Str) : "RFC 7643 3.1: meta.lastModified must be present on created resource"
        Instant lm1 = OffsetDateTime.parse(lm1Str).toInstant()

        when: "after waiting >1s, a mutating PUT updates displayName"
        Thread.sleep(1100L)
        Map putBody = scimRequestQuiet().get("/Users/${id}").jsonPath().getMap("")
        putBody.displayName = "Updated PUT ${uniqueTag()}".toString()
        Response putResp = scimRequest()
            .body(JsonOutput.toJson(putBody))
            .put("/Users/${id}")

        then: "meta.created is unchanged and meta.lastModified advances after PUT"
        assert putResp.statusCode() == 200 : "RFC 7644 3.5.1: PUT /Users/${id} must return 200 but was ${putResp.statusCode()}"
        String createdAfterPut = putResp.jsonPath().getString("meta.created")
        String lm2Str = putResp.jsonPath().getString("meta.lastModified")
        assert createdAfterPut == createdTimestamp :
            "RFC 7643 3.1: meta.created must remain '${createdTimestamp}' after PUT but was '${createdAfterPut}'"
        assert hasText(lm2Str) : "RFC 7643 3.1: meta.lastModified must be present after PUT"
        Instant lm2 = OffsetDateTime.parse(lm2Str).toInstant()
        assert lm2.isAfter(lm1) :
            "RFC 7643 3.1: meta.lastModified after mutating PUT (${lm2Str}) must be after initial lastModified (${lm1Str})"

        and: "when PATCH is supported, a mutating PATCH advances meta.lastModified again while meta.created stays unchanged"
        if (isPatchSupported()) {
            Thread.sleep(1100L)
            Response patchResp = scimRequest()
                .body(JsonOutput.toJson(buildPatchOp([
                    [op: "replace", path: "title", value: "Updated PATCH ${uniqueTag()}".toString()]
                ])))
                .patch("/Users/${id}")
            assertPatchSuccess(patchResp)
            Response afterPatch = resolvePatchRepresentation(patchResp, "/Users/${id}")
            assert afterPatch.statusCode() == 200 :
                "RFC 7644 3.5.2: resolving resource after PATCH must return 200 but was ${afterPatch.statusCode()}"
            String createdAfterPatch = afterPatch.jsonPath().getString("meta.created")
            String lm3Str = afterPatch.jsonPath().getString("meta.lastModified")
            assert createdAfterPatch == createdTimestamp :
                "RFC 7643 3.1: meta.created must remain '${createdTimestamp}' after PATCH but was '${createdAfterPatch}'"
            assert hasText(lm3Str) : "RFC 7643 3.1: meta.lastModified must be present after PATCH"
            Instant lm3 = OffsetDateTime.parse(lm3Str).toInstant()
            assert lm3.isAfter(lm2) :
                "RFC 7643 3.1: meta.lastModified after mutating PATCH (${lm3Str}) must be after PUT lastModified (${lm2Str})"
        }
    }
}
