package de.palsoftware.scim.validator.specs

import de.palsoftware.scim.validator.base.ScimBaseSpec
import de.palsoftware.scim.validator.base.spec.SpecRef
import groovy.json.JsonOutput
import io.restassured.response.Response
import org.opentest4j.TestAbortedException

/**
 * RFC 7643 §2.2 & §7: Implicit normative requirements for attribute characteristic defaults,
 * closed schema characteristic vocabularies, referenceTypes constraints, and returned="request" behavior.
 */
class Rfc7643SchemaCharacteristicsImplicitSpec extends ScimBaseSpec {

    private static final Set<String> VALID_TYPES = [
        "string", "boolean", "decimal", "integer", "dateTime", "binary", "reference", "complex"
    ] as Set<String>

    private static final Set<String> VALID_MUTABILITIES = [
        "readOnly", "readWrite", "immutable", "writeOnly"
    ] as Set<String>

    private static final Set<String> VALID_RETURNED = [
        "always", "never", "default", "request"
    ] as Set<String>

    private static final Set<String> VALID_UNIQUENESS = [
        "none", "server", "global"
    ] as Set<String>

    // RFC 7643 section 2.2 (Attribute Characteristics), implicit MUST, lines 419-420
    // If not otherwise stated in Section 7, SCIM attributes have the following characteristics:
    @SpecRef("RFC7643-2.2-imp-97b4cd")
    def "RFC7643-2.2-imp-97b4cd: Attribute characteristic defaults and boolean flag types per RFC 7643 2.2"() {
        expect:
        List<Map> schemas = fetchSchemas()
        List<Map> flattened = flattenAttributes(schemas)
        assert !flattened.isEmpty() : "RFC 7643 2.2: /Schemas must define attributes"

        flattened.each { Map f ->
            Map a = f.attr as Map
            String path = f.path as String

            // Explicit boolean characteristics must be JSON Booleans
            if (a.containsKey("required")) {
                assert a.required instanceof Boolean :
                    "RFC 7643 2.2/7: ${path}.required must be a Boolean when present but was ${a.required?.getClass()?.simpleName} (${a.required})"
            }
            if (a.containsKey("caseExact")) {
                assert a.caseExact instanceof Boolean :
                    "RFC 7643 2.2/7: ${path}.caseExact must be a Boolean when present but was ${a.caseExact?.getClass()?.simpleName} (${a.caseExact})"
            }
            if (a.containsKey("multiValued")) {
                assert a.multiValued instanceof Boolean :
                    "RFC 7643 2.2/7: ${path}.multiValued must be a Boolean when present but was ${a.multiValued?.getClass()?.simpleName} (${a.multiValued})"
            }

            // Apply RFC 7643 §2.2 defaults whenever optional characteristics are omitted
            String effectiveType = a.containsKey("type") ? (a.type as String) : "string"
            String effectiveMutability = a.containsKey("mutability") ? (a.mutability as String) : "readWrite"
            String effectiveReturned = a.containsKey("returned") ? (a.returned as String) : "default"
            String effectiveUniqueness = a.containsKey("uniqueness") ? (a.uniqueness as String) : "none"

            assert VALID_TYPES.contains(effectiveType) :
                "RFC 7643 2.2/7: ${path} effective type '${effectiveType}' is not a valid SCIM type"
            assert VALID_MUTABILITIES.contains(effectiveMutability) :
                "RFC 7643 2.2/7: ${path} effective mutability '${effectiveMutability}' is not a valid SCIM mutability"
            assert VALID_RETURNED.contains(effectiveReturned) :
                "RFC 7643 2.2/7: ${path} effective returned '${effectiveReturned}' is not a valid SCIM returned value"
            assert VALID_UNIQUENESS.contains(effectiveUniqueness) :
                "RFC 7643 2.2/7: ${path} effective uniqueness '${effectiveUniqueness}' is not a valid SCIM uniqueness"
        }

        // Runtime verification: any core User single-valued string attribute omitting mutability or returned
        // must honor §2.2 defaults (mutability="readWrite", returned="default") on POST/PUT/GET.
        Map userSchema = schemas.find { it.id == USER_SCHEMA }
        List<Map> omittedUserAttrs = (userSchema?.attributes as List<Map> ?: []).findAll { Map a ->
            String name = a.name as String
            boolean omitsMutability = !a.containsKey("mutability")
            boolean omitsReturned = !a.containsKey("returned")
            String effType = a.containsKey("type") ? (a.type as String) : "string"
            boolean multi = a.containsKey("multiValued") ? (a.multiValued as Boolean) : false
            String effMut = a.containsKey("mutability") ? (a.mutability as String) : "readWrite"
            (omitsMutability || omitsReturned) &&
                !(name in ["id", "meta", "schemas", "userName", "password"]) &&
                effType == "string" && !multi && effMut == "readWrite"
        }

        for (Map a : omittedUserAttrs.take(2)) {
            String attrName = a.name as String
            String effReturned = a.containsKey("returned") ? (a.returned as String) : "default"
            String v1 = "def1_${uniq()}"
            String v2 = "def2_${uniq()}"

            Response created = createUser([(attrName): v1])
            assert created.statusCode() == 201 :
                "RFC 7643 2.2: User.${attrName} (omitting mutability/returned) must be writable on POST, got ${created.statusCode()}"
            String id = created.jsonPath().getString("id")
            String userName = created.jsonPath().getString("userName")
            if (effReturned == "default") {
                assert created.jsonPath().getString(attrName) == v1 :
                    "RFC 7643 2.2: User.${attrName} with default returned='default' must be returned on POST"
            }

            Response got1 = scimRequest().get("/Users/${id}")
            assert got1.statusCode() == 200
            if (effReturned == "default") {
                assert got1.jsonPath().getString(attrName) == v1 :
                    "RFC 7643 2.2: User.${attrName} with default returned='default' must be returned on GET"
            }

            Response put = scimRequest()
                .body(JsonOutput.toJson([schemas: [USER_SCHEMA], userName: userName, (attrName): v2]))
                .put("/Users/${id}")
            assert put.statusCode() == 200 :
                "RFC 7643 2.2: User.${attrName} with default mutability='readWrite' must be updatable on PUT, got ${put.statusCode()}"

            Response got2 = scimRequest().get("/Users/${id}")
            assert got2.statusCode() == 200
            if (effReturned == "default") {
                assert got2.jsonPath().getString(attrName) == v2 :
                    "RFC 7643 2.2: User.${attrName} must reflect updated value '${v2}' on GET, got '${got2.jsonPath().getString(attrName)}'"
            }
        }
    }

