package de.palsoftware.scim.validator.base

import net.datafaker.Faker

import java.nio.charset.StandardCharsets

/**
 * Pure helper utilities for inspecting cached SCIM /ResourceTypes and /Schemas definitions
 * and synthesizing valid client-writable values for attributes and schema extensions
 * declared with {@code required: true}.
 */
final class ScimSchemaSupport {

    private static final Set<String> SERVER_MANAGED_ATTRS = ["schemas", "id", "meta"] as Set<String>

    private ScimSchemaSupport() {}

    /**
     * Find a schema definition map by URN (exact match first, then case-insensitive).
     */
    static Map<String, Object> findSchema(Map<String, Map<String, Object>> schemasById, String schemaUrn) {
        if (schemasById == null || !hasText(schemaUrn)) {
            return null
        }
        Map<String, Object> exact = schemasById.get(schemaUrn)
        if (exact != null) {
            return exact
        }
        return schemasById.entrySet().find { it.key?.equalsIgnoreCase(schemaUrn) }?.value
    }

    /**
     * Return the list of schema extension URNs declared with {@code required: true}
     * on the given resource type ("User" or "Group").
     */
    static List<String> requiredSchemaExtensions(Map<String, Map<String, Object>> resourceTypesByName, String resourceTypeName) {
        if (resourceTypesByName == null || !hasText(resourceTypeName)) {
            return []
        }
        Map<String, Object> rt = resourceTypesByName.get(resourceTypeName)
        if (rt == null) {
            rt = resourceTypesByName.entrySet().find { it.key?.equalsIgnoreCase(resourceTypeName) }?.value
        }
        if (rt == null || !(rt.get("schemaExtensions") instanceof List)) {
            return []
        }
        List<String> required = []
        (rt.get("schemaExtensions") as List).each { Object entry ->
            if (entry instanceof Map) {
                Map ext = (Map) entry
                String schema = ext.get("schema")?.toString()?.trim()
                if (hasText(schema) && ScimBaseSpec.asBoolean(ext.get("required"), false) && !required.contains(schema)) {
                    required << schema
                }
            }
        }
        return required
    }

    /**
     * Find an attribute (or nested sub-attribute) definition along the given path segments
     * (case-insensitive) inside a schema definition.
     */
    static Map<String, Object> findAttribute(Map<String, Object> schemaDef, String... pathSegments) {
        if (schemaDef == null || pathSegments == null || pathSegments.length == 0) {
            return null
        }
        Object currentAttrs = schemaDef.get("attributes")
        Map<String, Object> matched = null
        for (int i = 0; i < pathSegments.length; i++) {
            String segment = pathSegments[i]
            if (!(currentAttrs instanceof List) || !hasText(segment)) {
                return null
            }
            matched = (currentAttrs as List).find { Object item ->
                item instanceof Map && segment.equalsIgnoreCase(((Map) item).get("name")?.toString())
            } as Map<String, Object>
            if (matched == null) {
                return null
            }
            currentAttrs = matched.get("subAttributes")
        }
        return matched
    }

    /**
     * Return true iff the schema declares the given attribute (or sub-attribute) with {@code required: true}
     * and it is not {@code readOnly}.
     */
    static boolean isAttributeRequired(Map<String, Map<String, Object>> schemasById,
                                       String schemaUrn,
                                       String... pathSegments) {
        Map<String, Object> schemaDef = findSchema(schemasById, schemaUrn)
        Map<String, Object> attr = findAttribute(schemaDef, pathSegments)
        if (attr == null) {
            return false
        }
        return isClientRequired(attr)
    }

