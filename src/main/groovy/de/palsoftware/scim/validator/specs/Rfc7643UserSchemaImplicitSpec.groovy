package de.palsoftware.scim.validator.specs

import de.palsoftware.scim.validator.base.ScimBaseSpec
import de.palsoftware.scim.validator.base.spec.SpecRef
import groovy.json.JsonOutput
import io.restassured.response.Response

/**
 * RFC 7643 §4.1: Implicit normative requirements for core "User" resource schema
 * singular (§4.1.1) and multi-valued (§4.1.2) attribute data types, plurality,
 * and dynamic round-trip persistence for declared writable attributes.
 *
 * Characteristic rules already covered by keyword requirements
 * (RFC7643-4.1.1-da9770, RFC7643-4.1.1-e31286, RFC7643-4.1.1-09c4fa, RFC7643-4.1.2-1c156a)
 * are intentionally NOT duplicated here.
 */
class Rfc7643UserSchemaImplicitSpec extends ScimBaseSpec {

    private static final List<String> NAME_SUB_ATTRIBUTES = [
        "formatted", "familyName", "givenName", "middleName", "honorificPrefix", "honorificSuffix"
    ]

    private static final List<String> SINGULAR_STRING_ATTRIBUTES = [
        "displayName", "nickName", "title", "userType", "preferredLanguage", "locale", "timezone", "password"
    ]

    private static final Map<String, Object> SINGULAR_ROUND_TRIP_CANDIDATES = [
        userType         : "Employee",
        preferredLanguage: "en-US",
        timezone         : "America/Los_Angeles",
        profileUrl       : "https://example.com/users/test",
        title            : "Staff Engineer",
        active           : true
    ]

    private static final Map<String, Map<String, String>> MULTI_VALUED_SUB_ATTRIBUTE_TYPES = [
        emails          : [value: "string", display: "string", type: "string", primary: "boolean"],
        phoneNumbers    : [value: "string", display: "string", type: "string", primary: "boolean"],
        ims             : [value: "string", display: "string", type: "string", primary: "boolean"],
        photos          : [value: "reference", display: "string", type: "string", primary: "boolean"],
        addresses       : [formatted: "string", streetAddress: "string", locality: "string", region: "string",
                           postalCode: "string", country: "string", type: "string", primary: "boolean"],
        groups          : [value: "string", '$ref': "reference", display: "string", type: "string"],
        entitlements    : [value: "string", display: "string", type: "string", primary: "boolean"],
        roles           : [value: "string", display: "string", type: "string", primary: "boolean"],
        x509Certificates: [value: "binary", display: "string", type: "string", primary: "boolean"]
    ]

    // RFC 7643 section 4.1 ("User" Resource Schema / §4.1.1 Singular Attributes), implicit MUST, lines 1023-1026
    // The core schema for "User" is identified using the following schema URI: "urn:ietf:params:scim:schemas:core:2.0:User".
    // The following attributes are defined in addition to the core schema attributes:
    @SpecRef("RFC7643-4.1-imp-596ef2")
    def "RFC7643-4.1-imp-596ef2: Declared User singular attributes match RFC 7643 4.1.1 type/plurality and writable attributes round-trip"() {
        given: "the core User schema from /Schemas"
        Map userSchema = fetchUserSchema()

        expect: "userName is declared as singular string and all declared §4.1.1 singular attributes match their normative type and plurality"
        Map userNameAttr = findAttr(userSchema.attributes as List<Map>, "userName")
        assert userNameAttr != null : "RFC 7643 4.1.1: User schema must declare userName"
        assertTypeAndPlurality(userNameAttr, "User.userName", "string", false)

        Map nameAttr = findAttr(userSchema.attributes as List<Map>, "name")
        if (nameAttr != null) {
            assertTypeAndPlurality(nameAttr, "User.name", "complex", false)
            List<Map> nameSubs = nameAttr.subAttributes as List<Map> ?: []
            NAME_SUB_ATTRIBUTES.each { String subName ->
                Map subAttr = findAttr(nameSubs, subName)
                if (subAttr != null) {
                    assertTypeAndPlurality(subAttr, "User.name.${subName}", "string", false)
                }
            }
        }

        SINGULAR_STRING_ATTRIBUTES.each { String attrName ->
            Map attr = findAttr(userSchema.attributes as List<Map>, attrName)
            if (attr != null) {
                assertTypeAndPlurality(attr, "User.${attrName}", "string", false)
            }
        }

        Map profileUrlAttr = findAttr(userSchema.attributes as List<Map>, "profileUrl")
        if (profileUrlAttr != null) {
            assertTypeAndPlurality(profileUrlAttr, "User.profileUrl", "reference", false)
        }

        Map activeAttr = findAttr(userSchema.attributes as List<Map>, "active")
        if (activeAttr != null) {
            assertTypeAndPlurality(activeAttr, "User.active", "boolean", false)
        }

        and: "every declared writable attribute among userType, preferredLanguage, timezone, profileUrl, title, and active round-trips via POST and GET"
        Map<String, Object> submitted = [:]
        Map<String, String> returnedModes = [:]
        SINGULAR_ROUND_TRIP_CANDIDATES.each { String attrName, Object value ->
            Map attr = findAttr(userSchema.attributes as List<Map>, attrName)
            if (attr != null && isWritable(attr)) {
                String actualKey = attr.name as String
                submitted[actualKey] = value
                returnedModes[actualKey] = effectiveReturned(attr)
            }
        }

        if (!submitted.isEmpty()) {
            Response created = postUserPayload(submitted)
            assert created.statusCode() == 201 :
                "RFC 7643 4.1.1: POST /Users with declared writable singular attributes ${submitted.keySet()} must return 201 but was ${created.statusCode()}: ${created.asString()}"
            String userId = created.jsonPath().getString("id")
            assert userId : "RFC 7643 4.1.1: created User response missing id"

            Map fetched = fetchUserMap(userId)
            Map<String, Object> requestReturned = [:]
            submitted.each { String attrName, Object expectedVal ->
                String mode = returnedModes[attrName]
                if (mode == "never") {
                    return
                }
                if (mode == "request") {
                    requestReturned[attrName] = expectedVal
                } else {
                    assert fetched[attrName] == expectedVal :
                        "RFC 7643 4.1.1: User.${attrName} must round-trip accurately on GET; expected '${expectedVal}' but got '${fetched[attrName]}'"
                }
            }

            if (!requestReturned.isEmpty()) {
                Response explicitGet = scimRequest()
                    .queryParam("attributes", requestReturned.keySet().join(","))
                    .get("/Users/${userId}")
                assert explicitGet.statusCode() == 200 :
                    "RFC 7644 3.4.2.5: GET /Users/${userId} with explicit attributes must return 200 but was ${explicitGet.statusCode()}"
                Map explicitDoc = explicitGet.jsonPath().getMap("")
                requestReturned.each { String attrName, Object expectedVal ->
                    assert explicitDoc[attrName] == expectedVal :
                        "RFC 7643 4.1.1: returned='request' User.${attrName} must round-trip when requested via ?attributes; expected '${expectedVal}' but got '${explicitDoc[attrName]}'"
                }
            }
        }
    }