    // RFC 7643 section 7 (Schema Definition), implicit MUST, lines 1717-1719
    // Valid values are "string", "boolean", "decimal", "integer", "dateTime", "reference", "binary", and "complex".
    @SpecRef("RFC7643-7-imp-859ff2")
    def "RFC7643-7-imp-859ff2: Closed characteristic vocabularies and referenceTypes constraints across /Schemas"() {
        expect:
        List<Map> schemas = fetchSchemas()
        Set<String> declaredResourceTypes = fetchResourceTypeNames()
        Set<String> allowedReferenceTypes = (["external", "uri"] as Set<String>) + declaredResourceTypes

        List<Map> flattened = flattenAttributes(schemas)
        assert !flattened.isEmpty() : "RFC 7643 7: /Schemas must define attributes"

        flattened.each { Map f ->
            Map a = f.attr as Map
            String path = f.path as String

            if (a.containsKey("type")) {
                assert a.type instanceof String && VALID_TYPES.contains(a.type) :
                    "RFC 7643 7: ${path}.type '${a.type}' is not in closed vocabulary ${VALID_TYPES}"
            }
            if (a.containsKey("mutability")) {
                assert a.mutability instanceof String && VALID_MUTABILITIES.contains(a.mutability) :
                    "RFC 7643 7: ${path}.mutability '${a.mutability}' is not in closed vocabulary ${VALID_MUTABILITIES}"
            }
            if (a.containsKey("returned")) {
                assert a.returned instanceof String && VALID_RETURNED.contains(a.returned) :
                    "RFC 7643 7: ${path}.returned '${a.returned}' is not in closed vocabulary ${VALID_RETURNED}"
            }
            if (a.containsKey("uniqueness")) {
                assert a.uniqueness instanceof String && VALID_UNIQUENESS.contains(a.uniqueness) :
                    "RFC 7643 7: ${path}.uniqueness '${a.uniqueness}' is not in closed vocabulary ${VALID_UNIQUENESS}"
            }
            if (a.containsKey("referenceTypes")) {
                assert a.type == "reference" :
                    "RFC 7643 7: ${path} declares referenceTypes=${a.referenceTypes} but has type='${a.type}' (only applicable to type 'reference')"
                assert a.referenceTypes instanceof List && !(a.referenceTypes as List).isEmpty() :
                    "RFC 7643 7: ${path}.referenceTypes must be a non-empty list of strings when present, got ${a.referenceTypes}"
                (a.referenceTypes as List).each { Object rt ->
                    assert rt instanceof String && !(rt as String).isBlank() :
                        "RFC 7643 7: ${path}.referenceTypes entry must be a non-blank string, got ${rt}"
                    assert allowedReferenceTypes.contains(rt) :
                        "RFC 7643 7: ${path}.referenceTypes entry '${rt}' is not in allowed values ${allowedReferenceTypes}"
                }
            }
        }
    }

