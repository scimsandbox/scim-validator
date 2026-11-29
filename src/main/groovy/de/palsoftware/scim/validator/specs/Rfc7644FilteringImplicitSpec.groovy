package de.palsoftware.scim.validator.specs

import de.palsoftware.scim.validator.base.ScimBaseSpec
import de.palsoftware.scim.validator.base.spec.RequiresCapability
import de.palsoftware.scim.validator.base.spec.SpecRef
import io.restassured.response.Response
import org.opentest4j.TestAbortedException

import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime

/**
 * Implicit filtering and attribute notation requirements from RFC 7644 §3.4.2.2 Table 3
 * (gt/ge/lt/le ordering on String, DateTime, and Integer; discriminating ne/co/sw/ew/pr semantics)
 * and RFC 7644 §3.10 (case-insensitive URN, attribute, and sub-attribute notation).
 */
class Rfc7644FilteringImplicitSpec extends ScimBaseSpec {

    // ─── helpers ─────────────────────────────────────────────────────────

    private static String tag() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 10)
    }

    private Map mkUser(String userName, Map extra = [:]) {
        Map overrides = [userName: userName]
        overrides.putAll(extra)
        Response r = createUser(overrides)
        assert r.statusCode() == 201 :
            "setup: POST /Users must return 201 but was ${r.statusCode()}: ${r.body().asString().take(300)}"
        return (Map) r.jsonPath().get("")
    }

    private Response filterUsers(String filter) {
        return scimRequest().queryParam("filter", filter).get("/Users")
    }

    private static List<String> userNamesOf(Response r) {
        return (r.jsonPath().getList("Resources.userName") ?: []).collect { it as String }
    }

    private static List<String> idsOf(Response r) {
        return (r.jsonPath().getList("Resources.id") ?: []).collect { it as String }
    }

    private void assertFilterUserNames(String filter, List<String> expectedUserNames, String context) {
        Response r = filterUsers(filter)
        assert r.statusCode() == 200 :
            "RFC 7644 3.4.2.2 (${context}): filter '${filter}' must return 200 but was ${r.statusCode()}: ${r.body().asString().take(300)}"
        List<String> actual = userNamesOf(r).sort()
        List<String> expected = new ArrayList<>(expectedUserNames).sort()
        assert actual == expected :
            "RFC 7644 3.4.2.2 (${context}): filter '${filter}' expected ${expected} but got ${actual}"
        assert r.jsonPath().getInt("totalResults") == expected.size() :
            "RFC 7644 3.4.2.2 (${context}): filter '${filter}' expected totalResults=${expected.size()} but got ${r.jsonPath().get('totalResults')}"
    }

    private Map findWritableUserIntegerAttribute() {
        List<String> schemaUrns = []
        Response rtResp = scimRequestQuiet().get("/ResourceTypes/User")
        if (rtResp.statusCode() == 200) {
            String coreUrn = rtResp.jsonPath().getString("schema")
            if (hasText(coreUrn)) {
                schemaUrns << coreUrn
            }
            List<Map> exts = rtResp.jsonPath().getList("schemaExtensions") ?: []
            exts.each { Map ext ->
                String extUrn = ext?.schema?.toString()?.trim()
                if (hasText(extUrn) && !schemaUrns.contains(extUrn)) {
                    schemaUrns << extUrn
                }
            }
        }
        if (schemaUrns.isEmpty()) {
            schemaUrns << USER_SCHEMA
            if (getCapabilityState("enterprise") == de.palsoftware.scim.validator.base.CapabilityState.SUPPORTED) {
                schemaUrns << ENTERPRISE_USER_SCHEMA
            }
        }

        for (String urn : schemaUrns) {
            Response schemaResp = scimRequestQuiet().get("/Schemas/${urn}")
            if (schemaResp.statusCode() != 200) {
                continue
            }
            def attrs = schemaResp.jsonPath().get("attributes")
            if (!(attrs instanceof List)) {
                continue
            }
            for (def attr : attrs) {
                if (!(attr instanceof Map)) {
                    continue
                }
                if (isWritableSingleInteger(attr)) {
                    return [
                        schemaUrn : urn,
                        isExtension: (urn != USER_SCHEMA),
                        attrName  : attr.name as String,
                        subAttr   : null
                    ]
                }
                if (attr.type?.toString()?.equalsIgnoreCase("complex") && !asBoolean(attr.multiValued, false)) {
                    String parentMut = attr.mutability?.toString()?.trim()?.toLowerCase(Locale.ROOT) ?: "readwrite"
                    if (parentMut in ["readonly", "writeonly"]) {
                        continue
                    }
                    List subs = (attr.subAttributes instanceof List) ? (List) attr.subAttributes : []
                    for (def sub : subs) {
                        if (sub instanceof Map && isWritableSingleInteger(sub)) {
                            return [
                                schemaUrn : urn,
                                isExtension: (urn != USER_SCHEMA),
                                attrName  : attr.name as String,
                                subAttr   : sub.name as String
                            ]
                        }
                    }
                }
            }
        }
        return null
    }

    private static boolean isWritableSingleInteger(Map attr) {
        String name = attr.name?.toString()?.trim()
        if (!name) return false
        String type = attr.type?.toString()?.trim()?.toLowerCase(Locale.ROOT)
        if (type != "integer") return false
        if (asBoolean(attr.multiValued, false)) return false
        String mutability = attr.mutability?.toString()?.trim()?.toLowerCase(Locale.ROOT) ?: "readwrite"
        if (mutability in ["readonly", "writeonly"]) return false
        String returned = attr.returned?.toString()?.trim()?.toLowerCase(Locale.ROOT) ?: "default"
        if (returned == "never") return false
        return true
    }

    // ─── features ────────────────────────────────────────────────────────

    // RFC 7644 section 3.4.2.2 (Filtering, Table 3 gt/ge/lt/le), implicit MUST (positive), lines 992-1000
    // If the attribute value is greater than the operator value, there is a match. The actual comparison is dependent on the attribute type.
    // For string attribute types, this is a lexicographical comparison, and for DateTime types, it is a chronological comparison.
    // For integer attributes, it is a comparison by numeric value.
    @SpecRef("RFC7644-3.4.2.2-imp-350272")
    @RequiresCapability("filter")
    def "RFC7644-3.4.2.2-imp-350272: Ordering operators (gt, ge, lt, le) on String attributes follow exact lexicographical boundaries"() {
        given: "three uniquely prefixed users ordered lexicographically"
        String prefix = "ord_${tag()}_"
        String uAlpha = "${prefix}1_alpha"
        String uBravo = "${prefix}2_bravo"
        String uCharlie = "${prefix}3_charlie"
        mkUser(uAlpha)
        mkUser(uBravo)
        mkUser(uCharlie)
        String scope = "userName sw \"${prefix}\""

        expect: "gt, ge, lt, and le enforce exact strict and inclusive lexicographical boundaries"
        assertFilterUserNames("${scope} and userName gt \"${uBravo}\"", [uCharlie], "string gt boundary")
        assertFilterUserNames("${scope} and userName ge \"${uBravo}\"", [uBravo, uCharlie], "string ge boundary")
        assertFilterUserNames("${scope} and userName lt \"${uBravo}\"", [uAlpha], "string lt boundary")
        assertFilterUserNames("${scope} and userName le \"${uBravo}\"", [uAlpha, uBravo], "string le boundary")
        assertFilterUserNames("${scope} and userName gt \"${uCharlie}\"", [], "string gt upper empty")
        assertFilterUserNames("${scope} and userName lt \"${uAlpha}\"", [], "string lt lower empty")
    }

    // RFC 7644 section 3.4.2.2 (Filtering, Table 3 gt/ge/lt/le), implicit MUST (positive), lines 1015-1023
    // If the attribute value is greater than or equal to the operator value, there is a match. The actual comparison is dependent on the attribute type.
    // For string attribute types, this is a lexicographical comparison, and for DateTime types, it is a chronological comparison.
    // For integer attributes, it is a comparison by numeric value.
    @SpecRef("RFC7644-3.4.2.2-imp-a954f2")
    @RequiresCapability("filter")
    def "RFC7644-3.4.2.2-imp-a954f2: Ordering operators (gt, ge, lt, le) on DateTime attributes follow chronological order using midpoint boundaries"() {
        given: "three uniquely prefixed users created >2s apart so midpoints are strictly separated even under 1s RFC 3339 truncation"
        String prefix = "dt_${tag()}_"
        String u1 = "${prefix}1"
        String u2 = "${prefix}2"
        String u3 = "${prefix}3"

        Map m1 = mkUser(u1)
        Thread.sleep(2500L)
        Map m2 = mkUser(u2)
        Thread.sleep(2500L)
        Map m3 = mkUser(u3)

        String c1 = m1.meta?.created as String
        String c2 = m2.meta?.created as String
        String c3 = m3.meta?.created as String
        assert hasText(c1) && hasText(c2) && hasText(c3) :
            "RFC 7643 3.1: meta.created must be present on all created users, got [${c1}, ${c2}, ${c3}]"

        Instant i1 = OffsetDateTime.parse(c1).toInstant()
        Instant i2 = OffsetDateTime.parse(c2).toInstant()
        Instant i3 = OffsetDateTime.parse(c3).toInstant()
        assert Duration.between(i1, i2).seconds >= 2 :
            "setup: expected >=2s between t1 (${c1}) and t2 (${c2})"
        assert Duration.between(i2, i3).seconds >= 2 :
            "setup: expected >=2s between t2 (${c2}) and t3 (${c3})"

        Instant mid12 = i1.plusMillis(Duration.between(i1, i2).toMillis().intdiv(2) as long)
        Instant mid23 = i2.plusMillis(Duration.between(i2, i3).toMillis().intdiv(2) as long)
        String scope = "userName sw \"${prefix}\""

        expect: "chronological gt, ge, lt, and le comparisons match strictly against midpoints and extreme bounds"
        assertFilterUserNames("${scope} and meta.created gt \"${mid23}\"", [u3], "dateTime gt mid23")
        assertFilterUserNames("${scope} and meta.created ge \"${mid23}\"", [u3], "dateTime ge mid23")
        assertFilterUserNames("${scope} and meta.created gt \"${mid12}\"", [u2, u3], "dateTime gt mid12")
        assertFilterUserNames("${scope} and meta.created ge \"${mid12}\"", [u2, u3], "dateTime ge mid12")
        assertFilterUserNames("${scope} and meta.created lt \"${mid12}\"", [u1], "dateTime lt mid12")
        assertFilterUserNames("${scope} and meta.created le \"${mid12}\"", [u1], "dateTime le mid12")
        assertFilterUserNames("${scope} and meta.created lt \"${mid23}\"", [u1, u2], "dateTime lt mid23")
        assertFilterUserNames("${scope} and meta.created le \"${mid23}\"", [u1, u2], "dateTime le mid23")
        assertFilterUserNames("${scope} and meta.created gt \"2099-01-01T00:00:00Z\"", [], "dateTime gt far future")
        assertFilterUserNames("${scope} and meta.created lt \"1970-01-01T00:00:00Z\"", [], "dateTime lt far past")
    }

    // RFC 7644 section 3.4.2.2 (Filtering, Table 3 gt/ge/lt/le), implicit MUST (positive), lines 1029-1037
    // If the attribute value is less than the operator value, there is a match. The actual comparison is dependent on the attribute type.
    // For string attribute types, this is a lexicographical comparison, and for DateTime types, it is a chronological comparison.
    // For integer attributes, it is a comparison by numeric value.
    @SpecRef("RFC7644-3.4.2.2-imp-cbe740")
    @RequiresCapability("filter")
    def "RFC7644-3.4.2.2-imp-cbe740: Ordering operators (gt, ge, lt, le) on integer attributes compare by numeric value"() {
        given: "a writable integer attribute discovered from /Schemas for User (core or supported extension)"
        Map intAttr = findWritableUserIntegerAttribute()
        if (intAttr == null) {
            throw new TestAbortedException("Server declares no writable integer attribute on User or its supported schema extensions")
        }

        String prefix = "int_${tag()}_"
        String u2 = "${prefix}v2"
        String u10 = "${prefix}v10"
        String u20 = "${prefix}v20"

        def buildOverrides = { int val ->
            if (intAttr.isExtension) {
                Map extObj = intAttr.subAttr ? [(intAttr.attrName): [(intAttr.subAttr): val]] : [(intAttr.attrName): val]
                return [schemas: [USER_SCHEMA, intAttr.schemaUrn], (intAttr.schemaUrn): extObj]
            }
            return intAttr.subAttr ? [(intAttr.attrName): [(intAttr.subAttr): val]] : [(intAttr.attrName): val]
        }

        mkUser(u2, buildOverrides(2))
        mkUser(u10, buildOverrides(10))
        mkUser(u20, buildOverrides(20))

        String attrPath = intAttr.subAttr ? "${intAttr.attrName}.${intAttr.subAttr}" : "${intAttr.attrName}"
        String filterAttr = intAttr.isExtension ? "${intAttr.schemaUrn}:${attrPath}" : attrPath
        String scope = "userName sw \"${prefix}\""

        expect: "numeric comparison treats 10 and 20 as greater than 2 (not lexicographically)"
        assertFilterUserNames("${scope} and ${filterAttr} gt 2", [u10, u20], "integer gt 2")
        assertFilterUserNames("${scope} and ${filterAttr} ge 10", [u10, u20], "integer ge 10")
        assertFilterUserNames("${scope} and ${filterAttr} lt 10", [u2], "integer lt 10")
        assertFilterUserNames("${scope} and ${filterAttr} le 10", [u2, u10], "integer le 10")
    }

    // RFC 7644 section 3.4.2.2 (Filtering, Table 3 ne/co/sw/ew/pr), implicit MUST (positive), lines 967-990
    // The attribute and operator values are not identical. The entire operator value must be a substring of the attribute value for a match.
    // The entire operator value must be a substring of the attribute value, starting at the beginning of the attribute value.
    // This criterion is satisfied if the two strings are identical. The entire operator value must be a substring of the attribute value,
    // matching at the end of the attribute value. This criterion is satisfied if the two strings are identical.
    // If the attribute has a non-empty or non-null value, or if it contains a non-empty node for complex attributes, there is a match.
    @SpecRef("RFC7644-3.4.2.2-imp-81b892")
    @RequiresCapability("filter")
    def "RFC7644-3.4.2.2-imp-81b892: Filter operators ne, co, sw, ew, and pr discriminate positive matches and negative non-matches"() {
        given: "three uniquely prefixed users with distinct displayName patterns and selective nickName presence"
        String prefix = "op_${tag()}_"
        String uA = "${prefix}a"
        String uB = "${prefix}b"
        String uC = "${prefix}c"

        mkUser(uA, [displayName: "prefix_mid_suffix", nickName: "hasNick"])
        mkUser(uB, [displayName: "mid_only"])
        mkUser(uC, [displayName: "other_prefix_tail"])
        String scope = "userName sw \"${prefix}\""

        expect: "ne excludes identical values and includes non-identical values"
        assertFilterUserNames("${scope} and displayName ne \"mid_only\"", [uA, uC], "ne excludes uB")
        assertFilterUserNames("${scope} and displayName ne \"prefix_mid_suffix\"", [uB, uC], "ne excludes uA")

        and: "co matches any substring occurrence and excludes non-matching strings"
        assertFilterUserNames("${scope} and displayName co \"mid\"", [uA, uB], "co substring mid")
        assertFilterUserNames("${scope} and displayName co \"prefix_\"", [uA, uC], "co substring prefix_")
        assertFilterUserNames("${scope} and displayName co \"no_such_substring\"", [], "co negative")

        and: "sw matches only at the start (rejecting mid-string prefix_ in uC) and accepts identical strings"
        assertFilterUserNames("${scope} and displayName sw \"prefix_\"", [uA], "sw rejects mid-string")
        assertFilterUserNames("${scope} and displayName sw \"prefix_mid_suffix\"", [uA], "sw identical string")
        assertFilterUserNames("${scope} and displayName sw \"suffix\"", [], "sw rejects suffix-only")

        and: "ew matches only at the end (rejecting prefix-only/mid-only prefix_) and accepts identical strings"
        assertFilterUserNames("${scope} and displayName ew \"_suffix\"", [uA], "ew matches suffix")
        assertFilterUserNames("${scope} and displayName ew \"mid_only\"", [uB], "ew identical string")
        assertFilterUserNames("${scope} and displayName ew \"prefix_\"", [], "ew rejects prefix-only")

        and: "pr matches resources with a non-empty value and excludes resources without the attribute"
        assertFilterUserNames("${scope} and nickName pr", [uA], "pr excludes uB and uC without nickName")
        assertFilterUserNames("${scope} and displayName pr", [uA, uB, uC], "pr matches all users with displayName")
    }

    // RFC 7644 section 3.10 (Attribute Notation), implicit MUST (positive), lines 3660-3662
    // All facets (URN, attribute, and sub-attribute name) of the fully encoded attribute name are case insensitive.
    @SpecRef("RFC7644-3.10-imp-00cc4b")
    @RequiresCapability("filter")
    def "RFC7644-3.10-imp-00cc4b: Schema URN prefixes, attribute names, and sub-attribute names are case insensitive in filters and projections"() {
        given: "a User with known userName and name.givenName"
        String t = tag()
        String un = "caseattr_${t}"
        String gn = "CaseAttr${t}"
        Map created = mkUser(un, [
            displayName: "CaseDisplay ${t}",
            name       : [givenName: gn, familyName: "CaseFamily${t}"]
        ])
        String id = created.id as String

        when: "filtering with uppercase attribute name, uppercase sub-attribute, and mixed-case URN prefix"
        Response rAttr = filterUsers("USERNAME eq \"${un}\"")
        Response rSub = filterUsers("NAME.GIVENNAME eq \"${gn}\"")
        Response rUrn = filterUsers("URN:IETF:PARAMS:SCIM:SCHEMAS:CORE:2.0:USER:name.GIVENNAME eq \"${gn}\"")
        Response rProj = scimRequest().queryParam("attributes", "USERNAME,NAME.GIVENNAME").get("/Users/${id}")

        then: "all three case-varied filter expressions match the user"
        assert rAttr.statusCode() == 200 :
            "RFC 7644 3.10/3.4.2.2: filter 'USERNAME eq' must return 200 but was ${rAttr.statusCode()}: ${rAttr.body().asString().take(300)}"
        assert idsOf(rAttr) == [id] :
            "RFC 7644 3.10: filter 'USERNAME eq \"${un}\"' must match [${id}] but got ${idsOf(rAttr)}"

        assert rSub.statusCode() == 200 :
            "RFC 7644 3.10/3.4.2.2: filter 'NAME.GIVENNAME eq' must return 200 but was ${rSub.statusCode()}: ${rSub.body().asString().take(300)}"
        assert idsOf(rSub) == [id] :
            "RFC 7644 3.10: filter 'NAME.GIVENNAME eq \"${gn}\"' must match [${id}] but got ${idsOf(rSub)}"

        assert rUrn.statusCode() == 200 :
            "RFC 7644 3.10/3.4.2.2: filter with mixed-case URN prefix must return 200 but was ${rUrn.statusCode()}: ${rUrn.body().asString().take(300)}"
        assert idsOf(rUrn) == [id] :
            "RFC 7644 3.10: mixed-case URN filter must match [${id}] but got ${idsOf(rUrn)}"

        and: "attributes projection with uppercase names returns requested attributes and omits unrequested default attributes"
        assert rProj.statusCode() == 200 :
            "RFC 7644 3.10/3.4.2.5: GET /Users/${id}?attributes=USERNAME,NAME.GIVENNAME must return 200 but was ${rProj.statusCode()}: ${rProj.body().asString().take(300)}"
        Map proj = rProj.jsonPath().getMap("")
        assert proj.id == id : "RFC 7644 3.4.2.5: id must always be returned"
        assert proj.userName == un :
            "RFC 7644 3.10: attributes=USERNAME must include userName '${un}' but got ${proj}"
        assert proj.name instanceof Map && proj.name.givenName == gn :
            "RFC 7644 3.10: attributes=NAME.GIVENNAME must include name.givenName '${gn}' but got ${proj.name}"
        assert !proj.name.containsKey("familyName") :
            "RFC 7644 3.10/3.4.2.5: attributes=NAME.GIVENNAME must omit unrequested name.familyName, got ${proj.name}"
        assert !proj.containsKey("displayName") && !proj.containsKey("emails") :
            "RFC 7644 3.10/3.4.2.5: attributes=USERNAME,NAME.GIVENNAME must omit unrequested default attributes, got ${proj.keySet()}"
    }
}
