package de.palsoftware.scim.validator.specs

import de.palsoftware.scim.validator.base.ScimBaseSpec
import de.palsoftware.scim.validator.base.spec.RequiresCapability
import de.palsoftware.scim.validator.base.spec.SpecRef
import groovy.json.JsonOutput
import io.restassured.response.Response

/**
 * RFC 7643 §4.2 & §4.3: Implicit normative requirements for core "Group" resource
 * schema and "Enterprise User" schema extension attribute data types, plurality,
 * and dynamic round-trip persistence for declared writable Enterprise User attributes.
 *
 * Characteristic rules already covered by keyword requirements
 * (RFC7643-4.2-36465a, RFC7643-4.2-7e6adc, RFC7643-4.2-221a0c, RFC7643-4.3-5afea2)
 * are intentionally NOT duplicated here.
 */
class Rfc7643GroupEnterpriseSchemaImplicitSpec extends ScimBaseSpec {

    private static final Map<String, String> GROUP_MEMBERS_SUB_ATTRIBUTE_TYPES = [
        value  : "string",
        '$ref' : "reference",
        type   : "string",
        display: "string"
    ]

    private static final Map<String, String> ENTERPRISE_STRING_ROUND_TRIP_VALUES = [
        employeeNumber: "EMP-764301",
        costCenter    : "CC-4300",
        organization  : "Acme Identity Corp",
        division      : "Platform Engineering",
        department    : "Directory Services"
    ]

    private static final Map<String, String> ENTERPRISE_MANAGER_SUB_ATTRIBUTE_TYPES = [
        value      : "string",
        '$ref'     : "reference",
        displayName: "string"
    ]

    // RFC 7643 section 4.2 ("Group" Resource Schema), implicit MUST, lines 1385-1386
    // SCIM provides a schema for representing groups, identified using the following schema URI:
    // "urn:ietf:params:scim:schemas:core:2.0:Group".
    @SpecRef("RFC7643-4.2-imp-aace92")
    def "RFC7643-4.2-imp-aace92: Group schema declares displayName as singular string and any declared members match RFC 7643 4.2 types and plurality"() {
        given: "the core Group schema from /Schemas"
        Map groupSchema = fetchSchema(GROUP_SCHEMA, "RFC 7643 4.2")
        List<Map> groupAttrs = groupSchema.attributes as List<Map> ?: []

        expect: "displayName is declared as a singular string"
        Map displayNameAttr = findAttr(groupAttrs, "displayName")
        assert displayNameAttr != null : "RFC 7643 4.2: Group schema must declare displayName"
        assertTypeAndPlurality(displayNameAttr, "Group.displayName", "string", false, "RFC 7643 4.2")

        and: "when optional members is declared, it is a multi-valued complex attribute with normatively typed singular sub-attributes"
        Map membersAttr = findAttr(groupAttrs, "members")
        if (membersAttr != null) {
            assertTypeAndPlurality(membersAttr, "Group.members", "complex", true, "RFC 7643 4.2")
            List<Map> memberSubs = membersAttr.subAttributes as List<Map> ?: []
            GROUP_MEMBERS_SUB_ATTRIBUTE_TYPES.each { String subName, String expectedType ->
                Map subAttr = findAttr(memberSubs, subName)
                if (subAttr != null) {
                    assertTypeAndPlurality(subAttr, "Group.members.${subName}", expectedType, false, "RFC 7643 4.2")
                }
            }
        }
    }