    // RFC 7643 section 7 (Schema Definition), implicit MUST, lines 1808-1812
    // The attribute is returned in response to any PUT, POST, or PATCH operations if the attribute was specified by the client...
    @SpecRef("RFC7643-7-imp-9a1eb1")
    def "RFC7643-7-imp-9a1eb1: returned='request' attributes are echoed on POST, omitted on default GET, and returned when requested via attributes"() {
        expect:
        Map target = findWritableReturnedRequestAttribute()
        if (target == null) {
            throw new TestAbortedException("Server declares no writable top-level User/Group attribute with returned='request'")
        }
        String attrName = target.name as String
        String attrType = target.type as String
        String endpoint = target.endpoint as String

        Object submittedValue
        if (attrType == "boolean") {
            submittedValue = true
        } else if (attrType == "integer") {
            submittedValue = 42
        } else {
            submittedValue = "req_${uniq()}"
        }

        Response created
        if (target.resource == "Group") {
            Map createPayload = [schemas: [GROUP_SCHEMA], displayName: "req_grp_${uniq()}"]
            createPayload[attrName] = submittedValue
            created = scimRequestQuiet().body(JsonOutput.toJson(createPayload)).post("/Groups")
            if (created.statusCode() == 201) {
                String gid = created.jsonPath().getString("id")
                if (gid) createdGroupIds << gid
            }
        } else {
            created = createUser([(attrName): submittedValue])
        }
        assert created.statusCode() == 201 :
            "RFC 7643 7: creating ${target.resource} with returned='request' attribute '${attrName}' must return 201 but was ${created.statusCode()}"
        String id = created.jsonPath().getString("id")
        assert id : "RFC 7643 7: created ${target.resource} missing id"

        // Half 1: POST response MUST echo the submitted attribute value
        assert created.jsonPath().get(attrName) == submittedValue :
            "RFC 7643 7: returned='request' attribute ${target.resource}.${attrName} must be returned in POST response when specified by client; expected '${submittedValue}' got '${created.jsonPath().get(attrName)}'"

        // Half 2a: Default GET MUST omit the returned='request' attribute
        Response defaultGet = scimRequest().get("${endpoint}/${id}")
        assert defaultGet.statusCode() == 200 :
            "RFC 7644 3.4.1: GET ${endpoint}/${id} must return 200 but was ${defaultGet.statusCode()}"
        Map defaultDoc = defaultGet.jsonPath().getMap("")
        assert !defaultDoc.containsKey(attrName) || defaultDoc[attrName] == null :
            "RFC 7643 7: returned='request' attribute ${target.resource}.${attrName} must be omitted from default GET response, but got '${defaultDoc[attrName]}'"

        // Half 2b: GET ?attributes=<attr> MUST return the attribute
        Response explicitGet = scimRequest().queryParam("attributes", attrName).get("${endpoint}/${id}")
        assert explicitGet.statusCode() == 200 :
            "RFC 7644 3.4.2.5: GET ${endpoint}/${id}?attributes=${attrName} must return 200 but was ${explicitGet.statusCode()}"
        assert explicitGet.jsonPath().get(attrName) == submittedValue :
            "RFC 7643 7: returned='request' attribute ${target.resource}.${attrName} must be returned when requested via ?attributes=${attrName}; expected '${submittedValue}' got '${explicitGet.jsonPath().get(attrName)}'"
    }