    /**
     * Return writable (readWrite), non-required top-level attributes from {@code candidates}
     * according to the schema. When the schema is unavailable, all candidates are returned in order.
     */
    static List<String> findOptionalWritableAttributes(Map<String, Map<String, Object>> schemasById,
                                                       String schemaUrn,
                                                       List<String> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return []
        }
        Map<String, Object> schemaDef = findSchema(schemasById, schemaUrn)
        if (schemaDef == null || !(schemaDef.get("attributes") instanceof List)) {
            return new ArrayList<>(candidates)
        }
        List<String> result = []
        candidates.each { String candidate ->
            Map<String, Object> attr = findAttribute(schemaDef, candidate)
            if (attr != null && isReadWriteOptional(attr)) {
                result << (attr.get("name")?.toString() ?: candidate)
            }
        }
        return result
    }

    /**
     * Return writable (readWrite), non-required sub-attributes of {@code complexAttrName} from {@code candidates}.
     * When the schema (or complex attribute) is unavailable, all candidates are returned in order.
     */
    static List<String> findOptionalWritableSubAttributes(Map<String, Map<String, Object>> schemasById,
                                                          String schemaUrn,
                                                          String complexAttrName,
                                                          List<String> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return []
        }
        Map<String, Object> schemaDef = findSchema(schemasById, schemaUrn)
        Map<String, Object> complexAttr = findAttribute(schemaDef, complexAttrName)
        if (complexAttr == null || !(complexAttr.get("subAttributes") instanceof List)) {
            return new ArrayList<>(candidates)
        }
        List<String> result = []
        candidates.each { String candidate ->
            Map<String, Object> sub = findAttribute(schemaDef, complexAttrName, candidate)
            if (sub != null && isReadWriteOptional(sub)) {
                result << (sub.get("name")?.toString() ?: candidate)
            }
        }
        return result
    }

    /**
     * Enrich a SCIM resource payload (mutating {@code payload} in place, never mutating caller maps
     * passed inside it) with all writable attributes and schema extensions declared {@code required: true}
     * in the cached {@code /Schemas} and {@code /ResourceTypes} definitions.
     *
     * <p>Caller-supplied values already present in {@code payload} (including explicit {@code null} or
     * empty arrays {@code []}) are preserved; for complex objects already present as Maps, missing
     * {@code required: true} sub-attributes are filled into a fresh copy unless {@code fillComplexSubAttributes}
     * is {@code false}.</p>
     */
    static Map<String, Object> applyRequiredSchemaAttributes(Map<String, Object> payload,
                                                             String resourceTypeName,
                                                             String coreSchemaUrn,
                                                             Map<String, Map<String, Object>> schemasById,
                                                             Map<String, Map<String, Object>> resourceTypesByName,
                                                             String uniqueSuffix,
                                                             Faker faker,
                                                             String baseUrl = null,
                                                             boolean includeRequiredExtensions = true,
                                                             boolean fillComplexSubAttributes = true) {
        if (payload == null) {
            return [:]
        }

        String effectiveSuffix = normalizeSuffix(uniqueSuffix)

        // Default schemas to [coreSchemaUrn] only when absent; preserve explicit empty lists or non-list values untouched
        String schemasKey = findKeyIgnoreCase(payload, "schemas")
        List<Object> schemas = null
        boolean modifySchemas = false
        if (schemasKey == null) {
            schemas = []
            if (hasText(coreSchemaUrn)) {
                schemas << coreSchemaUrn
            }
            payload.put("schemas", schemas)
            modifySchemas = true
        } else {
            Object existingSchemas = payload.get(schemasKey)
            if (existingSchemas instanceof List && !((List) existingSchemas).isEmpty()) {
                schemas = new ArrayList<>((List) existingSchemas)
                payload.put(schemasKey, schemas)
                modifySchemas = true
            }
        }

        // Core schema required attributes
        Map<String, Object> coreSchema = findSchema(schemasById, coreSchemaUrn)
        if (coreSchema != null) {
            populateRequiredAttributes(
                payload,
                coreSchema.get("attributes") as List,
                resourceTypeName,
                effectiveSuffix,
                faker,
                baseUrl,
                fillComplexSubAttributes
            )
        }

        // Required schema extensions from /ResourceTypes (skip when caller supplied an explicit empty or non-list schemas)
        List<String> extensionsToCheck = []
        if (modifySchemas) {
            if (includeRequiredExtensions) {
                requiredSchemaExtensions(resourceTypesByName, resourceTypeName).each { String extUrn ->
                    if (!containsIgnoreCase(schemas, extUrn)) {
                        schemas << extUrn
                    }
                    if (!containsIgnoreCase(extensionsToCheck, extUrn)) {
                        extensionsToCheck << extUrn
                    }
                }
            }

            // Also check any extension URNs already listed in payload.schemas
            schemas.each { Object entry ->
                String urn = entry?.toString()
                if (hasText(urn) && !urn.equalsIgnoreCase(coreSchemaUrn) && !containsIgnoreCase(extensionsToCheck, urn)) {
                    extensionsToCheck << urn
                }
            }
        }

        extensionsToCheck.each { String extUrn ->
            Map<String, Object> extSchema = findSchema(schemasById, extUrn)
            if (extSchema == null || !(extSchema.get("attributes") instanceof List)) {
                return
            }
            List extAttrs = extSchema.get("attributes") as List
            boolean hasRequiredAttrs = extAttrs.any { Object a ->
                a instanceof Map && isClientRequired((Map) a) && !isServerManaged(((Map) a).get("name")?.toString())
            }
            String existingKey = findKeyIgnoreCase(payload, extUrn)
            Object existingContainer = existingKey != null ? payload.get(existingKey) : null
            if (existingContainer instanceof Map) {
                Map<String, Object> extCopy = new LinkedHashMap<>((Map) existingContainer)
                populateRequiredAttributes(
                    extCopy,
                    extAttrs,
                    resourceTypeName,
                    effectiveSuffix,
                    faker,
                    baseUrl,
                    fillComplexSubAttributes
                )
                payload.put(existingKey, extCopy)
            } else if (existingKey == null && hasRequiredAttrs) {
                Map<String, Object> extContainer = new LinkedHashMap<>()
                populateRequiredAttributes(
                    extContainer,
                    extAttrs,
                    resourceTypeName,
                    effectiveSuffix,
                    faker,
                    baseUrl,
                    fillComplexSubAttributes
                )
                if (!extContainer.isEmpty()) {
                    payload.put(extUrn, extContainer)
                }
            }
        }

        return payload
    }

    private static void populateRequiredAttributes(Map<String, Object> container,
                                                   List attrs,
                                                   String resourceTypeName,
                                                   String uniqueSuffix,
                                                   Faker faker,
                                                   String baseUrl,
                                                   boolean fillComplexSubAttributes) {
        if (attrs == null) {
            return
        }
        attrs.each { Object item ->
            if (!(item instanceof Map)) {
                return
            }
            Map attr = (Map) item
            String attrName = attr.get("name")?.toString()?.trim()
            if (!hasText(attrName) || isServerManaged(attrName)) {
                return
            }
            if (isReadOnly(attr)) {
                return
            }

            String existingKey = findKeyIgnoreCase(container, attrName)
            if (existingKey != null) {
                if (fillComplexSubAttributes && effectiveType(attr) == "complex" && attr.get("subAttributes") instanceof List) {
                    Object existingVal = container.get(existingKey)
                    if (!isMultiValued(attr) && existingVal instanceof Map) {
                        Map<String, Object> subCopy = new LinkedHashMap<>((Map) existingVal)
                        populateRequiredSubAttributes(subCopy, attr, resourceTypeName, uniqueSuffix, faker, baseUrl)
                        container.put(existingKey, subCopy)
                    } else if (isMultiValued(attr) && existingVal instanceof List && !((List) existingVal).isEmpty()) {
                        List updatedList = []
                        ((List) existingVal).each { Object elem ->
                            if (elem instanceof Map) {
                                Map<String, Object> elemCopy = new LinkedHashMap<>((Map) elem)
                                populateRequiredSubAttributes(elemCopy, attr, resourceTypeName, uniqueSuffix, faker, baseUrl)
                                updatedList << elemCopy
                            } else {
                                updatedList << elem
                            }
                        }
                        container.put(existingKey, updatedList)
                    }
                }
                return
            }

            if (!ScimBaseSpec.asBoolean(attr.get("required"), false)) {
                return
            }

            Object synthesized = synthesizeAttributeValue(attr, null, resourceTypeName, uniqueSuffix, faker, baseUrl)
            if (synthesized != null) {
                container.put(attrName, synthesized)
            }
        }
    }

    private static void populateRequiredSubAttributes(Map<String, Object> subContainer,
                                                      Map parentAttr,
                                                      String resourceTypeName,
                                                      String uniqueSuffix,
                                                      Faker faker,
                                                      String baseUrl) {
        String parentName = parentAttr.get("name")?.toString()?.trim()
        List subAttrs = parentAttr.get("subAttributes") as List
        if (subAttrs == null) {
            return
        }
        subAttrs.each { Object item ->
            if (!(item instanceof Map)) {
                return
            }
            Map sub = (Map) item
            String subName = sub.get("name")?.toString()?.trim()
            if (!hasText(subName) || isReadOnly(sub)) {
                return
            }
            if (!ScimBaseSpec.asBoolean(sub.get("required"), false)) {
                return
            }
            if (findKeyIgnoreCase(subContainer, subName) != null) {
                return
            }
            // In SCIM reference-bearing complex objects (e.g. EnterpriseUser.manager, Group.members),
            // 'value' and '$ref' identify the same resource; never synthesize an unrelated counterpart.
            boolean hasValue = findKeyIgnoreCase(subContainer, "value") != null
            boolean hasRef = findKeyIgnoreCase(subContainer, '$ref') != null
            if (('$ref'.equalsIgnoreCase(subName) && hasValue) || ("value".equalsIgnoreCase(subName) && hasRef)) {
                return
            }
            Object synthesized = synthesizeAttributeValue(sub, parentName, resourceTypeName, uniqueSuffix, faker, baseUrl)
            if (synthesized != null) {
                subContainer.put(subName, synthesized)
            }
        }
    }

    /**
     * Synthesize a schema-valid value for a single SCIM attribute (or sub-attribute) definition.
     */
    static Object synthesizeAttributeValue(Map attr,
                                           String parentName,
                                           String resourceTypeName,
                                           String uniqueSuffix,
                                           Faker faker,
                                           String baseUrl = null) {
        if (attr == null) {
            return null
        }
        String effectiveSuffix = normalizeSuffix(uniqueSuffix)
        Object singleValue = synthesizeSingleValue(attr, parentName, resourceTypeName, effectiveSuffix, faker, baseUrl)
        if (singleValue == null) {
            return null
        }
        if (isMultiValued(attr)) {
            return [singleValue]
        }
        return singleValue
    }

    private static Object synthesizeSingleValue(Map attr,
                                                String parentName,
                                                String resourceTypeName,
                                                String effectiveSuffix,
                                                Faker faker,
                                                String baseUrl) {
        String type = effectiveType(attr)
        String attrName = attr.get("name")?.toString()?.trim() ?: "attr"
        String lowerName = attrName.toLowerCase(Locale.ROOT)
        String lowerParent = parentName?.toLowerCase(Locale.ROOT) ?: ""

        if (type == "complex") {
            return synthesizeComplexObject(attr, resourceTypeName, effectiveSuffix, faker, baseUrl)
        }

        // Honor canonicalValues when declared
        Object canonical = attr.get("canonicalValues")
        if (canonical instanceof List && !((List) canonical).isEmpty()) {
            Object first = ((List) canonical).find { it != null && !it.toString().isBlank() }
            if (first != null && type == "string") {
                return first.toString()
            }
        }

        switch (type) {
            case "boolean":
                return Boolean.TRUE
            case "integer":
                return isUnique(attr) ? (Integer.remainderUnsigned(effectiveSuffix.hashCode(), 100_000) + 1) : 42
            case "decimal":
                return isUnique(attr) ? Double.valueOf("${Integer.remainderUnsigned(effectiveSuffix.hashCode(), 1000)}.5") : 1.5d
            case "datetime":
                return "2026-01-15T12:00:00Z"
            case "binary":
                return Base64.encoder.encodeToString("scim-bin-${effectiveSuffix}".getBytes(StandardCharsets.UTF_8))
            case "reference":
                return synthesizeReferenceValue(attr, effectiveSuffix, baseUrl)
            default:
                return synthesizeStringValue(attr, attrName, lowerName, lowerParent, resourceTypeName, effectiveSuffix, faker)
        }
    }

    private static Map<String, Object> synthesizeComplexObject(Map attr,
                                                               String resourceTypeName,
                                                               String uniqueSuffix,
                                                               Faker faker,
                                                               String baseUrl) {
        Map<String, Object> obj = new LinkedHashMap<>()
        List subAttrs = attr.get("subAttributes") instanceof List ? (attr.get("subAttributes") as List) : []
        String attrName = attr.get("name")?.toString()?.trim() ?: ""
        String lowerName = attrName.toLowerCase(Locale.ROOT)

        // 1. Populate all writable required sub-attributes
        populateRequiredSubAttributes(obj, attr, resourceTypeName, uniqueSuffix, faker, baseUrl)
        if (!obj.isEmpty()) {
            return obj
        }

        // 2. If the complex attribute itself is required but none of its subAttributes are marked required,
        //    populate sensible defaults for well-known SCIM complex attributes.
        List<Map> writableSubs = subAttrs.findAll { Object s ->
            s instanceof Map && !isReadOnly((Map) s) && effectiveType((Map) s) != "complex"
        } as List<Map>

        if (lowerName == "name") {
            addSubIfWritable(obj, writableSubs, "givenName", attrName, resourceTypeName, uniqueSuffix, faker, baseUrl)
            addSubIfWritable(obj, writableSubs, "familyName", attrName, resourceTypeName, uniqueSuffix, faker, baseUrl)
            if (obj.isEmpty()) {
                addSubIfWritable(obj, writableSubs, "formatted", attrName, resourceTypeName, uniqueSuffix, faker, baseUrl)
            }
        } else if (lowerName in ["emails", "phonenumbers", "ims", "photos", "entitlements", "roles", "x509certificates"]) {
            addSubIfWritable(obj, writableSubs, "value", attrName, resourceTypeName, uniqueSuffix, faker, baseUrl)
            addSubIfWritable(obj, writableSubs, "type", attrName, resourceTypeName, uniqueSuffix, faker, baseUrl)
            if (lowerName == "emails") {
                addSubIfWritable(obj, writableSubs, "primary", attrName, resourceTypeName, uniqueSuffix, faker, baseUrl)
            }
        } else if (lowerName == "addresses") {
            addSubIfWritable(obj, writableSubs, "streetAddress", attrName, resourceTypeName, uniqueSuffix, faker, baseUrl)
            addSubIfWritable(obj, writableSubs, "locality", attrName, resourceTypeName, uniqueSuffix, faker, baseUrl)
            addSubIfWritable(obj, writableSubs, "region", attrName, resourceTypeName, uniqueSuffix, faker, baseUrl)
            addSubIfWritable(obj, writableSubs, "postalCode", attrName, resourceTypeName, uniqueSuffix, faker, baseUrl)
            addSubIfWritable(obj, writableSubs, "country", attrName, resourceTypeName, uniqueSuffix, faker, baseUrl)
        }

        // 3. Generic fallback: prefer "value" sub-attribute, else first writable sub-attribute
        if (obj.isEmpty() && !writableSubs.isEmpty()) {
            Map valueSub = writableSubs.find { "value".equalsIgnoreCase(it.get("name")?.toString()) }
            Map chosen = valueSub ?: writableSubs.first()
            String chosenName = chosen.get("name")?.toString()?.trim()
            if (hasText(chosenName)) {
                Object val = synthesizeAttributeValue(chosen, attrName, resourceTypeName, uniqueSuffix, faker, baseUrl)
                if (val != null) {
                    obj.put(chosenName, val)
                }
            }
        }

        return obj.isEmpty() ? null : obj
    }

    private static void addSubIfWritable(Map<String, Object> obj,
                                         List<Map> writableSubs,
                                         String targetName,
                                         String parentName,
                                         String resourceTypeName,
                                         String uniqueSuffix,
                                         Faker faker,
                                         String baseUrl) {
        Map sub = writableSubs.find { targetName.equalsIgnoreCase(it.get("name")?.toString()) }
        if (sub == null) {
            return
        }
        String actualName = sub.get("name")?.toString()?.trim()
        if (hasText(actualName) && !obj.containsKey(actualName)) {
            Object val = synthesizeAttributeValue(sub, parentName, resourceTypeName, uniqueSuffix, faker, baseUrl)
            if (val != null) {
                obj.put(actualName, val)
            }
        }
    }

    private static String synthesizeReferenceValue(Map attr, String uniqueSuffix, String baseUrl) {
        List<String> refTypes = (attr.get("referenceTypes") instanceof List)
            ? (attr.get("referenceTypes") as List).collect { it?.toString()?.toLowerCase(Locale.ROOT) }.findAll { it }
            : []
        if (refTypes.contains("uri")) {
            return "urn:example:scim:ref:${uniqueSuffix}".toString()
        }
        if (hasText(baseUrl)) {
            String trimmedBase = baseUrl.replaceAll('/+$', '')
            if (refTypes.contains("user")) {
                return "${trimmedBase}/Users/${UUID.randomUUID()}".toString()
            }
            if (refTypes.contains("group")) {
                return "${trimmedBase}/Groups/${UUID.randomUUID()}".toString()
            }
        }
        return "https://example.com/scim/ref/${uniqueSuffix}".toString()
    }

    private static String synthesizeStringValue(Map attr,
                                                String attrName,
                                                String lowerName,
                                                String lowerParent,
                                                String resourceTypeName,
                                                String uniqueSuffix,
                                                Faker faker) {
        Faker effectiveFaker = faker ?: new Faker()
        String value
        if (lowerParent == "emails" && lowerName == "value") {
            value = "user_${uniqueSuffix}@test.com"
        } else if (lowerParent == "phonenumbers" && lowerName == "value") {
            value = "+1-555-555-0100"
        } else if (lowerParent == "ims" && lowerName == "value") {
            value = "im_${uniqueSuffix}"
        } else if (lowerName == "type" && lowerParent in ["emails", "phonenumbers", "addresses"]) {
            value = "work"
        } else if (lowerName == "type" && lowerParent == "photos") {
            value = "photo"
        } else {
            switch (lowerName) {
                case "username":
                    value = "testuser_${uniqueSuffix}_${effectiveFaker.name().username()}@test.com"
                    break
                case "givenname":
                    value = effectiveFaker.name().firstName()
                    break
                case "familyname":
                    value = effectiveFaker.name().lastName()
                    break
                case "middlename":
                    value = "Marie"
                    break
                case "formatted":
                    value = (lowerParent == "addresses")
                        ? "100 Universal City Plaza, Hollywood, CA 91608 USA"
                        : "${effectiveFaker.name().firstName()} ${effectiveFaker.name().lastName()}"
                    break
                case "honorificprefix":
                    value = "Ms."
                    break
                case "honorificsuffix":
                    value = "Jr."
                    break
                case "displayname":
                    value = "Group".equalsIgnoreCase(resourceTypeName)
                        ? "testgroup_${uniqueSuffix}"
                        : effectiveFaker.name().fullName()
                    break
                case "nickname":
                    value = "nick_${uniqueSuffix}"
                    break
                case "title":
                    value = "Engineer"
                    break
                case "usertype":
                    value = "Employee"
                    break
                case "preferredlanguage":
                case "locale":
                    value = "en-US"
                    break
                case "timezone":
                    value = "America/Los_Angeles"
                    break
                case "password":
                    value = "ScimTest!${uniqueSuffix}1A"
                    break
                case "externalid":
                    value = "ext_${uniqueSuffix}"
                    break
                case "streetaddress":
                    value = "100 Universal City Plaza"
                    break
                case "locality":
                    value = "San Francisco"
                    break
                case "region":
                    value = "CA"
                    break
                case "postalcode":
                    value = "94105"
                    break
                case "country":
                    value = "US"
                    break
                case "employeenumber":
                    value = effectiveFaker.number().digits(6)
                    break
                case "costcenter":
                    value = "CC-${uniqueSuffix}"
                    break
                case "organization":
                    value = "ExampleOrg"
                    break
                case "division":
                    value = "Engineering"
                    break
                case "department":
                    value = "Platform"
                    break
                default:
                    if (lowerName.contains("email") || lowerName.contains("mail")) {
                        value = "user_${uniqueSuffix}@test.com"
                    } else if (lowerName.contains("phone")) {
                        value = "+1-555-555-0100"
                    } else {
                        value = "val_${attrName}_${uniqueSuffix}"
                    }
                    break
            }
        }

        if (isUnique(attr) && !value.contains(uniqueSuffix)) {
            value = "${value}_${uniqueSuffix}"
        }
        return value.toString()
    }

    private static boolean isClientRequired(Map attr) {
        return ScimBaseSpec.asBoolean(attr.get("required"), false) && !isReadOnly(attr)
    }

    private static boolean isReadWriteOptional(Map attr) {
        String mut = (ScimBaseSpec.effectiveAttrMutability(attr) ?: "readWrite").trim().toLowerCase(Locale.ROOT)
        return mut == "readwrite" && !ScimBaseSpec.asBoolean(attr.get("required"), false)
    }

    private static boolean isReadOnly(Map attr) {
        return "readonly".equalsIgnoreCase((ScimBaseSpec.effectiveAttrMutability(attr) ?: "readWrite").trim())
    }

    private static String effectiveType(Map attr) {
        return (ScimBaseSpec.effectiveAttrType(attr) ?: "string").trim().toLowerCase(Locale.ROOT)
    }

    private static boolean isMultiValued(Map attr) {
        return ScimBaseSpec.asBoolean(attr.get("multiValued"), false)
    }

    private static boolean isUnique(Map attr) {
        String uniq = attr.get("uniqueness")?.toString()?.trim()?.toLowerCase(Locale.ROOT)
        return uniq == "server" || uniq == "global"
    }

    private static boolean isServerManaged(String attrName) {
        return attrName != null && SERVER_MANAGED_ATTRS.contains(attrName.toLowerCase(Locale.ROOT))
    }

    private static String normalizeSuffix(String uniqueSuffix) {
        return hasText(uniqueSuffix) ? uniqueSuffix : UUID.randomUUID().toString().substring(0, 8)
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank()
    }

    private static String findKeyIgnoreCase(Map<String, Object> map, String targetKey) {
        if (map == null || targetKey == null) {
            return null
        }
        if (map.containsKey(targetKey)) {
            return targetKey
        }
        return map.keySet().find { it != null && it.equalsIgnoreCase(targetKey) }
    }

    private static boolean containsIgnoreCase(List<?> list, String target) {
        return list != null && target != null && list.any { it != null && it.toString().equalsIgnoreCase(target) }
    }
}