    // RFC 7643 section 4.1.2 (Multi-Valued Attributes), implicit MUST, lines 1241-1241
    // The following multi-valued attributes are defined.
    @SpecRef("RFC7643-4.1.2-imp-cf40b1")
    def "RFC7643-4.1.2-imp-cf40b1: Declared User multi-valued attributes match RFC 7643 4.1.2 type/plurality and writable entitlements/roles round-trip"() {
        given: "the core User schema from /Schemas"
        Map userSchema = fetchUserSchema()
        List<Map> userAttrs = userSchema.attributes as List<Map> ?: []

        expect: "every declared §4.1.2 multi-valued attribute is complex+multiValued and its declared sub-attributes match normative types"
        MULTI_VALUED_SUB_ATTRIBUTE_TYPES.each { String attrName, Map<String, String> expectedSubs ->
            Map attr = findAttr(userAttrs, attrName)
            if (attr != null) {
                assertTypeAndPlurality(attr, "User.${attrName}", "complex", true)
                List<Map> subs = attr.subAttributes as List<Map> ?: []
                expectedSubs.each { String subName, String expectedType ->
                    Map subAttr = findAttr(subs, subName)
                    if (subAttr != null) {
                        assertTypeAndPlurality(subAttr, "User.${attrName}.${subName}", expectedType, false)
                    }
                }
            }
        }

        and: "declared writable entitlements and/or roles round-trip accurately via POST and GET"
        Map<String, Object> submitted = [:]
        Map<String, String> returnedModes = [:]

        Map entitlementsAttr = findAttr(userAttrs, "entitlements")
        if (entitlementsAttr != null && isWritable(entitlementsAttr)) {
            String key = entitlementsAttr.name as String
            submitted[key] = [buildMultiValuedEntry(entitlementsAttr, "urn:example:entitlement:read", "application", true)]
            returnedModes[key] = effectiveReturned(entitlementsAttr)
        }

        Map rolesAttr = findAttr(userAttrs, "roles")
        if (rolesAttr != null && isWritable(rolesAttr)) {
            String key = rolesAttr.name as String
            submitted[key] = [buildMultiValuedEntry(rolesAttr, "Engineer", "functional", true)]
            returnedModes[key] = effectiveReturned(rolesAttr)
        }

        if (!submitted.isEmpty()) {
            Response created = postUserPayload(submitted)
            assert created.statusCode() == 201 :
                "RFC 7643 4.1.2: POST /Users with declared writable ${submitted.keySet()} must return 201 but was ${created.statusCode()}: ${created.asString()}"
            String userId = created.jsonPath().getString("id")
            assert userId : "RFC 7643 4.1.2: created User response missing id"

            Map fetched = fetchUserMap(userId)
            submitted.each { String attrName, Object expectedListObj ->
                String mode = returnedModes[attrName]
                if (mode == "never") {
                    return
                }
                Map targetDoc = fetched
                if (mode == "request") {
                    Response explicitGet = scimRequest()
                        .queryParam("attributes", attrName)
                        .get("/Users/${userId}")
                    assert explicitGet.statusCode() == 200 :
                        "RFC 7644 3.4.2.5: GET /Users/${userId}?attributes=${attrName} must return 200 but was ${explicitGet.statusCode()}"
                    targetDoc = explicitGet.jsonPath().getMap("")
                }

                Map expectedEntry = (expectedListObj as List<Map>)[0]
                List<Map> actualList = targetDoc[attrName] as List<Map>
                assert actualList != null && !actualList.isEmpty() :
                    "RFC 7643 4.1.2: User.${attrName} must be persisted and returned on GET, got ${actualList}"
                Map matched = actualList.find { Map item -> item.value == expectedEntry.value }
                assert matched != null :
                    "RFC 7643 4.1.2: User.${attrName} must contain submitted value '${expectedEntry.value}', got ${actualList}"
                if (expectedEntry.containsKey("type")) {
                    assert matched.type == expectedEntry.type :
                        "RFC 7643 4.1.2: User.${attrName}.type must round-trip as '${expectedEntry.type}', got '${matched.type}'"
                }
                if (expectedEntry.containsKey("primary")) {
                    assert matched.primary == expectedEntry.primary :
                        "RFC 7643 4.1.2: User.${attrName}.primary must round-trip as '${expectedEntry.primary}', got '${matched.primary}'"
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // helpers
    // ---------------------------------------------------------------------------------------------

    private Map fetchUserSchema() {
        Response r = scimRequest().get("/Schemas")
        assert r.statusCode() == 200 : "RFC 7644 4: GET /Schemas must return 200 but was ${r.statusCode()}"
        List<Map> resources = r.jsonPath().getList("Resources")
        assert resources != null && !resources.isEmpty() : "RFC 7644 4: GET /Schemas must list supported schemas"
        Map userSchema = resources.find { it.id == USER_SCHEMA }
        assert userSchema != null : "RFC 7643 4.1: /Schemas must include core User schema ${USER_SCHEMA}"
        return userSchema
    }

    private static Map findAttr(List<Map> attrs, String name) {
        return attrs?.find { Map a -> a.name?.toString()?.equalsIgnoreCase(name) }
    }

    private static String effectiveType(Map attr) {
        return attr.containsKey("type") ? (attr.type as String) : "string"
    }

    private static boolean effectiveMultiValued(Map attr) {
        if (!attr.containsKey("multiValued")) {
            return false
        }
        assert attr.multiValued instanceof Boolean :
            "RFC 7643 7: ${attr.name}.multiValued must be a Boolean but was ${attr.multiValued?.getClass()?.simpleName} (${attr.multiValued})"
        return attr.multiValued as Boolean
    }

    private static String effectiveMutability(Map attr) {
        return attr.containsKey("mutability") ? (attr.mutability as String) : "readWrite"
    }

    private static String effectiveReturned(Map attr) {
        return attr.containsKey("returned") ? (attr.returned as String) : "default"
    }

    private static boolean isWritable(Map attr) {
        String mut = effectiveMutability(attr)
        return mut != "readOnly" && mut != "writeOnly"
    }

    private static void assertTypeAndPlurality(Map attr, String path, String expectedType, boolean expectedMultiValued) {
        String actualType = effectiveType(attr)
        assert actualType == expectedType :
            "RFC 7643 4.1: ${path} must have effective type='${expectedType}' but was '${actualType}'"
        boolean actualMultiValued = effectiveMultiValued(attr)
        assert actualMultiValued == expectedMultiValued :
            "RFC 7643 4.1: ${path} must have multiValued=${expectedMultiValued} but was ${actualMultiValued}"
    }

    private static Map buildMultiValuedEntry(Map parentAttr, String val, String typeVal, boolean primaryVal) {
        List<Map> subs = parentAttr.subAttributes as List<Map> ?: []
        Map entry = [value: val]
        Map typeSub = findAttr(subs, "type")
        if (typeSub != null && isWritable(typeSub)) {
            entry.type = typeVal
        }
        Map primarySub = findAttr(subs, "primary")
        if (primarySub != null && isWritable(primarySub)) {
            entry.primary = primaryVal
        }
        return entry
    }

    private Response postUserPayload(Map extra) {
        Map payload = [schemas: [USER_SCHEMA], userName: "rfc7643imp_${uniqueTag('u')}".toString()] + extra
        Response r = scimRequest().body(JsonOutput.toJson(payload)).post("/Users")
        if (r.statusCode() == 201) {
            String id = r.jsonPath().getString("id")
            if (id) {
                createdUserIds << id
            }
        }
        return r
    }

    private Map fetchUserMap(String userId) {
        Response r = scimRequest().get("/Users/${userId}")
        assert r.statusCode() == 200 : "RFC 7644 3.4.1: GET /Users/${userId} must return 200 but was ${r.statusCode()}"
        return r.jsonPath().getMap("")
    }
}