    // ---------------------------------------------------------------------------------------------
    // helpers
    // ---------------------------------------------------------------------------------------------

    protected List<Map> fetchSchemas() {
        Response r = scimRequest().get("/Schemas")
        assert r.statusCode() == 200 : "RFC 7644 4: GET /Schemas must return 200 but was ${r.statusCode()}"
        List<Map> resources = r.jsonPath().getList("Resources")
        assert resources != null && !resources.isEmpty() : "RFC 7644 4: GET /Schemas must list the supported schemas"
        return resources
    }

    protected Set<String> fetchResourceTypeNames() {
        Response r = scimRequest().get("/ResourceTypes")
        assert r.statusCode() == 200 : "RFC 7644 4: GET /ResourceTypes must return 200 but was ${r.statusCode()}"
        List<Map> resources = r.jsonPath().getList("Resources")
        assert resources != null && !resources.isEmpty() : "RFC 7644 4: GET /ResourceTypes must list supported resource types"
        return resources.collect { it.name as String }.findAll { it != null && !it.isBlank() } as Set<String>
    }

    protected static List<Map> flattenAttributes(List<Map> schemas) {
        List<Map> out = []
        schemas.each { Map s -> walkAttributes(s.id as String, s.attributes as List<Map>, s.id as String, 1, out) }
        return out
    }

    private static void walkAttributes(String schemaId, List<Map> attrs, String prefix, int depth, List<Map> out) {
        attrs?.each { Map a ->
            String path = "${prefix}:${a.name}"
            out << [schema: schemaId, path: path, depth: depth, attr: a]
            if (a.subAttributes instanceof List) {
                walkAttributes(schemaId, a.subAttributes as List<Map>, path, depth + 1, out)
            }
        }
    }

    protected Map findWritableReturnedRequestAttribute() {
        List<Map> schemas = fetchSchemas()
        List<Map<String, String>> candidates = [
            [resource: "User", endpoint: "/Users", schema: USER_SCHEMA],
            [resource: "Group", endpoint: "/Groups", schema: GROUP_SCHEMA]
        ]
        for (Map<String, String> candidate : candidates) {
            Map schema = schemas.find { it.id == candidate.schema }
            List<Map> attrs = schema?.attributes as List<Map>
            if (!attrs) continue
            for (Map a : attrs) {
                String name = a.name?.toString()?.trim()
                if (!name || name in ["id", "meta", "schemas"]) continue
                String returned = a.returned?.toString()?.trim()
                String mutability = (a.mutability ?: "readWrite").toString().trim()
                String type = (a.type ?: "string").toString().trim()
                boolean multiValued = asBoolean(a.multiValued, false)
                if (returned == "request"
                    && (mutability in ["readWrite", "immutable"])
                    && !multiValued
                    && (type in ["string", "boolean", "integer"])) {
                    return [
                        resource: candidate.resource,
                        endpoint: candidate.endpoint,
                        schema  : candidate.schema,
                        name    : name,
                        type    : type
                    ]
                }
            }
        }
        return null
    }
}
