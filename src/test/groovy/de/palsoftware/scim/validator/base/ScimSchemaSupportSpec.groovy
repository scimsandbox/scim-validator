package de.palsoftware.scim.validator.base

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import de.palsoftware.scim.validator.specs.Rfc7643AttributeModelSpec
import de.palsoftware.scim.validator.specs.Rfc7643CommonAttributesSpec
import de.palsoftware.scim.validator.specs.Rfc7643ResourceTypeSpec
import de.palsoftware.scim.validator.specs.Rfc7643SchemaDefinitionSpec
import de.palsoftware.scim.validator.specs.Rfc7643UserGroupSchemasSpec
import de.palsoftware.scim.validator.specs.Rfc7643UserSchemaImplicitSpec
import de.palsoftware.scim.validator.specs.Rfc7644FilteringSpec
import de.palsoftware.scim.validator.specs.Rfc7644FormatsSpec
import de.palsoftware.scim.validator.specs.Rfc7644LifecycleImplicitSpec
import de.palsoftware.scim.validator.specs.Rfc7644PatchSpec
import de.palsoftware.scim.validator.specs.Rfc7644ResourcesSpec
import de.palsoftware.scim.validator.specs.Rfc7644VersioningImplicitSpec
import de.palsoftware.scim.validator.specs.Rfc7644VersioningSpec
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import net.datafaker.Faker
import org.junit.platform.engine.discovery.DiscoverySelectors
import org.junit.platform.launcher.LauncherDiscoveryRequest
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.platform.launcher.listeners.SummaryGeneratingListener
import org.junit.platform.launcher.listeners.TestExecutionSummary
import spock.lang.Specification

import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit and mock-server compliance tests verifying schema-aware payload synthesis
 * when a target SCIM server declares additional required attributes (such as
 * User.name, name.givenName, name.familyName) or required schemaExtensions.
 */
class ScimSchemaSupportSpec extends Specification {

    private static final String USER_SCHEMA = ScimBaseSpec.USER_SCHEMA
    private static final String GROUP_SCHEMA = ScimBaseSpec.GROUP_SCHEMA
    private static final String ENTERPRISE_SCHEMA = ScimBaseSpec.ENTERPRISE_USER_SCHEMA
    private static final String REQ_EXT_SCHEMA = "urn:example:scim:ext:strict:2.0:User"
    private static final String LAZY_EXT_SCHEMA = "urn:example:scim:ext:lazy:2.0:User"
    private static final String MISSING_EXT_SCHEMA = "urn:example:scim:ext:missing:2.0:User"
    private static final String LIST_SCHEMA = ScimBaseSpec.LIST_RESPONSE_SCHEMA
    private static final String ERROR_SCHEMA = ScimBaseSpec.ERROR_SCHEMA

    private HttpServer server
    private String baseUrl
    private final Map<String, Map<String, Object>> users = new ConcurrentHashMap<>()
    private final Map<String, Map<String, Object>> groups = new ConcurrentHashMap<>()
    private final AtomicBoolean requireCustomExtension = new AtomicBoolean(false)
    private final AtomicBoolean listDiscoveryEndpointsReturn404 = new AtomicBoolean(false)
    private final AtomicBoolean omitRequiredExtFromSchemaList = new AtomicBoolean(false)
    private final AtomicBoolean omitUserFromResourceTypesList = new AtomicBoolean(false)
    private final AtomicBoolean omitEnterpriseFromSchemaList = new AtomicBoolean(false)
    private final AtomicBoolean requireEnterpriseCostCenter = new AtomicBoolean(false)
    private final AtomicBoolean requireImmutableTenantId = new AtomicBoolean(false)
    private final AtomicBoolean defaultActiveTrue = new AtomicBoolean(false)
    private final AtomicBoolean uppercaseDiscoveryKeys = new AtomicBoolean(false)
    private final AtomicInteger singleExtSchemaFetchCount = new AtomicInteger(0)
    private final AtomicInteger singleUserRtFetchCount = new AtomicInteger(0)
    private final AtomicInteger singleEnterpriseSchemaFetchCount = new AtomicInteger(0)
    private final AtomicInteger lazyExtSchemaFetchCount = new AtomicInteger(0)
    private final AtomicInteger missingExtSchemaFetchCount = new AtomicInteger(0)
    private final AtomicInteger versionCounter = new AtomicInteger(1)

    def setup() {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        baseUrl = "http://127.0.0.1:${server.address.port}/scim/v2"
        server.createContext("/scim/v2") { HttpExchange ex -> handleRequest(ex) }
        server.start()
    }

    def cleanup() {
        ScimBaseSpec.resetRunState()
        ScimRunContext.endRun()
        ValidatorConfiguration.clearRunOverrides()
        server?.stop(0)
        users.clear()
        groups.clear()
        omitRequiredExtFromSchemaList.set(false)
        omitUserFromResourceTypesList.set(false)
        omitEnterpriseFromSchemaList.set(false)
        requireEnterpriseCostCenter.set(false)
        requireImmutableTenantId.set(false)
        defaultActiveTrue.set(false)
        uppercaseDiscoveryKeys.set(false)
        singleExtSchemaFetchCount.set(0)
        singleUserRtFetchCount.set(0)
        singleEnterpriseSchemaFetchCount.set(0)
        lazyExtSchemaFetchCount.set(0)
        missingExtSchemaFetchCount.set(0)
    }