    // RFC 7643 section 4.3 (Enterprise User Schema Extension), implicit MUST, lines 1432-1436
    // The enterprise User extension is identified using the following schema URI:
    // "urn:ietf:params:scim:schemas:extension:enterprise:2.0:User".
    // The following singular attributes are defined:
    @SpecRef("RFC7643-4.3-imp-13ab8c")
    @RequiresCapability("enterprise")
    def "RFC7643-4.3-imp-13ab8c: Declared Enterprise User attributes match RFC 7643 4.3 types/plurality and writable string attributes round-trip"() {
        given: "the Enterprise User extension schema from /Schemas"
        Map enterpriseSchema = fetchSchema(ENTERPRISE_USER_SCHEMA, "RFC 7643 4.3")
        List<Map> enterpriseAttrs = enterpriseSchema.attributes as List<Map> ?: []

        expect: "every declared Enterprise User string attribute has effective type='string' and multiValued=false"
        ENTERPRISE_STRING_ROUND_TRIP_VALUES.keySet().each { String attrName ->
            Map attr = findAttr(enterpriseAttrs, attrName)
            if (attr != null) {
                assertTypeAndPlurality(attr, "EnterpriseUser.${attrName}", "string", false, "RFC 7643 4.3")
            }
        }

        and: "when manager is declared, it is a singular complex attribute with normatively typed singular sub-attributes"
        Map managerAttr = findAttr(enterpriseAttrs, "manager")
        if (managerAttr != null) {
            assertTypeAndPlurality(managerAttr, "EnterpriseUser.manager", "complex", false, "RFC 7643 4.3")
            List<Map> managerSubs = managerAttr.subAttributes as List<Map> ?: []
            ENTERPRISE_MANAGER_SUB_ATTRIBUTE_TYPES.each { String subName, String expectedType ->
                Map subAttr = findAttr(managerSubs, subName)
                if (subAttr != null) {
                    assertTypeAndPlurality(subAttr, "EnterpriseUser.manager.${subName}", expectedType, false, "RFC 7643 4.3")
                }
            }
        }

        and: "every declared writable attribute among employeeNumber, costCenter, organization, division, and department round-trips via POST and GET"
        Map<String, Object> submitted = [:]
        Map<String, String> mutabilityModes = [:]
        Map<String, String> returnedModes = [:]

        ENTERPRISE_STRING_ROUND_TRIP_VALUES.each { String attrName, String value ->
            Map attr = findAttr(enterpriseAttrs, attrName)
            if (attr != null) {
                String mut = effectiveMutability(attr)
                if (mut != "readOnly") {
                    String actualKey = attr.name as String
                    submitted[actualKey] = value
                    mutabilityModes[actualKey] = mut
                    returnedModes[actualKey] = effectiveReturned(attr)
                }
            }
        }

        if (!submitted.isEmpty()) {
            Response created = postEnterpriseUser(submitted)
            assert created.statusCode() == 201 :
                "RFC 7643 4.3: POST /Users with declared writable Enterprise User attributes ${submitted.keySet()} must return 201 but was ${created.statusCode()}: ${created.asString()}"
            String userId = created.jsonPath().getString("id")
            assert userId : "RFC 7643 4.3: created Enterprise User response missing id"

            Map fetched = fetchUserMap(userId)
            Map fetchedExt = fetched[ENTERPRISE_USER_SCHEMA] as Map
            Map<String, Object> requestReturned = [:]

            submitted.each { String attrName, Object expectedVal ->
                String mut = mutabilityModes[attrName]
                String ret = returnedModes[attrName]
                if (mut == "writeOnly" || ret == "never") {
                    return
                }
                if (ret == "request") {
                    requestReturned[attrName] = expectedVal
                } else {
                    assert fetchedExt != null :
                        "RFC 7643 4.3: GET /Users/${userId} must include ${ENTERPRISE_USER_SCHEMA} extension object"
                    assert fetchedExt[attrName] == expectedVal :
                        "RFC 7643 4.3: EnterpriseUser.${attrName} must round-trip accurately on GET; expected '${expectedVal}' but got '${fetchedExt[attrName]}'"
                }
            }

            if (!requestReturned.isEmpty()) {
                String attrParam = requestReturned.keySet().collect { "${ENTERPRISE_USER_SCHEMA}:${it}" }.join(",")
                Response explicitGet = scimRequest()
                    .queryParam("attributes", attrParam)
                    .get("/Users/${userId}")
                assert explicitGet.statusCode() == 200 :
                    "RFC 7644 3.4.2.5: GET /Users/${userId} with explicit enterprise attributes must return 200 but was ${explicitGet.statusCode()}"
                Map explicitExt = explicitGet.jsonPath().getMap("")[ENTERPRISE_USER_SCHEMA] as Map
                assert explicitExt != null :
                    "RFC 7643 4.3: GET /Users/${userId}?attributes=${attrParam} must include ${ENTERPRISE_USER_SCHEMA} extension object"
                requestReturned.each { String attrName, Object expectedVal ->
                    assert explicitExt[attrName] == expectedVal :
                        "RFC 7643 4.3: returned='request' EnterpriseUser.${attrName} must round-trip when requested via ?attributes; expected '${expectedVal}' but got '${explicitExt[attrName]}'"
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // helpers
    // ---------------------------------------------------------------------------------------------

    private Map fetchSchema(String schemaId, String rfcRef) {
        Response r = scimRequest().get("/Schemas")
        assert r.statusCode() == 200 : "RFC 7644 4: GET /Schemas must return 200 but was ${r.statusCode()}"
        List<Map> resources = r.jsonPath().getList("Resources")
        assert resources != null && !resources.isEmpty() : "RFC 7644 4: GET /Schemas must list supported schemas"
        Map schema = resources.find { it.id == schemaId }
        assert schema != null : "${rfcRef}: /Schemas must include schema ${schemaId}"
        return schema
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

    private static void assertTypeAndPlurality(Map attr, String path, String expectedType, boolean expectedMultiValued, String rfcRef) {
        String actualType = effectiveType(attr)
        assert actualType == expectedType :
            "${rfcRef}: ${path} must have effective type='${expectedType}' but was '${actualType}'"
        boolean actualMultiValued = effectiveMultiValued(attr)
        assert actualMultiValued == expectedMultiValued :
            "${rfcRef}: ${path} must have multiValued=${expectedMultiValued} but was ${actualMultiValued}"
    }

    private Response postEnterpriseUser(Map enterpriseAttrs) {
        Map payload = [
            schemas                 : [USER_SCHEMA, ENTERPRISE_USER_SCHEMA],
            userName                : "rfc7643ent_${uniqueTag('u')}".toString(),
            (ENTERPRISE_USER_SCHEMA): enterpriseAttrs
        ]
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