    def "ScimSchemaSupport synthesizes required complex sub-attributes, preserves caller overrides, and never mutates input maps"() {
        given:
        Map<String, Map<String, Object>> schemas = [
            (USER_SCHEMA): buildStrictUserSchema()
        ]
        Faker faker = new Faker()

        when: "applying required attributes to a minimal user payload"
        Map<String, Object> minimal = new LinkedHashMap<>([
            schemas : [USER_SCHEMA],
            userName: "alice@example.com"
        ])
        ScimSchemaSupport.applyRequiredSchemaAttributes(minimal, "User", USER_SCHEMA, schemas, [:], "abcd1234", faker, "https://scim.example.test/v2")

        then: "required name.givenName and name.familyName are synthesized while optional attributes remain omitted"
        minimal.userName == "alice@example.com"
        minimal.name instanceof Map
        minimal.name.givenName instanceof String && !((String) minimal.name.givenName).isBlank()
        minimal.name.familyName instanceof String && !((String) minimal.name.familyName).isBlank()
        !minimal.name.containsKey("middleName")
        !minimal.containsKey("title")
        !minimal.containsKey("id")

        when: "applying required attributes to a payload with an unmodifiable partial name map"
        Map<String, Object> immutableName = Map.of("formatted", "Ms. Barbara Jensen")
        Map<String, Object> partial = new LinkedHashMap<>([
            schemas : [USER_SCHEMA],
            userName: "barbara@example.com",
            name    : immutableName
        ])
        ScimSchemaSupport.applyRequiredSchemaAttributes(partial, "User", USER_SCHEMA, schemas, [:], "ef567890", faker)

        then: "formatted is preserved, missing required sub-attributes are added to a fresh copy, and input map is untouched"
        immutableName.size() == 1
        partial.name.formatted == "Ms. Barbara Jensen"
        partial.name.givenName instanceof String && !((String) partial.name.givenName).isBlank()
        partial.name.familyName instanceof String && !((String) partial.name.familyName).isBlank()

        when: "fillComplexSubAttributes is false"
        Map<String, Object> noFill = new LinkedHashMap<>([
            schemas : [USER_SCHEMA],
            userName: "carol@example.com",
            name    : [formatted: "Carol Only"]
        ])
        ScimSchemaSupport.applyRequiredSchemaAttributes(noFill, "User", USER_SCHEMA, schemas, [:], "11223344", faker, null, true, false)

        then: "partial complex map is left untouched"
        noFill.name == [formatted: "Carol Only"]

        when: "caller provides value-only or ref-only manager when both manager.value and manager.\$ref are required"
        Map<String, Map<String, Object>> entSchemas = [
            (USER_SCHEMA)      : buildStrictUserSchema(),
            (ENTERPRISE_SCHEMA): [
                id        : ENTERPRISE_SCHEMA,
                attributes: [
                    [name: "manager", type: "complex", multiValued: false, required: false, mutability: "readWrite", subAttributes: [
                        [name: "value", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                        [name: '$ref', type: "reference", multiValued: false, required: true, referenceTypes: ["User"], mutability: "readWrite"]
                    ]]
                ]
            ]
        ]
        Map<String, Object> byValue = new LinkedHashMap<>([
            schemas            : [USER_SCHEMA, ENTERPRISE_SCHEMA],
            userName           : "emp1@example.com",
            (ENTERPRISE_SCHEMA): [manager: [value: "mgr-123"]]
        ])
        Map<String, Object> byRef = new LinkedHashMap<>([
            schemas            : [USER_SCHEMA, ENTERPRISE_SCHEMA],
            userName           : "emp2@example.com",
            (ENTERPRISE_SCHEMA): [manager: ['$ref': "https://scim.example.test/v2/Users/mgr-123"]]
        ])
        ScimSchemaSupport.applyRequiredSchemaAttributes(byValue, "User", USER_SCHEMA, entSchemas, [:], "aaa11111", faker, "https://scim.example.test/v2")
        ScimSchemaSupport.applyRequiredSchemaAttributes(byRef, "User", USER_SCHEMA, entSchemas, [:], "bbb22222", faker, "https://scim.example.test/v2")

        then: "coupled value/\$ref counterparts are both present and refer to the exact same resource id"
        byValue[ENTERPRISE_SCHEMA].manager == [value: "mgr-123", '$ref': "https://scim.example.test/v2/Users/mgr-123"]
        byRef[ENTERPRISE_SCHEMA].manager == ['$ref': "https://scim.example.test/v2/Users/mgr-123", value: "mgr-123"]
        byValue.name.givenName && byValue.name.familyName
    }

    def "ScimSchemaSupport synthesizes all SCIM data types, canonicalValues, uniqueness, multiValued, and required extensions"() {
        given:
        Map<String, Object> richUserSchema = [
            id        : USER_SCHEMA,
            attributes: [
                [name: "id", type: "string", multiValued: false, required: true, mutability: "readOnly"],
                [name: "userName", type: "string", multiValued: false, required: true, mutability: "readWrite", uniqueness: "server"],
                [name: "active", type: "boolean", multiValued: false, required: true, mutability: "readWrite"],
                [name: "rank", type: "integer", multiValued: false, required: true, mutability: "readWrite", uniqueness: "server"],
                [name: "score", type: "decimal", multiValued: false, required: true, mutability: "readWrite"],
                [name: "hireDate", type: "dateTime", multiValued: false, required: true, mutability: "readWrite"],
                [name: "avatar", type: "binary", multiValued: false, required: true, mutability: "readWrite"],
                [name: "profileUri", type: "reference", multiValued: false, required: true, mutability: "readWrite", referenceTypes: ["uri"]],
                [name: "externalProfile", type: "reference", multiValued: false, required: true, mutability: "readWrite", referenceTypes: ["external"]],
                [name: "mentorRef", type: "reference", multiValued: false, required: true, mutability: "readWrite", referenceTypes: ["User"]],
                [name: "teamRef", type: "reference", multiValued: false, required: true, mutability: "readWrite", referenceTypes: ["Group"]],
                [name: "roleTag", type: "string", multiValued: false, required: true, mutability: "readWrite", canonicalValues: ["admin", "member"]],
                [name: "uniqueCode", type: "string", multiValued: false, required: true, mutability: "readWrite", uniqueness: "global"],
                [name: "tags", type: "string", multiValued: true, required: true, mutability: "readWrite"],
                [name: "preferredLanguage", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                [name: "timezone", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                [name: "password", type: "string", multiValued: false, required: true, mutability: "writeOnly"],
                [name: "contactEmail", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                [name: "contactPhone", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                // Complex required attribute with NO required sub-attributes
                [name: "name", type: "complex", multiValued: false, required: true, mutability: "readWrite", subAttributes: [
                    [name: "givenName", type: "string", multiValued: false, required: false, mutability: "readWrite"],
                    [name: "familyName", type: "string", multiValued: false, required: false, mutability: "readWrite"]
                ]],
                [name: "emails", type: "complex", multiValued: true, required: true, mutability: "readWrite", subAttributes: [
                    [name: "value", type: "string", multiValued: false, required: false, mutability: "readWrite"],
                    [name: "type", type: "string", multiValued: false, required: true, mutability: "readWrite", canonicalValues: ["work", "home"]],
                    [name: "primary", type: "boolean", multiValued: false, required: false, mutability: "readWrite"]
                ]],
                [name: "addresses", type: "complex", multiValued: true, required: true, mutability: "readWrite", subAttributes: [
                    [name: "streetAddress", type: "string", multiValued: false, required: false, mutability: "readWrite"],
                    [name: "locality", type: "string", multiValued: false, required: false, mutability: "readWrite"],
                    [name: "region", type: "string", multiValued: false, required: false, mutability: "readWrite"],
                    [name: "postalCode", type: "string", multiValued: false, required: false, mutability: "readWrite"],
                    [name: "country", type: "string", multiValued: false, required: false, mutability: "readWrite"]
                ]],
                [name: "customObj", type: "complex", multiValued: false, required: true, mutability: "readWrite", subAttributes: [
                    [name: "label", type: "string", multiValued: false, required: false, mutability: "readWrite"]
                ]]
            ]
        ]
        Map<String, Object> extSchema = [
            id        : REQ_EXT_SCHEMA,
            attributes: [
                [name: "orgCode", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                [name: "costCenter", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                [name: "optionalNote", type: "string", multiValued: false, required: false, mutability: "readWrite"]
            ]
        ]
        Map<String, Map<String, Object>> schemas = [
            (USER_SCHEMA)   : richUserSchema,
            (REQ_EXT_SCHEMA): extSchema
        ]
        Map<String, Map<String, Object>> resourceTypes = [
            User: [
                name            : "User",
                endpoint        : "/Users",
                schema          : USER_SCHEMA,
                schemaExtensions: [[schema: REQ_EXT_SCHEMA, required: true]]
            ]
        ]

        when:
        Map<String, Object> payload = new LinkedHashMap<>([
            schemas : [USER_SCHEMA],
            userName: "rich@example.com",
            emails  : [[value: "explicit@example.com"]]
        ])
        ScimSchemaSupport.applyRequiredSchemaAttributes(
            payload, "User", USER_SCHEMA, schemas, resourceTypes, "s1234567", new Faker(), "https://scim.example.test/scim/v2"
        )

        then:
        !payload.containsKey("id")
        payload.active == true
        payload.rank instanceof Integer
        payload.score == 1.5d
        payload.hireDate == "2026-01-15T12:00:00Z"
        Base64.decoder.decode(payload.avatar as String).length > 0
        payload.profileUri == "urn:example:scim:ref:s1234567"
        payload.externalProfile == "https://example.com/scim/ref/s1234567"
        (payload.mentorRef as String).startsWith("https://scim.example.test/scim/v2/Users/")
        (payload.teamRef as String).startsWith("https://scim.example.test/scim/v2/Groups/")
        payload.roleTag == "admin"
        (payload.uniqueCode as String).contains("s1234567")
        payload.tags instanceof List && (payload.tags as List).size() == 1
        payload.preferredLanguage == "en-US"
        payload.timezone == "America/Los_Angeles"
        (payload.password as String).contains("s1234567")
        (payload.contactEmail as String).contains("@test.com")
        (payload.contactPhone as String).startsWith("+1-")
        payload.name instanceof Map && payload.name.givenName && payload.name.familyName
        // Existing multi-valued element gets missing required sub-attribute 'type' filled with canonicalValue
        (payload.emails as List).size() == 1
        payload.emails[0].value == "explicit@example.com"
        payload.emails[0].type == "work"
        payload.addresses instanceof List && payload.addresses[0].country == "US"
        payload.customObj instanceof Map && payload.customObj.label
        // Required extension URN and required extension attributes populated
        (payload.schemas as List).contains(REQ_EXT_SCHEMA)
        payload[REQ_EXT_SCHEMA] instanceof Map
        payload[REQ_EXT_SCHEMA].orgCode
        payload[REQ_EXT_SCHEMA].costCenter == "CC-s1234567"
        !payload[REQ_EXT_SCHEMA].containsKey("optionalNote")

        and: "query helpers identify required vs optional attributes accurately"
        ScimSchemaSupport.isAttributeRequired(schemas, USER_SCHEMA, "name")
        !ScimSchemaSupport.isAttributeRequired(schemas, USER_SCHEMA, "id")
        ScimSchemaSupport.isAttributeRequired(schemas, USER_SCHEMA, "emails", "type")
        ScimSchemaSupport.findOptionalWritableSubAttributes(schemas, USER_SCHEMA, "name", ["givenName", "familyName"]) == ["givenName", "familyName"]
        ScimSchemaSupport.findOptionalWritableAttributes(schemas, USER_SCHEMA, ["userName", "active", "missing"]) == []
        ScimSchemaSupport.findOptionalWritableAttributes([:], USER_SCHEMA, ["title", "nickName"]) == ["title", "nickName"]
        ScimSchemaSupport.requiredSchemaExtensions(resourceTypes, "User") == [REQ_EXT_SCHEMA]
        ScimSchemaSupport.requiredSchemaExtensions(resourceTypes, "Group") == []
    }

    def "ScimSchemaSupport covers well-known string synthesizers, complex defaults, and null/case-insensitive guards"() {
        given:
        Faker faker = new Faker()
        Map<String, Object> caseSchema = [
            id        : USER_SCHEMA,
            attributes: [
                [name: "userName", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                [name: "middleName", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                [name: "honorificPrefix", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                [name: "honorificSuffix", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                [name: "displayName", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                [name: "nickName", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                [name: "title", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                [name: "userType", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                [name: "externalId", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                [name: "employeeNumber", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                [name: "organization", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                [name: "division", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                [name: "department", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                [name: "name", type: "complex", multiValued: false, required: true, mutability: "readWrite", subAttributes: [
                    [name: "formatted", type: "string", multiValued: false, required: false, mutability: "readWrite"]
                ]],
                [name: "phoneNumbers", type: "complex", multiValued: true, required: true, mutability: "readWrite", subAttributes: [
                    [name: "value", type: "string", multiValued: false, required: false, mutability: "readWrite"],
                    [name: "type", type: "string", multiValued: false, required: false, mutability: "readWrite"]
                ]],
                [name: "ims", type: "complex", multiValued: true, required: true, mutability: "readWrite", subAttributes: [
                    [name: "value", type: "string", multiValued: false, required: false, mutability: "readWrite"]
                ]],
                [name: "photos", type: "complex", multiValued: true, required: true, mutability: "readWrite", subAttributes: [
                    [name: "value", type: "reference", multiValued: false, required: false, referenceTypes: ["external"], mutability: "readWrite"],
                    [name: "type", type: "string", multiValued: false, required: false, mutability: "readWrite"]
                ]],
                [name: "addresses", type: "complex", multiValued: true, required: true, mutability: "readWrite", subAttributes: [
                    [name: "formatted", type: "string", multiValued: false, required: true, mutability: "readWrite"]
                ]],
                [name: "uniqueDecimal", type: "decimal", multiValued: false, required: true, mutability: "readWrite", uniqueness: "server"]
            ]
        ]
        Map<String, Object> grpSchema = [
            id        : GROUP_SCHEMA,
            attributes: [
                [name: "displayName", type: "string", multiValued: false, required: true, mutability: "readWrite"]
            ]
        ]
        Map<String, Map<String, Object>> schemas = [
            (USER_SCHEMA) : caseSchema,
            (GROUP_SCHEMA): grpSchema
        ]

        when:
        Map<String, Object> userPayload = new LinkedHashMap<>()
        ScimSchemaSupport.applyRequiredSchemaAttributes(userPayload, "User", USER_SCHEMA.toUpperCase(Locale.ROOT), schemas, [:], "u9988776", faker)
        Map<String, Object> grpPayload = new LinkedHashMap<>()
        ScimSchemaSupport.applyRequiredSchemaAttributes(grpPayload, "Group", GROUP_SCHEMA, schemas, [:], "g9988776", faker)

        then:
        userPayload.userName.toString().contains("u9988776")
        userPayload.middleName == "Marie"
        userPayload.honorificPrefix == "Ms."
        userPayload.honorificSuffix == "Jr."
        userPayload.displayName
        userPayload.nickName == "nick_u9988776"
        userPayload.title == "Engineer"
        userPayload.userType == "Employee"
        userPayload.externalId == "ext_u9988776"
        userPayload.employeeNumber
        userPayload.organization == "ExampleOrg"
        userPayload.division == "Engineering"
        userPayload.department == "Platform"
        userPayload.name == [formatted: userPayload.name.formatted]
        userPayload.phoneNumbers == [[value: "+1-555-555-0100", type: "work"]]
        userPayload.ims == [[value: "im_u9988776"]]
        userPayload.photos[0].type == "photo"
        userPayload.addresses[0].formatted.toString().contains("Universal City Plaza")
        userPayload.uniqueDecimal instanceof Double
        grpPayload.displayName == "testgroup_g9988776"

        and: "null and missing-schema edge cases behave safely"
        ScimSchemaSupport.findSchema(null, USER_SCHEMA) == null
        ScimSchemaSupport.findSchema(schemas, USER_SCHEMA.toUpperCase(Locale.ROOT)) != null
        ScimSchemaSupport.requiredSchemaExtensions(null, "User") == []
        ScimSchemaSupport.findAttribute(null, "name") == null
        ScimSchemaSupport.findAttribute(caseSchema, "nonexistent", "sub") == null
        !ScimSchemaSupport.isAttributeRequired(schemas, USER_SCHEMA, "nonexistent")
        ScimSchemaSupport.findOptionalWritableAttributes(schemas, USER_SCHEMA, []) == []
        ScimSchemaSupport.findOptionalWritableSubAttributes([:], USER_SCHEMA, "name", ["givenName"]) == ["givenName"]
        ScimSchemaSupport.findOptionalWritableSubAttributes(schemas, USER_SCHEMA, "name", []) == []
        ScimSchemaSupport.applyRequiredSchemaAttributes(null, "User", USER_SCHEMA, schemas, [:], "x", faker) == [:]
        ScimSchemaSupport.synthesizeAttributeValue(null, null, "User", "x", faker) == null
    }

    def "ScimSchemaSupport synthesizes consistent value/\$ref pairs when both are required across all orderings and partial inputs"() {
        given:
        Faker faker = new Faker()
        Map<String, Map<String, Object>> valueFirstSchemas = [
            (USER_SCHEMA): [
                id        : USER_SCHEMA,
                attributes: [
                    [name: "userName", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                    [name: "manager", type: "complex", multiValued: false, required: true, mutability: "readWrite", subAttributes: [
                        [name: "value", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                        [name: '$ref', type: "reference", multiValued: false, required: true, referenceTypes: ["User"], mutability: "readWrite"]
                    ]]
                ]
            ]
        ]
        Map<String, Map<String, Object>> refFirstSchemas = [
            (USER_SCHEMA): [
                id        : USER_SCHEMA,
                attributes: [
                    [name: "userName", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                    [name: "manager", type: "complex", multiValued: false, required: true, mutability: "readWrite", subAttributes: [
                        [name: '$ref', type: "reference", multiValued: false, required: true, referenceTypes: ["User"], mutability: "readWrite"],
                        [name: "value", type: "string", multiValued: false, required: true, mutability: "readWrite"]
                    ]]
                ]
            ]
        ]

        when: "manager is initially absent and both value and \$ref are declared required (in either order)"
        Map<String, Object> valueFirstPayload = new LinkedHashMap<>([schemas: [USER_SCHEMA], userName: "u1@example.com"])
        Map<String, Object> refFirstPayload = new LinkedHashMap<>([schemas: [USER_SCHEMA], userName: "u2@example.com"])
        ScimSchemaSupport.applyRequiredSchemaAttributes(valueFirstPayload, "User", USER_SCHEMA, valueFirstSchemas, [:], "s1111111", faker, "https://scim.example.test/v2")
        ScimSchemaSupport.applyRequiredSchemaAttributes(refFirstPayload, "User", USER_SCHEMA, refFirstSchemas, [:], "s2222222", faker, "https://scim.example.test/v2")

        then: "both value and \$ref are synthesized and refer to the exact same resource id"
        valueFirstPayload.manager instanceof Map
        valueFirstPayload.manager.value instanceof String && !((String) valueFirstPayload.manager.value).isBlank()
        valueFirstPayload.manager['$ref'] == "https://scim.example.test/v2/Users/${valueFirstPayload.manager.value}"

        refFirstPayload.manager instanceof Map
        refFirstPayload.manager.value instanceof String && !((String) refFirstPayload.manager.value).isBlank()
        refFirstPayload.manager['$ref'] == "https://scim.example.test/v2/Users/${refFirstPayload.manager.value}"

        when: "caller provides bulkId value-only or \$ref-only with query/fragment or URN"
        Map<String, Object> bulkValPayload = new LinkedHashMap<>([
            schemas : [USER_SCHEMA],
            userName: "u3@example.com",
            manager : [value: "bulkId:mgr"]
        ])
        Map<String, Object> refWithQueryPayload = new LinkedHashMap<>([
            schemas : [USER_SCHEMA],
            userName: "u4@example.com",
            manager : ['$ref': "https://scim.example.test/v2/Users/mgr-456/?foo=1#bar"]
        ])
        Map<String, Object> urnRefPayload = new LinkedHashMap<>([
            schemas : [USER_SCHEMA],
            userName: "u5@example.com",
            manager : ['$ref': "urn:example:scim:ref:urn-id-7"]
        ])
        ScimSchemaSupport.applyRequiredSchemaAttributes(bulkValPayload, "User", USER_SCHEMA, valueFirstSchemas, [:], "s3333333", faker, "https://scim.example.test/v2")
        ScimSchemaSupport.applyRequiredSchemaAttributes(refWithQueryPayload, "User", USER_SCHEMA, valueFirstSchemas, [:], "s4444444", faker, "https://scim.example.test/v2")
        ScimSchemaSupport.applyRequiredSchemaAttributes(urnRefPayload, "User", USER_SCHEMA, valueFirstSchemas, [:], "s5555555", faker, "https://scim.example.test/v2")

        then: "concrete references derive the missing counterpart, while unresolved bulkId surrogates do not fabricate a concrete \$ref URI"
        bulkValPayload.manager == [value: "bulkId:mgr"]
        refWithQueryPayload.manager == ['$ref': "https://scim.example.test/v2/Users/mgr-456/?foo=1#bar", value: "mgr-456"]
        urnRefPayload.manager == ['$ref': "urn:example:scim:ref:urn-id-7", value: "urn-id-7"]

        when: "complex object has referenceTypes=['User','Group'] and explicit type='Group'"
        Map<String, Map<String, Object>> memberSchemas = [
            (GROUP_SCHEMA): [
                id        : GROUP_SCHEMA,
                attributes: [
                    [name: "displayName", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                    [name: "members", type: "complex", multiValued: true, required: false, mutability: "readWrite", subAttributes: [
                        [name: "type", type: "string", multiValued: false, required: false, mutability: "immutable"],
                        [name: "value", type: "string", multiValued: false, required: true, mutability: "immutable"],
                        [name: '$ref', type: "reference", multiValued: false, required: true, referenceTypes: ["User", "Group"], mutability: "immutable"]
                    ]]
                ]
            ]
        ]
        Map<String, Object> groupPayload = new LinkedHashMap<>([
            schemas    : [GROUP_SCHEMA],
            displayName: "Nested Group",
            members    : [[type: "Group", value: "grp-99"], [type: "Group", value: "bulkId:ytrewq"]]
        ])
        ScimSchemaSupport.applyRequiredSchemaAttributes(groupPayload, "Group", GROUP_SCHEMA, memberSchemas, [:], "s6666666", faker, "https://scim.example.test/v2")

        then: "\$ref honors the type hint for concrete IDs and is omitted for bulkId surrogates"
        groupPayload.members == [
            [type: "Group", value: "grp-99", '$ref': "https://scim.example.test/v2/Groups/grp-99"],
            [type: "Group", value: "bulkId:ytrewq"]
        ]

        when: "required complex attribute is absent and declares required type with canonicalValues=['Group','User'] alongside value and \$ref"
        Map<String, Map<String, Object>> reqMemberSchemas = [
            (GROUP_SCHEMA): [
                id        : GROUP_SCHEMA,
                attributes: [
                    [name: "displayName", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                    [name: "members", type: "complex", multiValued: true, required: true, mutability: "readWrite", subAttributes: [
                        [name: "value", type: "string", multiValued: false, required: true, mutability: "immutable"],
                        [name: '$ref', type: "reference", multiValued: false, required: true, referenceTypes: ["User", "Group"], mutability: "immutable"],
                        [name: "type", type: "string", multiValued: false, required: true, canonicalValues: ["Group", "User"], mutability: "immutable"]
                    ]]
                ]
            ]
        ]
        Map<String, Object> synthesizedGroup = new LinkedHashMap<>([schemas: [GROUP_SCHEMA], displayName: "Auto Members Group"])
        ScimSchemaSupport.applyRequiredSchemaAttributes(synthesizedGroup, "Group", GROUP_SCHEMA, reqMemberSchemas, [:], "s7777777", faker, "https://scim.example.test/v2")

        then: "type is synthesized before \$ref so \$ref matches the synthesized type='Group'"
        synthesizedGroup.members instanceof List && (synthesizedGroup.members as List).size() == 1
        synthesizedGroup.members[0].type == "Group"
        synthesizedGroup.members[0].value instanceof String && !((String) synthesizedGroup.members[0].value).isBlank()
        synthesizedGroup.members[0]['$ref'] == "https://scim.example.test/v2/Groups/${synthesizedGroup.members[0].value}"
    }

    def "ScimSchemaSupport preserves explicit empty or non-list schemas and defaults only when schemas key is absent"() {
        given:
        Faker faker = new Faker()
        Map<String, Map<String, Object>> schemas = [
            (USER_SCHEMA)   : buildStrictUserSchema(),
            (REQ_EXT_SCHEMA): buildRequiredExtSchema()
        ]
        Map<String, Map<String, Object>> resourceTypes = [
            User: [
                name            : "User",
                endpoint        : "/Users",
                schema          : USER_SCHEMA,
                schemaExtensions: [[schema: REQ_EXT_SCHEMA, required: true]]
            ]
        ]

        when: "schemas key is omitted completely"
        Map<String, Object> absentSchemas = new LinkedHashMap<>([userName: "absent@example.com"])
        ScimSchemaSupport.applyRequiredSchemaAttributes(absentSchemas, "User", USER_SCHEMA, schemas, resourceTypes, "s1000001", faker)

        then: "schemas defaults to [coreSchemaUrn] plus required extensions"
        absentSchemas.schemas == [USER_SCHEMA, REQ_EXT_SCHEMA]
        absentSchemas.name.givenName && absentSchemas.name.familyName
        absentSchemas[REQ_EXT_SCHEMA]?.orgCode

        when: "caller explicitly provides schemas: []"
        Map<String, Object> emptySchemas = new LinkedHashMap<>([schemas: [], userName: "empty@example.com"])
        ScimSchemaSupport.applyRequiredSchemaAttributes(emptySchemas, "User", USER_SCHEMA, schemas, resourceTypes, "s1000002", faker)

        then: "empty schemas list is preserved untouched and required extensions are not appended"
        emptySchemas.schemas == []
        !emptySchemas.containsKey(REQ_EXT_SCHEMA)
        emptySchemas.name.givenName && emptySchemas.name.familyName

        when: "caller explicitly provides schemas: null, schemas: 'invalid', or schemas: 123"
        Map<String, Object> nullSchemas = new LinkedHashMap<>([schemas: null, userName: "null@example.com"])
        Map<String, Object> stringSchemas = new LinkedHashMap<>([schemas: "invalid", userName: "str@example.com"])
        Map<String, Object> intSchemas = new LinkedHashMap<>([schemas: 123, userName: "int@example.com"])
        Map<String, Object> upperEmptySchemas = new LinkedHashMap<>([SCHEMAS: [], userName: "upper@example.com"])
        ScimSchemaSupport.applyRequiredSchemaAttributes(nullSchemas, "User", USER_SCHEMA, schemas, resourceTypes, "s1000003", faker)
        ScimSchemaSupport.applyRequiredSchemaAttributes(stringSchemas, "User", USER_SCHEMA, schemas, resourceTypes, "s1000004", faker)
        ScimSchemaSupport.applyRequiredSchemaAttributes(intSchemas, "User", USER_SCHEMA, schemas, resourceTypes, "s1000005", faker)
        ScimSchemaSupport.applyRequiredSchemaAttributes(upperEmptySchemas, "User", USER_SCHEMA, schemas, resourceTypes, "s1000006", faker)

        then: "non-list and case-insensitive empty schemas are preserved verbatim without injecting extensions"
        nullSchemas.containsKey("schemas") && nullSchemas.schemas == null
        !nullSchemas.containsKey(REQ_EXT_SCHEMA)
        stringSchemas.schemas == "invalid"
        !stringSchemas.containsKey(REQ_EXT_SCHEMA)
        intSchemas.schemas == 123
        !intSchemas.containsKey(REQ_EXT_SCHEMA)
        upperEmptySchemas.SCHEMAS == []
        !upperEmptySchemas.containsKey("schemas")
        !upperEmptySchemas.containsKey(REQ_EXT_SCHEMA)

        when: "caller provides an immutable non-empty schemas list with duplicates"
        List<String> immutableSchemas = List.of(USER_SCHEMA, USER_SCHEMA)
        Map<String, Object> dupSchemas = new LinkedHashMap<>([schemas: immutableSchemas, userName: "dup@example.com"])
        ScimSchemaSupport.applyRequiredSchemaAttributes(dupSchemas, "User", USER_SCHEMA, schemas, resourceTypes, "s1000007", faker)

        then: "order and duplicates are preserved in a mutable copy, required extension is appended, and input list is untouched"
        immutableSchemas == [USER_SCHEMA, USER_SCHEMA]
        dupSchemas.schemas == [USER_SCHEMA, USER_SCHEMA, REQ_EXT_SCHEMA]
        dupSchemas[REQ_EXT_SCHEMA]?.orgCode
    }

    def "ScimSchemaSupport handles whitespace mutability, Integer.MIN_VALUE hash suffix, null suffix, and readOnly-only complex attrs"() {
        given:
        Faker faker = new Faker()
        Map<String, Object> edgeSchema = [
            id        : USER_SCHEMA,
            attributes: [
                [name: "userName", type: "string", multiValued: false, required: true, mutability: " readWrite "],
                [name: "trimmedWritable", type: "string", multiValued: false, required: false, mutability: "readWrite "],
                [name: "trimmedReadOnly", type: "string", multiValued: false, required: true, mutability: " readOnly "],
                [name: "nullMutability", type: "string", multiValued: false, required: false, mutability: null],
                [name: "uniqueInt", type: "integer", multiValued: false, required: true, mutability: "readWrite", uniqueness: "server"],
                [name: "uniqueDec", type: "decimal", multiValued: false, required: true, mutability: "readWrite", uniqueness: "global"],
                [name: "binAttr", type: "binary", multiValued: false, required: true, mutability: "readWrite"],
                [name: "allReadOnlyComplex", type: "complex", multiValued: false, required: true, mutability: "readWrite", subAttributes: [
                    [name: "serverVal", type: "string", multiValued: false, required: true, mutability: "readOnly"],
                    [name: "otherVal", type: "string", multiValued: false, required: false, mutability: " readOnly "]
                ]],
                [name: "allReadOnlyMultiComplex", type: "complex", multiValued: true, required: true, mutability: "readWrite", subAttributes: [
                    [name: "serverVal", type: "string", multiValued: false, required: true, mutability: "readOnly"]
                ]]
            ]
        ]
        Map<String, Map<String, Object>> schemas = [(USER_SCHEMA): edgeSchema]

        expect: "polygenelubricants hashes to Integer.MIN_VALUE in Java"
        "polygenelubricants".hashCode() == Integer.MIN_VALUE

        and: "trimmed mutability is respected by required and optional-writable checks"
        !ScimSchemaSupport.isAttributeRequired(schemas, USER_SCHEMA, "trimmedReadOnly")
        ScimSchemaSupport.findOptionalWritableAttributes(schemas, USER_SCHEMA, ["trimmedWritable", "trimmedReadOnly", "nullMutability"]) == ["trimmedWritable", "nullMutability"]

        when: "synthesizing with a suffix whose hashCode() == Integer.MIN_VALUE"
        Map<String, Object> minHashPayload = new LinkedHashMap<>([schemas: [USER_SCHEMA], userName: "minhash@example.com"])
        ScimSchemaSupport.applyRequiredSchemaAttributes(minHashPayload, "User", USER_SCHEMA, schemas, [:], "polygenelubricants", faker)

        then: "unique integer and decimal are positive, readOnly and readOnly-only complex attributes are omitted (not {})"
        minHashPayload.uniqueInt instanceof Integer && (minHashPayload.uniqueInt as Integer) > 0
        minHashPayload.uniqueDec instanceof Double && (minHashPayload.uniqueDec as Double) > 0.0d
        !minHashPayload.containsKey("trimmedReadOnly")
        !minHashPayload.containsKey("allReadOnlyComplex")
        !minHashPayload.containsKey("allReadOnlyMultiComplex")

        when: "synthesizing with null or blank uniqueSuffix directly and via applyRequiredSchemaAttributes"
        Map<String, Object> nullSuffixPayload = new LinkedHashMap<>([schemas: [USER_SCHEMA], userName: "nullsfx@example.com"])
        Map<String, Object> blankSuffixPayload = new LinkedHashMap<>([schemas: [USER_SCHEMA], userName: "blanksfx@example.com"])
        ScimSchemaSupport.applyRequiredSchemaAttributes(nullSuffixPayload, "User", USER_SCHEMA, schemas, [:], null, faker)
        ScimSchemaSupport.applyRequiredSchemaAttributes(blankSuffixPayload, "User", USER_SCHEMA, schemas, [:], "   ", faker)
        Object directNullSuffix = ScimSchemaSupport.synthesizeAttributeValue(
            [name: "uniqueCode", type: "string", multiValued: false, required: true, uniqueness: "server"],
            null, "User", null, faker
        )
        Object directReadOnlyComplex = ScimSchemaSupport.synthesizeAttributeValue(
            edgeSchema.attributes.find { it.name == "allReadOnlyComplex" } as Map,
            null, "User", null, faker
        )

        then: "null/blank suffixes normalize cleanly without NPE and readOnly-only complex returns null"
        nullSuffixPayload.uniqueInt instanceof Integer && (nullSuffixPayload.uniqueInt as Integer) > 0
        nullSuffixPayload.uniqueDec instanceof Double && (nullSuffixPayload.uniqueDec as Double) > 0.0d
        Base64.decoder.decode(nullSuffixPayload.binAttr as String).length > 0
        blankSuffixPayload.uniqueInt instanceof Integer && (blankSuffixPayload.uniqueInt as Integer) > 0
        directNullSuffix instanceof String && !((String) directNullSuffix).contains("null")
        directReadOnlyComplex == null
    }

    def "ScimSchemaSupport preserves immutable top-level, complex sub-attribute, and extension values on PUT without mutating existing resource"() {
        given:
        Map<String, Object> userSchema = [
            id        : USER_SCHEMA,
            attributes: [
                [name: "userName", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                [name: "tenantId", type: "string", multiValued: false, required: true, mutability: " immutable "],
                [name: "badge", type: "complex", multiValued: false, required: true, mutability: "readWrite", subAttributes: [
                    [name: "code", type: "string", multiValued: false, required: true, mutability: "immutable"],
                    [name: "label", type: "string", multiValued: false, required: true, mutability: "readWrite"]
                ]]
            ]
        ]
        Map<String, Object> extSchema = [
            id        : REQ_EXT_SCHEMA,
            attributes: [
                [name: "extImmutable", type: "string", multiValued: false, required: true, mutability: "immutable"],
                [name: "extMutable", type: "string", multiValued: false, required: true, mutability: "readWrite"]
            ]
        ]
        Map<String, Map<String, Object>> schemas = [
            (USER_SCHEMA)   : userSchema,
            (REQ_EXT_SCHEMA): extSchema
        ]
        Map<String, Map<String, Object>> resourceTypes = [
            User: [
                name            : "User",
                endpoint        : "/Users",
                schema          : USER_SCHEMA,
                schemaExtensions: [[schema: REQ_EXT_SCHEMA, required: true]]
            ]
        ]
        Map<String, Object> existing = [
            schemas         : [USER_SCHEMA, REQ_EXT_SCHEMA],
            id              : "u-1",
            userName        : "alice@example.com",
            tenantId        : "tenant-fixed-1",
            badge           : [code: "BADGE-99", label: "OldLabel"],
            (REQ_EXT_SCHEMA): [extImmutable: "EXT-FIXED", extMutable: "OldExt"]
        ]

        expect: "hasWritableImmutableAttributes detects immutable attributes accurately across core, required, and optional extensions while ignoring readOnly containers"
        ScimSchemaSupport.hasWritableImmutableAttributes("User", USER_SCHEMA, schemas, resourceTypes)
        ScimSchemaSupport.hasWritableImmutableAttributes("User", USER_SCHEMA, [(USER_SCHEMA): buildStrictUserSchema(), (REQ_EXT_SCHEMA): extSchema], resourceTypes)
        ScimSchemaSupport.hasWritableImmutableAttributes("User", USER_SCHEMA,
            [(USER_SCHEMA): buildStrictUserSchema(), (REQ_EXT_SCHEMA): extSchema],
            [User: [name: "User", endpoint: "/Users", schema: USER_SCHEMA, schemaExtensions: [[schema: REQ_EXT_SCHEMA, required: false]]]])
        !ScimSchemaSupport.hasWritableImmutableAttributes("User", USER_SCHEMA, [(USER_SCHEMA): buildStrictUserSchema()], [:])
        !ScimSchemaSupport.hasWritableImmutableAttributes("User", USER_SCHEMA, [
            (USER_SCHEMA): [
                id        : USER_SCHEMA,
                attributes: [
                    [name: "readOnlyComplex", type: "complex", multiValued: false, required: false, mutability: "readOnly", subAttributes: [
                        [name: "immSub", type: "string", multiValued: false, required: false, mutability: "immutable"]
                    ]]
                ]
            ]
        ], [:])

        when: "building a PUT payload that updates mutable fields without specifying immutable fields"
        Map<String, Object> overrides = [userName: "alice@example.com", badge: [label: "NewLabel"]]
        Map<String, Object> putPayload = new LinkedHashMap<>([schemas: [USER_SCHEMA], userName: "alice@example.com", badge: [label: "NewLabel"]])
        ScimSchemaSupport.preserveImmutableValues(putPayload, existing, "User", USER_SCHEMA, schemas, resourceTypes, overrides)
        ScimSchemaSupport.applyRequiredSchemaAttributes(putPayload, "User", USER_SCHEMA, schemas, resourceTypes, "s9999999", new Faker())

        then: "all immutable values are preserved, mutable required fields are filled, and existing resource is not mutated"
        putPayload.tenantId == "tenant-fixed-1"
        putPayload.badge == [label: "NewLabel", code: "BADGE-99"]
        putPayload[REQ_EXT_SCHEMA].extImmutable == "EXT-FIXED"
        putPayload[REQ_EXT_SCHEMA].extMutable
        (putPayload.schemas as List).contains(REQ_EXT_SCHEMA)
        existing.badge == [code: "BADGE-99", label: "OldLabel"]
        overrides.badge == [label: "NewLabel"]

        when: "caller explicitly overrides an immutable attribute (e.g. negative mutability test)"
        Map<String, Object> negativeOverrides = [userName: "alice@example.com", tenantId: "tenant-changed", badge: [code: "BADGE-NEW"]]
        Map<String, Object> negativePut = new LinkedHashMap<>([schemas: [USER_SCHEMA]] + negativeOverrides)
        ScimSchemaSupport.preserveImmutableValues(negativePut, existing, "User", USER_SCHEMA, schemas, resourceTypes, negativeOverrides)

        then: "explicit caller overrides on immutable attributes are respected and never clobbered"
        negativePut.tenantId == "tenant-changed"
        negativePut.badge.code == "BADGE-NEW"
        negativePut[REQ_EXT_SCHEMA].extImmutable == "EXT-FIXED"

        when: "targetPayload omits schemas key entirely while preserving an immutable extension attribute"
        Map<String, Object> noSchemasPut = new LinkedHashMap<>([userName: "alice@example.com"])
        ScimSchemaSupport.preserveImmutableValues(noSchemasPut, existing, "User", USER_SCHEMA, schemas, resourceTypes, [:])

        then: "schemas is initialized with coreSchemaUrn and the extension URN"
        noSchemasPut.schemas == [USER_SCHEMA, REQ_EXT_SCHEMA]
        noSchemasPut[REQ_EXT_SCHEMA].extImmutable == "EXT-FIXED"

        when: "Group PUT omits optional multi-valued members whose sub-attributes are immutable"
        Map<String, Object> groupSchema = [
            id        : GROUP_SCHEMA,
            attributes: [
                [name: "displayName", type: "string", multiValued: false, required: true, mutability: "readWrite"],
                [name: "members", type: "complex", multiValued: true, required: false, mutability: "readWrite", subAttributes: [
                    [name: "value", type: "string", multiValued: false, required: false, mutability: "immutable"],
                    [name: "type", type: "string", multiValued: false, required: false, mutability: "immutable"],
                    [name: "immutableTag", type: "string", multiValued: false, required: false, mutability: "immutable"]
                ]],
                [name: "requiredTags", type: "complex", multiValued: true, required: true, mutability: "readWrite", subAttributes: [
                    [name: "value", type: "string", multiValued: false, required: true, mutability: "immutable"],
                    [name: "code", type: "string", multiValued: false, required: true, mutability: "immutable"]
                ]]
            ]
        ]
        Map<String, Map<String, Object>> grpSchemas = [(GROUP_SCHEMA): groupSchema]
        Map<String, Object> existingGroup = [
            schemas     : [GROUP_SCHEMA],
            id          : "g-1",
            displayName : "Old Group",
            members     : [
                [value: "u-1", type: "User", immutableTag: "keep-me"],
                [value: "u-2", type: "User", immutableTag: "drop-me"]
            ],
            requiredTags: [[value: "t-1", code: "C1"]]
        ]
        Map<String, Object> omittedMembersPut = new LinkedHashMap<>([schemas: [GROUP_SCHEMA], displayName: "Renamed Group"])
        ScimSchemaSupport.preserveImmutableValues(omittedMembersPut, existingGroup, "Group", GROUP_SCHEMA, grpSchemas, [:], [displayName: "Renamed Group"])

        then: "omitted optional members are NOT resurrected while omitted required multi-valued attribute IS preserved"
        !omittedMembersPut.containsKey("members")
        omittedMembersPut.requiredTags == [[value: "t-1", code: "C1"]]

        when: "Group PUT retains u-1 (omitting its immutableTag/type) and removes u-2"
        List<Map<String, Object>> callerMembers = [[value: "u-1"]]
        Map<String, Object> retainedOverrides = [displayName: "Renamed Group", members: callerMembers]
        Map<String, Object> retainedMembersPut = new LinkedHashMap<>([schemas: [GROUP_SCHEMA], displayName: "Renamed Group", members: callerMembers])
        ScimSchemaSupport.preserveImmutableValues(retainedMembersPut, existingGroup, "Group", GROUP_SCHEMA, grpSchemas, [:], retainedOverrides)

        then: "matching entry preserves immutable sub-attributes, removed u-2 is not resurrected, and caller map is untouched"
        retainedMembersPut.members == [[value: "u-1", type: "User", immutableTag: "keep-me"]]
        callerMembers == [[value: "u-1"]]
        existingGroup.members.size() == 2
    }

    def "ScimSchemaSupport handles case-insensitive discovery keys, findWritableSubAttributes, and monotonic unique numeric generation"() {
        given:
        Map<String, Map<String, Object>> ciResourceTypes = [
            User: [
                Name            : "User",
                Endpoint        : "/Users",
                SchemaExtensions: [
                    [Schema: REQ_EXT_SCHEMA, Required: true],
                    [Schema: ENTERPRISE_SCHEMA, Required: false]
                ]
            ]
        ]
        Map<String, Map<String, Object>> ciSchemas = [
            (USER_SCHEMA)   : [
                ID        : USER_SCHEMA,
                Attributes: [
                    [Name: "userName", Type: "string", MultiValued: false, Required: true, Mutability: "readWrite"],
                    [Name: "name", Type: "complex", MultiValued: false, Required: true, Mutability: "readWrite", SubAttributes: [
                        [Name: "givenName", Type: "string", MultiValued: false, Required: true, Mutability: "immutable", Returned: "default"],
                        [Name: "familyName", Type: "string", MultiValued: false, Required: false, Mutability: "readWrite", Returned: "default"],
                        [Name: "secretSub", Type: "string", MultiValued: false, Required: false, Mutability: "writeOnly", Returned: "never"],
                        [Name: "requestOnlySub", Type: "string", MultiValued: false, Required: false, Mutability: "readWrite", Returned: "request"],
                        [Name: "readOnlySub", Type: "string", MultiValued: false, Required: false, Mutability: "readOnly", Returned: "default"],
                        [Name: "flagSub", Type: "boolean", MultiValued: false, Required: false, Mutability: "readWrite", Returned: "default"],
                        [Name: "multiSub", Type: "string", MultiValued: true, Required: false, Mutability: "readWrite", Returned: "default"]
                    ]],
                    [Name: "title", Type: "string", MultiValued: false, Required: false, Mutability: "readWrite"]
                ]
            ],
            (REQ_EXT_SCHEMA): [
                ID        : REQ_EXT_SCHEMA,
                Attributes: [
                    [Name: "orgCode", Type: "string", MultiValued: false, Required: true, Mutability: "readWrite"]
                ]
            ]
        ]

        expect: "case-insensitive keys work across all helper queries"
        ScimSchemaSupport.requiredSchemaExtensions(ciResourceTypes, "User") == [REQ_EXT_SCHEMA]
        ScimSchemaSupport.allSchemaExtensions(ciResourceTypes, "User") == [REQ_EXT_SCHEMA, ENTERPRISE_SCHEMA]
        ScimSchemaSupport.isAttributeRequired(ciSchemas, USER_SCHEMA, "name", "givenName")
        ScimSchemaSupport.findOptionalWritableAttributes(ciSchemas, USER_SCHEMA, ["userName", "title"]) == ["title"]
        ScimSchemaSupport.findWritableSubAttributes(ciSchemas, USER_SCHEMA, "name",
            ["givenName", "familyName", "secretSub", "requestOnlySub", "readOnlySub", "flagSub", "multiSub"]) == ["givenName", "familyName"]

        when: "applying required schema attributes using uppercase/mixed-case schema definitions"
        Map<String, Object> payload = new LinkedHashMap<>([userName: "ci@example.com"])
        ScimSchemaSupport.applyRequiredSchemaAttributes(payload, "User", USER_SCHEMA, ciSchemas, ciResourceTypes, "ci123456", new Faker())

        then: "required core and extension attributes are synthesized"
        payload.name?.givenName
        (payload.schemas as List).contains(REQ_EXT_SCHEMA)
        payload[REQ_EXT_SCHEMA]?.orgCode

        when: "synthesizing 60 consecutive unique integer and 60 unique decimal values with identical suffix"
        Map uniqueIntAttr = [name: "empNum", type: "integer", multiValued: false, required: true, uniqueness: "server"]
        Map uniqueDecAttr = [name: "score", type: "decimal", multiValued: false, required: true, uniqueness: "global"]
        Faker faker = new Faker()
        List<Integer> ints = (1..60).collect { ScimSchemaSupport.synthesizeAttributeValue(uniqueIntAttr, null, "User", "same-sfx", faker) as Integer }
        List<Double> decs = (1..60).collect { ScimSchemaSupport.synthesizeAttributeValue(uniqueDecAttr, null, "User", "same-sfx", faker) as Double }

        then: "all generated numeric values are positive and strictly distinct (no small-pool collisions)"
        ints.every { it > 0 }
        (ints as Set).size() == 60
        decs.every { it > 0.0d }
        (decs as Set).size() == 60
    }

    def "compliance specs pass against a strict SCIM server requiring User.name, name.givenName, and name.familyName"() {
        given:
        requireCustomExtension.set(false)
        listDiscoveryEndpointsReturn404.set(false)

        when:
        TestExecutionSummary summary = runSpecMethods(baseUrl, [
            [Rfc7643AttributeModelSpec, "RFC7643-2.1-a12b3e: SCIM resources are represented in JSON [RFC7159] format and MUST specify schema via the 'schemas'..."],
            [Rfc7643AttributeModelSpec, "RFC7643-2.3.8-a84092: Servers and clients MUST NOT require or expect attributes to be in any specific order when an object is..."],
            [Rfc7643AttributeModelSpec, "RFC7643-2.5-80adb5: Unassigned attributes, the null value, or an empty array (in the case of a multi-valued attribute) SHALL..."],
            [Rfc7643AttributeModelSpec, "RFC7643-2.5-6663d0: When a resource is expressed in JSON format, unassigned attributes, although they are defined in schema,..."],
            [Rfc7643CommonAttributesSpec, "RFC7643-3-7066dc: Duplicate values MUST NOT be included."],
            [Rfc7643CommonAttributesSpec, "RFC7643-3.1-969b6d: id: Each representation of the resource MUST include a non-empty 'id' value."],
            [Rfc7643CommonAttributesSpec, "RFC7643-3.1-73e95d: id: It MUST be a stable, non-reassignable identifier that does not change when the same resource is..."],
            [Rfc7643CommonAttributesSpec, "RFC7643-3.1-4f6ee9: externalId: This attribute is OPTIONAL."],
            [Rfc7643CommonAttributesSpec, "RFC7643-3.1-96b4db: meta: This attribute SHALL be ignored when provided by clients."],
            [Rfc7643UserGroupSchemasSpec, "RFC7643-4.1.1-1bb83b: userName: Each User MUST include a non-empty userName value."],
            [Rfc7643UserGroupSchemasSpec, "RFC7643-4.1.1-704857: name: Service providers MAY return just the full name as a single string in the formatted sub-attribute,..."],
            [Rfc7643UserGroupSchemasSpec, "RFC7643-4.1.2-1c156a: groups: Since this attribute has a mutability of 'readOnly', group membership changes MUST be applied via..."],
            [Rfc7643UserSchemaImplicitSpec, "RFC7643-4.1-imp-596ef2: Declared User singular attributes match RFC 7643 4.1.1 type/plurality and writable attributes round-trip"],
            [Rfc7643UserSchemaImplicitSpec, "RFC7643-4.1.2-imp-cf40b1: Declared User multi-valued attributes match RFC 7643 4.1.2 type/plurality and writable entitlements/roles round-trip"],
            [Rfc7643SchemaDefinitionSpec, "RFC7643-7-d6a434: attributes.mutability: The attribute MAY be updated and read at any time."],
            [Rfc7644ResourcesSpec, "RFC7644-3.3-7490d1: The server SHALL process attributes according to the following mutability rules:"],
            [Rfc7644ResourcesSpec, "RFC7644-3.3-972658: Attributes whose mutability is 'readWrite' (see Section 2.2 of [RFC7643]) and that are omitted from the..."],
            [Rfc7644ResourcesSpec, "RFC7644-3.3-552f22: The service provider MAY assign a default value to non-asserted attributes in the final resource..."],
            [Rfc7644ResourcesSpec, "RFC7644-3.3-5fd1bd: Clients that intend to override existing or server-defaulted values for attributes MAY specify 'null' for..."],
            [Rfc7644ResourcesSpec, "RFC7644-3.5-8de339: Implementers MUST support HTTP PUT as specified in Section 4.3 of [RFC7231]."],
            [Rfc7644ResourcesSpec, "RFC7644-3.5.1-ddbaf9: Clients that want to override a server's defaults MAY specify 'null' for a single-valued attribute, or an..."],
            [Rfc7644PatchSpec, "RFC7644-3.5.2.2-9a5a54: Sub-attributes whose values have been removed SHALL be considered unassigned."],
            [Rfc7644VersioningSpec, "RFC7644-3.14-9216ff: When supported, SCIM ETags MUST be specified as an HTTP header"],
            [Rfc7644VersioningSpec, "RFC7644-3.14-03e418: With the returned ETag, clients MAY choose to retrieve the resource only if the resource has been modified."],
            [Rfc7644VersioningImplicitSpec, "RFC7644-3.12-imp-333067: DELETE with stale If-Match returns 412 Precondition Failed without deleting, and DELETE with current If-Match succeeds with 204"],
            [Rfc7644LifecycleImplicitSpec, "RFC7644-3.12-imp-003be8: PUT omitting a required attribute (User.userName or Group.displayName) is rejected with 400 and preserves stored state"],
            [Rfc7644FormatsSpec, "RFC7644-3.9-c96999: Clients MAY request a partial resource representation on any operation that returns a resource within the..."]
        ])

        then:
        assert summary.failures.isEmpty() : summary.failures.collect { "${it.testIdentifier.displayName}: ${it.exception}" }.join("\n")
        summary.testsSucceededCount == 27
        summary.testsFailedCount == 0
        summary.testsAbortedCount == 0
    }

    def "compliance specs pass when server requires both User.name sub-attributes and a required schemaExtension"() {
        given:
        requireCustomExtension.set(true)
        listDiscoveryEndpointsReturn404.set(false)

        when:
        TestExecutionSummary summary = runSpecMethods(baseUrl, [
            [Rfc7643ResourceTypeSpec, "RFC7643-6-88ed1f: schemaExtensions.required: If true, a resource of this type MUST include this schema extension and also..."],
            [Rfc7643ResourceTypeSpec, "RFC7643-6-7282ea: schemaExtensions.required: If false, a resource of this type MAY omit this schema extension."],
            [Rfc7643AttributeModelSpec, "RFC7643-2.1-a12b3e: SCIM resources are represented in JSON [RFC7159] format and MUST specify schema via the 'schemas'..."],
            [Rfc7644ResourcesSpec, "RFC7644-3.3-972658: Attributes whose mutability is 'readWrite' (see Section 2.2 of [RFC7643]) and that are omitted from the..."]
        ])

        then:
        assert summary.failures.isEmpty() : summary.failures.collect { "${it.testIdentifier.displayName}: ${it.exception}" }.join("\n")
        summary.testsSucceededCount == 4
        summary.testsFailedCount == 0
        summary.testsAbortedCount == 0
    }

    def "schema discovery falls back cleanly to /Schemas/{urn} and /ResourceTypes/{name} when list endpoints return 404"() {
        given:
        requireCustomExtension.set(true)
        listDiscoveryEndpointsReturn404.set(true)

        when:
        TestExecutionSummary summary = runSpecMethods(baseUrl, [
            [Rfc7644ResourcesSpec, "RFC7644-3.3-972658: Attributes whose mutability is 'readWrite' (see Section 2.2 of [RFC7643]) and that are omitted from the..."],
            [Rfc7644ResourcesSpec, "RFC7644-3.5-8de339: Implementers MUST support HTTP PUT as specified in Section 4.3 of [RFC7231]."]
        ])

        then:
        assert summary.failures.isEmpty() : summary.failures.collect { "${it.testIdentifier.displayName}: ${it.exception}" }.join("\n")
        summary.testsSucceededCount == 2
        summary.testsFailedCount == 0
        summary.testsAbortedCount == 0
    }

    def "partial /Schemas listing omitting a required extension triggers per-schema fallback to /Schemas/{urn}"() {
        given:
        requireCustomExtension.set(true)
        listDiscoveryEndpointsReturn404.set(false)
        omitRequiredExtFromSchemaList.set(true)
        singleExtSchemaFetchCount.set(0)

        when:
        TestExecutionSummary summary = runSpecMethods(baseUrl, [
            [Rfc7644ResourcesSpec, "RFC7644-3.3-972658: Attributes whose mutability is 'readWrite' (see Section 2.2 of [RFC7643]) and that are omitted from the..."],
            [Rfc7644ResourcesSpec, "RFC7644-3.5-8de339: Implementers MUST support HTTP PUT as specified in Section 4.3 of [RFC7231]."]
        ])

        then:
        assert summary.failures.isEmpty() : summary.failures.collect { "${it.testIdentifier.displayName}: ${it.exception}" }.join("\n")
        summary.testsSucceededCount == 2
        summary.testsFailedCount == 0
        summary.testsAbortedCount == 0
        singleExtSchemaFetchCount.get() >= 1
    }

    def "PUT compliance specs preserve required immutable top-level attributes against a server rejecting immutable changes with 400 mutability"() {
        given:
        requireImmutableTenantId.set(true)
        defaultActiveTrue.set(true)

        when:
        TestExecutionSummary summary = runSpecMethods(baseUrl, [
            [Rfc7644VersioningSpec, "RFC7644-3.14-9216ff: When supported, SCIM ETags MUST be specified as an HTTP header"],
            [Rfc7644VersioningSpec, "RFC7644-3.14-03e418: With the returned ETag, clients MAY choose to retrieve the resource only if the resource has been modified."],
            [Rfc7644VersioningSpec, "RFC7644-3.14-8a6c49: If the service provider supports versioning of resources, the client MAY supply an If-Match header..."],
            [Rfc7643CommonAttributesSpec, "RFC7643-3.1-969b6d: id: Each representation of the resource MUST include a non-empty 'id' value."],
            [Rfc7643CommonAttributesSpec, "RFC7643-3.1-73e95d: id: It MUST be a stable, non-reassignable identifier that does not change when the same resource is..."],
            [Rfc7643CommonAttributesSpec, "RFC7643-3.1-4f6ee9: externalId: This attribute is OPTIONAL."],
            [Rfc7643CommonAttributesSpec, "RFC7643-3.1-96b4db: meta: This attribute SHALL be ignored when provided by clients."],
            [Rfc7644FilteringSpec, "RFC7644-3.4.2.2-a1f250: When applying a comparison (e.g., 'eq') or presence filter (e.g., 'pr') to a defaulted attribute, the..."],
            [Rfc7644VersioningImplicitSpec, "RFC7644-3.12-imp-333067: DELETE with stale If-Match returns 412 Precondition Failed without deleting, and DELETE with current If-Match succeeds with 204"],
            [Rfc7644LifecycleImplicitSpec, "RFC7644-3.12-imp-003be8: PUT omitting a required attribute (User.userName or Group.displayName) is rejected with 400 and preserves stored state"],
            [Rfc7644FormatsSpec, "RFC7644-3.9-c96999: Clients MAY request a partial resource representation on any operation that returns a resource within the..."]
        ])

        then:
        assert summary.failures.isEmpty() : summary.failures.collect { "${it.testIdentifier.displayName}: ${it.exception}" }.join("\n")
        summary.testsSucceededCount == 11
        summary.testsFailedCount == 0
        summary.testsAbortedCount == 0
    }

    def "paginated /ResourceTypes omitting User falls back to /ResourceTypes/User and discovers required extensions"() {
        given:
        requireCustomExtension.set(true)
        omitUserFromResourceTypesList.set(true)
        singleUserRtFetchCount.set(0)

        when:
        TestExecutionSummary summary = runSpecMethods(baseUrl, [
            [Rfc7644ResourcesSpec, "RFC7644-3.3-972658: Attributes whose mutability is 'readWrite' (see Section 2.2 of [RFC7643]) and that are omitted from the..."],
            [Rfc7644ResourcesSpec, "RFC7644-3.5-8de339: Implementers MUST support HTTP PUT as specified in Section 4.3 of [RFC7231]."]
        ])

        then:
        assert summary.failures.isEmpty() : summary.failures.collect { "${it.testIdentifier.displayName}: ${it.exception}" }.join("\n")
        summary.testsSucceededCount == 2
        summary.testsFailedCount == 0
        summary.testsAbortedCount == 0
        singleUserRtFetchCount.get() >= 1
    }

    def "partial /Schemas omitting optional Enterprise extension triggers fallback fetch and populates required extension attributes"() {
        given:
        omitEnterpriseFromSchemaList.set(true)
        requireEnterpriseCostCenter.set(true)
        singleEnterpriseSchemaFetchCount.set(0)

        when:
        TestExecutionSummary summary = runSpecMethods(baseUrl, [
            [Rfc7643CommonAttributesSpec, "RFC7643-3.3-c5f01e: Each value in the 'schemas' attribute indicates additive schema that MAY exist in a SCIM resource..."]
        ])

        then:
        assert summary.failures.isEmpty() : summary.failures.collect { "${it.testIdentifier.displayName}: ${it.exception}" }.join("\n")
        summary.testsSucceededCount == 1
        summary.testsFailedCount == 0
        summary.testsAbortedCount == 0
        singleEnterpriseSchemaFetchCount.get() >= 1
    }

    def "case-insensitive /ResourceTypes and /Schemas discovery keys are parsed accurately"() {
        given:
        requireCustomExtension.set(true)
        uppercaseDiscoveryKeys.set(true)

        when:
        TestExecutionSummary summary = runSpecMethods(baseUrl, [
            [Rfc7644ResourcesSpec, "RFC7644-3.3-972658: Attributes whose mutability is 'readWrite' (see Section 2.2 of [RFC7643]) and that are omitted from the..."],
            [Rfc7644ResourcesSpec, "RFC7644-3.5-8de339: Implementers MUST support HTTP PUT as specified in Section 4.3 of [RFC7231]."]
        ])

        then:
        assert summary.failures.isEmpty() : summary.failures.collect { "${it.testIdentifier.displayName}: ${it.exception}" }.join("\n")
        summary.testsSucceededCount == 2
        summary.testsFailedCount == 0
        summary.testsAbortedCount == 0
    }

    def "lazy ensureSchemasLoadedForPayload fetches unlisted schema once and deduplicates 404 schema fetches via attemptedSchemaIds"() {
        given:
        ValidatorConfiguration.useRunOverrides(baseUrl, "mock-token")
        ScimBaseSpec.resetRunState()
        ScimRunContext.beginRun("lazy-schema-run-${UUID.randomUUID()}")
        LazySchemaProbe.lazyCount = lazyExtSchemaFetchCount
        LazySchemaProbe.missingCount = missingExtSchemaFetchCount

        when:
        LauncherDiscoveryRequest request = LauncherDiscoveryRequestBuilder.request()
            .selectors(DiscoverySelectors.selectClass(LazySchemaProbe))
            .build()
        SummaryGeneratingListener listener = new SummaryGeneratingListener()
        LauncherFactory.create().execute(request, listener)
        TestExecutionSummary summary = listener.summary

        then:
        assert summary.failures.isEmpty() : summary.failures.collect { "${it.testIdentifier.displayName}: ${it.exception}" }.join("\n")
        summary.testsSucceededCount == 1
        summary.testsFailedCount == 0
        lazyExtSchemaFetchCount.get() == 1
        missingExtSchemaFetchCount.get() == 1

        cleanup:
        LazySchemaProbe.lazyCount = null
        LazySchemaProbe.missingCount = null
    }

    private static TestExecutionSummary runSpecMethods(String targetBaseUrl, List<List> classAndMethodPairs) {
        ValidatorConfiguration.useRunOverrides(targetBaseUrl, "mock-token")
        ScimBaseSpec.resetRunState()
        ScimRunContext.beginRun("strict-schema-run-${UUID.randomUUID()}")
        try {
            def builder = LauncherDiscoveryRequestBuilder.request()
            classAndMethodPairs.each { List pair ->
                builder.selectors(DiscoverySelectors.selectMethod(pair[0] as Class<?>, pair[1] as String))
            }
            LauncherDiscoveryRequest request = builder.build()
            SummaryGeneratingListener listener = new SummaryGeneratingListener()
            LauncherFactory.create().execute(request, listener)
            return listener.summary
        } finally {
            ScimBaseSpec.resetRunState()
            ScimRunContext.endRun()
            ValidatorConfiguration.clearRunOverrides()
        }
    }

    private void handleRequest(HttpExchange ex) {
        String method = ex.requestMethod
        String path = ex.requestURI.path.replaceFirst("^/scim/v2", "")
        String query = ex.requestURI.rawQuery ?: ""

        if (method == "GET" && path == "/ServiceProviderConfig") {
            sendJson(ex, 200, [
                schemas              : [ScimBaseSpec.SPC_SCHEMA],
                patch                : [supported: true],
                bulk                 : [supported: false, maxOperations: 0, maxPayloadSize: 0],
                filter               : [supported: true, maxResults: 200],
                changePassword       : [supported: false],
                sort                 : [supported: false],
                etag                 : [supported: true],
                authenticationSchemes: [[name: "Bearer", description: "Bearer", type: "oauthbearertoken"]]
            ])
            return
        }

        if (method == "GET" && path.startsWith("/ResourceTypes")) {
            List<Map> userExts = requireCustomExtension.get()
                ? [[schema: REQ_EXT_SCHEMA, required: true], [schema: ENTERPRISE_SCHEMA, required: false]]
                : [[schema: ENTERPRISE_SCHEMA, required: false]]
            Map userRt = [
                schemas         : ["urn:ietf:params:scim:schemas:core:2.0:ResourceType"],
                id              : "User",
                name            : "User",
                endpoint        : "/Users",
                schema          : USER_SCHEMA,
                schemaExtensions: userExts
            ]
            Map groupRt = [
                schemas         : ["urn:ietf:params:scim:schemas:core:2.0:ResourceType"],
                id              : "Group",
                name            : "Group",
                endpoint        : "/Groups",
                schema          : GROUP_SCHEMA,
                schemaExtensions: []
            ]
            if (path == "/ResourceTypes") {
                if (listDiscoveryEndpointsReturn404.get()) {
                    sendError(ex, 404, null, "Not found")
                } else {
                    List<Map> listedRts = omitUserFromResourceTypesList.get() ? [groupRt] : [userRt, groupRt]
                    sendJson(ex, 200, maybeTransformDiscoveryDoc(listResponse(listedRts)))
                }
            } else if (path == "/ResourceTypes/User") {
                singleUserRtFetchCount.incrementAndGet()
                sendJson(ex, 200, maybeTransformDiscoveryDoc(userRt))
            } else if (path == "/ResourceTypes/Group") {
                sendJson(ex, 200, maybeTransformDiscoveryDoc(groupRt))
            } else {
                sendError(ex, 404, null, "ResourceType not found")
            }
            return
        }

        if (method == "GET" && path.startsWith("/Schemas")) {
            Map userSchema = buildStrictUserSchema(requireImmutableTenantId.get())
            Map groupSchema = buildGroupSchema()
            Map entSchema = buildEnterpriseSchema(requireEnterpriseCostCenter.get())
            Map extSchema = buildRequiredExtSchema()
            if (path == "/Schemas") {
                if (listDiscoveryEndpointsReturn404.get()) {
                    sendError(ex, 404, null, "Not found")
                } else {
                    List<Map> listed = [userSchema, groupSchema]
                    if (!omitEnterpriseFromSchemaList.get()) {
                        listed << entSchema
                    }
                    if (!omitRequiredExtFromSchemaList.get()) {
                        listed << extSchema
                    }
                    sendJson(ex, 200, maybeTransformDiscoveryDoc(listResponse(listed)))
                }
            } else if (path == "/Schemas/${USER_SCHEMA}") {
                sendJson(ex, 200, maybeTransformDiscoveryDoc(userSchema))
            } else if (path == "/Schemas/${GROUP_SCHEMA}") {
                sendJson(ex, 200, maybeTransformDiscoveryDoc(groupSchema))
            } else if (path == "/Schemas/${ENTERPRISE_SCHEMA}") {
                singleEnterpriseSchemaFetchCount.incrementAndGet()
                sendJson(ex, 200, maybeTransformDiscoveryDoc(entSchema))
            } else if (path == "/Schemas/${REQ_EXT_SCHEMA}") {
                singleExtSchemaFetchCount.incrementAndGet()
                sendJson(ex, 200, maybeTransformDiscoveryDoc(extSchema))
            } else if (path == "/Schemas/${LAZY_EXT_SCHEMA}") {
                lazyExtSchemaFetchCount.incrementAndGet()
                sendJson(ex, 200, [
                    schemas   : ["urn:ietf:params:scim:schemas:core:2.0:Schema"],
                    id        : LAZY_EXT_SCHEMA,
                    name      : "LazyUserExtension",
                    attributes: [
                        [name: "lazyToken", type: "string", multiValued: false, required: true, mutability: "readWrite", returned: "default"]
                    ]
                ])
            } else if (path == "/Schemas/${MISSING_EXT_SCHEMA}") {
                missingExtSchemaFetchCount.incrementAndGet()
                sendError(ex, 404, null, "Schema not found")
            } else {
                sendError(ex, 404, null, "Schema not found")
            }
            return
        }

        if (method == "POST" && path == "/Users") {
            Map body = readJson(ex)
            String validationErr = validateStrictUserPayload(body)
            if (validationErr != null) {
                sendError(ex, 400, "invalidValue", validationErr)
                return
            }
            String id = UUID.randomUUID().toString()
            Map<String, Object> stored = sanitizeUserForStorage(body, id, null)
            users[id] = stored
            Map<String, Object> projected = projectResource(stored, query)
            sendJson(ex, 201, projected, [ETag: stored.meta.version as String, "Content-Location": stored.meta.location as String])
            return
        }

        if (method == "GET" && path == "/Users") {
            String filter = queryParam(query, "filter") ?: ""
            List<Map<String, Object>> matched = users.values().findAll { Map<String, Object> u ->
                matchesSimpleFilter(u, filter)
            }.collect { projectResource(it, query) }
            sendJson(ex, 200, listResponse(matched))
            return
        }

        if (path.startsWith("/Users/")) {
            String id = path.substring("/Users/".length())
            Map<String, Object> existing = users[id]
            if (existing == null) {
                sendError(ex, 404, null, "User not found")
                return
            }
            String currentVersion = existing.meta.version as String
            if (method == "GET") {
                String ifNoneMatch = ex.requestHeaders.getFirst("If-None-Match")
                if (ifNoneMatch != null && ifNoneMatch == currentVersion) {
                    ex.sendResponseHeaders(304, -1)
                    ex.close()
                    return
                }
                Map<String, Object> projected = projectResource(existing, query)
                sendJson(ex, 200, projected, [ETag: currentVersion, "Content-Location": existing.meta.location as String])
                return
            }
            if (method == "PUT") {
                String ifMatch = ex.requestHeaders.getFirst("If-Match")
                if (ifMatch != null && ifMatch != currentVersion) {
                    sendError(ex, 412, null, "Precondition failed")
                    return
                }
                Map body = readJson(ex)
                String validationErr = validateStrictUserPayload(body)
                if (validationErr != null) {
                    sendError(ex, 400, "invalidValue", validationErr)
                    return
                }
                if (requireImmutableTenantId.get() && existing.tenantId != null && body.tenantId != existing.tenantId) {
                    sendError(ex, 400, "mutability", "Immutable attribute tenantId cannot be modified")
                    return
                }
                Map<String, Object> updated = sanitizeUserForStorage(body, id, existing)
                users[id] = updated
                Map<String, Object> projected = projectResource(updated, query)
                sendJson(ex, 200, projected, [ETag: updated.meta.version as String, "Content-Location": updated.meta.location as String])
                return
            }
            if (method == "PATCH") {
                String ifMatch = ex.requestHeaders.getFirst("If-Match")
                if (ifMatch != null && ifMatch != currentVersion) {
                    sendError(ex, 412, null, "Precondition failed")
                    return
                }
                Map body = readJson(ex)
                List ops = (body.Operations instanceof List) ? (body.Operations as List) : []
                Map<String, Object> working = deepCopyMap(existing)
                for (Object opObj : ops) {
                    Map op = opObj as Map
                    String action = op.op?.toString()?.toLowerCase(Locale.ROOT)
                    String attrPath = op.path?.toString()
                    if (action == "remove" && attrPath != null) {
                        if (attrPath.equalsIgnoreCase("userName") || attrPath.equalsIgnoreCase("id") ||
                            attrPath.equalsIgnoreCase("name") || attrPath.equalsIgnoreCase("name.givenName") ||
                            attrPath.equalsIgnoreCase("name.familyName")) {
                            sendError(ex, 400, "mutability", "Cannot remove required or readOnly attribute ${attrPath}")
                            return
                        }
                        if (attrPath.contains(".")) {
                            String[] parts = attrPath.split("\\.", 2)
                            if (working[parts[0]] instanceof Map) {
                                ((Map) working[parts[0]]).remove(parts[1])
                            }
                        } else {
                            working.remove(attrPath)
                        }
                    } else if ((action == "replace" || action == "add") && attrPath != null) {
                        working[attrPath] = op.value
                    }
                }
                Map<String, Object> meta = new LinkedHashMap<>(working.meta as Map)
                meta.version = "W/\"${versionCounter.incrementAndGet()}\"".toString()
                working.meta = meta
                users[id] = working
                Map<String, Object> projected = projectResource(working, query)
                sendJson(ex, 200, projected, [ETag: meta.version as String])
                return
            }
            if (method == "DELETE") {
                String ifMatch = ex.requestHeaders.getFirst("If-Match")
                if (ifMatch != null && ifMatch != currentVersion) {
                    sendError(ex, 412, null, "Precondition failed")
                    return
                }
                users.remove(id)
                ex.sendResponseHeaders(204, -1)
                ex.close()
                return
            }
        }

        if (method == "POST" && path == "/Groups") {
            Map body = readJson(ex)
            if (!(body.displayName instanceof String) || ((String) body.displayName).isBlank()) {
                sendError(ex, 400, "invalidValue", "Group displayName is required")
                return
            }
            String id = UUID.randomUUID().toString()
            Map<String, Object> stored = new LinkedHashMap<>(body)
            stored.schemas = [GROUP_SCHEMA]
            stored.id = id
            stored.meta = [
                resourceType: "Group",
                created     : "2026-01-01T00:00:00Z",
                lastModified: "2026-01-01T00:00:00Z",
                location    : "${baseUrl}/Groups/${id}".toString(),
                version     : "W/\"${versionCounter.incrementAndGet()}\"".toString()
            ]
            groups[id] = stored
            syncGroupMemberships()
            sendJson(ex, 201, stored, [ETag: stored.meta.version as String, "Content-Location": stored.meta.location as String])
            return
        }

        if (path.startsWith("/Groups/")) {
            String id = path.substring("/Groups/".length())
            Map<String, Object> existing = groups[id]
            if (existing == null) {
                sendError(ex, 404, null, "Group not found")
                return
            }
            if (method == "GET") {
                sendJson(ex, 200, existing, [ETag: existing.meta.version as String])
                return
            }
            if (method == "PUT") {
                Map body = readJson(ex)
                if (!(body.displayName instanceof String) || ((String) body.displayName).isBlank()) {
                    sendError(ex, 400, "invalidValue", "Group displayName is required")
                    return
                }
                Map<String, Object> updated = new LinkedHashMap<>(body)
                updated.schemas = [GROUP_SCHEMA]
                updated.id = id
                Map<String, Object> meta = new LinkedHashMap<>(existing.meta as Map)
                meta.version = "W/\"${versionCounter.incrementAndGet()}\"".toString()
                updated.meta = meta
                groups[id] = updated
                syncGroupMemberships()
                sendJson(ex, 200, updated, [ETag: meta.version as String])
                return
            }
            if (method == "DELETE") {
                groups.remove(id)
                syncGroupMemberships()
                ex.sendResponseHeaders(204, -1)
                ex.close()
                return
            }
        }

        sendError(ex, 404, null, "Unhandled route ${method} ${path}")
    }

    private String validateStrictUserPayload(Map body) {
        if (!(body.userName instanceof String) || ((String) body.userName).isBlank()) {
            return "userName is required"
        }
        if (!(body.name instanceof Map)) {
            return "name is required"
        }
        Map name = body.name as Map
        if (!(name.givenName instanceof String) || ((String) name.givenName).isBlank()) {
            return "name.givenName is required"
        }
        if (!(name.familyName instanceof String) || ((String) name.familyName).isBlank()) {
            return "name.familyName is required"
        }
        if (requireImmutableTenantId.get()) {
            if (!(body.tenantId instanceof String) || ((String) body.tenantId).isBlank()) {
                return "tenantId is required"
            }
        }
        if (requireCustomExtension.get()) {
            List schemas = (body.schemas instanceof List) ? (body.schemas as List) : []
            Map ext = (body[REQ_EXT_SCHEMA] instanceof Map) ? (body[REQ_EXT_SCHEMA] as Map) : null
            if (!schemas.contains(REQ_EXT_SCHEMA) || ext == null || !(ext.orgCode instanceof String) || ((String) ext.orgCode).isBlank()) {
                return "Required extension ${REQ_EXT_SCHEMA} with orgCode is required"
            }
        }
        if (requireEnterpriseCostCenter.get()) {
            List schemas = (body.schemas instanceof List) ? (body.schemas as List) : []
            if (schemas.contains(ENTERPRISE_SCHEMA)) {
                Map ent = (body[ENTERPRISE_SCHEMA] instanceof Map) ? (body[ENTERPRISE_SCHEMA] as Map) : null
                if (ent == null || !(ent.costCenter instanceof String) || ((String) ent.costCenter).isBlank()) {
                    return "Enterprise extension requires costCenter"
                }
            }
        }
        return null
    }

    private Map<String, Object> sanitizeUserForStorage(Map body, String id, Map<String, Object> existing) {
        Map<String, Object> stored = new LinkedHashMap<>()
        List<String> rawSchemas = (body.schemas instanceof List) ? (body.schemas as List).collect { it.toString() }.unique() : [USER_SCHEMA]
        stored.schemas = rawSchemas
        stored.id = id
        body.each { k, v ->
            String key = k.toString()
            if (key in ["schemas", "id", "meta", "groups"]) {
                return
            }
            if (v == null || (v instanceof List && ((List) v).isEmpty())) {
                return
            }
            stored[key] = v
        }
        if (defaultActiveTrue.get() && !stored.containsKey("active")) {
            stored.active = true
        }
        if (existing != null && existing.groups) {
            stored.groups = existing.groups
        }
        String createdAt = existing != null ? (existing.meta.created as String) : "2026-01-01T00:00:00Z"
        stored.meta = [
            resourceType: "User",
            created     : createdAt,
            lastModified: "2026-01-01T00:00:01Z",
            location    : "${baseUrl}/Users/${id}".toString(),
            version     : "W/\"${versionCounter.incrementAndGet()}\"".toString()
        ]
        return stored
    }

    private void syncGroupMemberships() {
        users.values().each { it.remove("groups") }
        groups.values().each { Map<String, Object> grp ->
            List members = (grp.members instanceof List) ? (grp.members as List) : []
            members.each { Object m ->
                String memberId = (m instanceof Map) ? ((Map) m).value?.toString() : null
                Map<String, Object> user = memberId != null ? users[memberId] : null
                if (user != null) {
                    List userGroups = (user.groups instanceof List) ? (user.groups as List) : []
                    userGroups << [value: grp.id, '$ref': grp.meta.location, display: grp.displayName, type: "direct"]
                    user.groups = userGroups
                }
            }
        }
    }

    private static Map<String, Object> projectResource(Map<String, Object> doc, String query) {
        String attrsParam = queryParam(query, "attributes")
        String exclParam = queryParam(query, "excludedAttributes")
        Map<String, Object> copy = deepCopyMap(doc)
        if (attrsParam) {
            Set<String> keep = (attrsParam.split(",").collect { it.trim().toLowerCase(Locale.ROOT) } as Set<String>) + (["schemas", "id"] as Set<String>)
            Map<String, Object> filtered = new LinkedHashMap<>()
            copy.each { k, v ->
                if (keep.contains(k.toLowerCase(Locale.ROOT))) {
                    filtered[k] = v
                }
            }
            return filtered
        }
        if (exclParam) {
            Set<String> drop = exclParam.split(",").collect { it.trim().toLowerCase(Locale.ROOT) } as Set<String>
            drop.remove("id")
            drop.remove("schemas")
            copy.keySet().removeIf { drop.contains(it.toLowerCase(Locale.ROOT)) }
        }
        return copy
    }

    private static boolean matchesSimpleFilter(Map<String, Object> user, String filter) {
        if (!filter || filter.isBlank()) {
            return true
        }
        List<String> clauses = filter.split(/\s+and\s+/) as List<String>
        return clauses.every { String clause ->
            def eqMatch = (clause.trim() =~ /^(\w+)\s+eq\s+"([^"]*)"$/)
            if (eqMatch.matches()) {
                return user[eqMatch.group(1)]?.toString()?.equalsIgnoreCase(eqMatch.group(2))
            }
            def boolEqMatch = (clause.trim() =~ /^(\w+)\s+eq\s+(true|false)$/)
            if (boolEqMatch.matches()) {
                return user[boolEqMatch.group(1)]?.toString()?.equalsIgnoreCase(boolEqMatch.group(2))
            }
            def swMatch = (clause.trim() =~ /^(\w+)\s+sw\s+"([^"]*)"$/)
            if (swMatch.matches()) {
                return user[swMatch.group(1)]?.toString()?.toLowerCase(Locale.ROOT)?.startsWith(swMatch.group(2).toLowerCase(Locale.ROOT))
            }
            def prMatch = (clause.trim() =~ /^(\w+)\s+pr$/)
            if (prMatch.matches()) {
                Object val = user[prMatch.group(1)]
                return val != null && !(val instanceof List && ((List) val).isEmpty())
            }
            return true
        }
    }

    private static Map<String, Object> buildStrictUserSchema(boolean includeImmutableTenantId = false) {
        List<Map<String, Object>> attrs = [
            [name: "userName", type: "string", multiValued: false, required: true, caseExact: false, mutability: "readWrite", returned: "default", uniqueness: "server"],
            [name: "name", type: "complex", multiValued: false, required: true, mutability: "readWrite", returned: "default", subAttributes: [
                [name: "formatted", type: "string", multiValued: false, required: false, caseExact: false, mutability: "readWrite", returned: "default"],
                [name: "familyName", type: "string", multiValued: false, required: true, caseExact: false, mutability: "readWrite", returned: "default"],
                [name: "givenName", type: "string", multiValued: false, required: true, caseExact: false, mutability: "readWrite", returned: "default"],
                [name: "middleName", type: "string", multiValued: false, required: false, caseExact: false, mutability: "readWrite", returned: "default"],
                [name: "honorificPrefix", type: "string", multiValued: false, required: false, caseExact: false, mutability: "readWrite", returned: "default"],
                [name: "honorificSuffix", type: "string", multiValued: false, required: false, caseExact: false, mutability: "readWrite", returned: "default"]
            ]],
            [name: "displayName", type: "string", multiValued: false, required: false, caseExact: false, mutability: "readWrite", returned: "default"],
            [name: "nickName", type: "string", multiValued: false, required: false, caseExact: false, mutability: "readWrite", returned: "default"],
            [name: "profileUrl", type: "reference", multiValued: false, required: false, referenceTypes: ["external"], mutability: "readWrite", returned: "default"],
            [name: "title", type: "string", multiValued: false, required: false, caseExact: false, mutability: "readWrite", returned: "default"],
            [name: "userType", type: "string", multiValued: false, required: false, caseExact: false, mutability: "readWrite", returned: "default"],
            [name: "preferredLanguage", type: "string", multiValued: false, required: false, caseExact: false, mutability: "readWrite", returned: "default"],
            [name: "locale", type: "string", multiValued: false, required: false, caseExact: false, mutability: "readWrite", returned: "default"],
            [name: "timezone", type: "string", multiValued: false, required: false, caseExact: false, mutability: "readWrite", returned: "default"],
            [name: "active", type: "boolean", multiValued: false, required: false, mutability: "readWrite", returned: "default"],
            [name: "password", type: "string", multiValued: false, required: false, mutability: "writeOnly", returned: "never"],
            [name: "emails", type: "complex", multiValued: true, required: false, mutability: "readWrite", returned: "default", subAttributes: [
                [name: "value", type: "string", multiValued: false, required: false, mutability: "readWrite", returned: "default"],
                [name: "display", type: "string", multiValued: false, required: false, mutability: "readWrite", returned: "default"],
                [name: "type", type: "string", multiValued: false, required: false, canonicalValues: ["work", "home", "other"], mutability: "readWrite", returned: "default"],
                [name: "primary", type: "boolean", multiValued: false, required: false, mutability: "readWrite", returned: "default"]
            ]],
            [name: "phoneNumbers", type: "complex", multiValued: true, required: false, mutability: "readWrite", returned: "default", subAttributes: [
                [name: "value", type: "string", multiValued: false, required: false, mutability: "readWrite", returned: "default"],
                [name: "type", type: "string", multiValued: false, required: false, canonicalValues: ["work", "home", "mobile"], mutability: "readWrite", returned: "default"],
                [name: "primary", type: "boolean", multiValued: false, required: false, mutability: "readWrite", returned: "default"]
            ]],
            [name: "entitlements", type: "complex", multiValued: true, required: false, mutability: "readWrite", returned: "default", subAttributes: [
                [name: "value", type: "string", multiValued: false, required: false, mutability: "readWrite", returned: "default"],
                [name: "type", type: "string", multiValued: false, required: false, mutability: "readWrite", returned: "default"],
                [name: "primary", type: "boolean", multiValued: false, required: false, mutability: "readWrite", returned: "default"]
            ]],
            [name: "roles", type: "complex", multiValued: true, required: false, mutability: "readWrite", returned: "default", subAttributes: [
                [name: "value", type: "string", multiValued: false, required: false, mutability: "readWrite", returned: "default"],
                [name: "type", type: "string", multiValued: false, required: false, mutability: "readWrite", returned: "default"],
                [name: "primary", type: "boolean", multiValued: false, required: false, mutability: "readWrite", returned: "default"]
            ]],
            [name: "groups", type: "complex", multiValued: true, required: false, mutability: "readOnly", returned: "default", subAttributes: [
                [name: "value", type: "string", multiValued: false, required: false, mutability: "readOnly", returned: "default"],
                [name: '$ref', type: "reference", multiValued: false, required: false, referenceTypes: ["Group"], mutability: "readOnly", returned: "default"],
                [name: "display", type: "string", multiValued: false, required: false, mutability: "readOnly", returned: "default"],
                [name: "type", type: "string", multiValued: false, required: false, mutability: "readOnly", returned: "default"]
            ]]
        ]
        if (includeImmutableTenantId) {
            attrs << [name: "tenantId", type: "string", multiValued: false, required: true, caseExact: false, mutability: "immutable", returned: "default", uniqueness: "none"]
        }
        return [
            schemas   : ["urn:ietf:params:scim:schemas:core:2.0:Schema"],
            id        : USER_SCHEMA,
            name      : "User",
            attributes: attrs
        ]
    }

    private static Map<String, Object> buildGroupSchema() {
        return [
            schemas   : ["urn:ietf:params:scim:schemas:core:2.0:Schema"],
            id        : GROUP_SCHEMA,
            name      : "Group",
            attributes: [
                [name: "displayName", type: "string", multiValued: false, required: true, mutability: "readWrite", returned: "default"],
                [name: "members", type: "complex", multiValued: true, required: false, mutability: "readWrite", returned: "default", subAttributes: [
                    [name: "value", type: "string", multiValued: false, required: false, mutability: "immutable", returned: "default"],
                    [name: '$ref', type: "reference", multiValued: false, required: false, referenceTypes: ["User", "Group"], mutability: "immutable", returned: "default"],
                    [name: "type", type: "string", multiValued: false, required: false, mutability: "immutable", returned: "default"]
                ]]
            ]
        ]
    }

    private static Map<String, Object> buildEnterpriseSchema(boolean requireCostCenter = false) {
        List<Map<String, Object>> attrs = [
            [name: "employeeNumber", type: "string", multiValued: false, required: false, mutability: "readWrite", returned: "default"],
            [name: "department", type: "string", multiValued: false, required: false, mutability: "readWrite", returned: "default"]
        ]
        if (requireCostCenter) {
            attrs << [name: "costCenter", type: "string", multiValued: false, required: true, mutability: "readWrite", returned: "default"]
        }
        return [
            schemas   : ["urn:ietf:params:scim:schemas:core:2.0:Schema"],
            id        : ENTERPRISE_SCHEMA,
            name      : "EnterpriseUser",
            attributes: attrs
        ]
    }

    private Object maybeTransformDiscoveryDoc(Object node) {
        if (!uppercaseDiscoveryKeys.get()) {
            return node
        }
        Map<String, String> keyMap = [
            Resources       : "RESOURCES",
            id              : "ID",
            name            : "Name",
            endpoint        : "Endpoint",
            schemaExtensions: "SchemaExtensions",
            schema          : "Schema",
            required        : "Required",
            attributes      : "Attributes",
            subAttributes   : "SubAttributes",
            type            : "Type",
            mutability      : "Mutability"
        ]
        if (node instanceof Map) {
            Map<Object, Object> out = new LinkedHashMap<>()
            ((Map<?, ?>) node).each { k, v ->
                String ks = k.toString()
                out.put(keyMap.getOrDefault(ks, ks), maybeTransformDiscoveryDoc(v))
            }
            return out
        }
        if (node instanceof List) {
            return ((List<?>) node).collect { maybeTransformDiscoveryDoc(it) }
        }
        return node
    }

    private static Map<String, Object> buildRequiredExtSchema() {
        return [
            schemas   : ["urn:ietf:params:scim:schemas:core:2.0:Schema"],
            id        : REQ_EXT_SCHEMA,
            name      : "StrictUserExtension",
            attributes: [
                [name: "orgCode", type: "string", multiValued: false, required: true, mutability: "readWrite", returned: "default"]
            ]
        ]
    }

    private static Map<String, Object> listResponse(List items) {
        return [
            schemas     : [LIST_SCHEMA],
            totalResults: items.size(),
            startIndex  : 1,
            itemsPerPage: items.size(),
            Resources   : items
        ]
    }

    private static Map<String, Object> deepCopyMap(Map<String, Object> map) {
        return new JsonSlurper().parseText(JsonOutput.toJson(map)) as Map<String, Object>
    }

    private static Map readJson(HttpExchange ex) {
        String raw = new String(ex.requestBody.readAllBytes(), StandardCharsets.UTF_8)
        return raw.isBlank() ? [:] : (new JsonSlurper().parseText(raw) as Map)
    }

    private static String queryParam(String query, String name) {
        if (!query) return null
        for (String pair : query.split("&")) {
            String[] kv = pair.split("=", 2)
            if (kv.length == 2 && URLDecoder.decode(kv[0], StandardCharsets.UTF_8) == name) {
                return URLDecoder.decode(kv[1], StandardCharsets.UTF_8)
            }
        }
        return null
    }

    private static void sendJson(HttpExchange ex, int status, Object body, Map<String, String> extraHeaders = [:]) {
        byte[] bytes = JsonOutput.toJson(body).getBytes(StandardCharsets.UTF_8)
        ex.responseHeaders.set("Content-Type", "application/scim+json")
        extraHeaders.each { k, v -> if (v) ex.responseHeaders.set(k, v) }
        ex.sendResponseHeaders(status, bytes.length)
        ex.responseBody.write(bytes)
        ex.close()
    }

    private static void sendError(HttpExchange ex, int status, String scimType, String detail) {
        Map<String, Object> err = new LinkedHashMap<>([
            schemas: [ERROR_SCHEMA],
            status : status as String,
            detail : detail
        ])
        if (scimType) err.scimType = scimType
        sendJson(ex, status, err)
    }

    static class LazySchemaProbe extends ScimBaseSpec {
        static AtomicInteger lazyCount
        static AtomicInteger missingCount

        def "lazy extension schema is fetched once and missing schema 404 is deduplicated"() {
            expect: "unlisted extension schemas are not fetched during initial discovery"
            lazyCount.get() == 0
            missingCount.get() == 0

            when: "buildUserPayload references an unlisted extension schema twice"
            Map<String, Object> firstLazy = buildUserPayload([schemas: [USER_SCHEMA, LAZY_EXT_SCHEMA]])
            Map<String, Object> secondLazy = buildUserPayload([schemas: [USER_SCHEMA, LAZY_EXT_SCHEMA]])

            then: "the schema is fetched lazily exactly once and its required attribute is synthesized on both payloads"
            lazyCount.get() == 1
            firstLazy[LAZY_EXT_SCHEMA]?.lazyToken instanceof String && !((String) firstLazy[LAZY_EXT_SCHEMA].lazyToken).isBlank()
            secondLazy[LAZY_EXT_SCHEMA]?.lazyToken instanceof String && !((String) secondLazy[LAZY_EXT_SCHEMA].lazyToken).isBlank()

            when: "buildUserPayload references a nonexistent 404 schema URN twice"
            buildUserPayload([schemas: [USER_SCHEMA, MISSING_EXT_SCHEMA]])
            buildUserPayload([schemas: [USER_SCHEMA, MISSING_EXT_SCHEMA]])

            then: "attemptedSchemaIds deduplicates the failed lookup so /Schemas/{missing} is requested only once"
            missingCount.get() == 1
        }
    }
}
