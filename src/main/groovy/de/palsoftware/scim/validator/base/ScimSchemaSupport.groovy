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
        return collectSchemaExtensions(resourceTypesByName, resourceTypeName, true)
    }

    /**
     * Return all schema extension URNs (both {@code required: true} and {@code required: false})
     * declared on the given resource type ("User" or "Group").
     */
    static List<String> allSchemaExtensions(Map<String, Map<String, Object>> resourceTypesByName, String resourceTypeName) {
        return collectSchemaExtensions(resourceTypesByName, resourceTypeName, false)
    }

    private static List<String> collectSchemaExtensions(Map<String, Map<String, Object>> resourceTypesByName,
                                                        String resourceTypeName,
                                                        boolean requiredOnly) {
        if (resourceTypesByName == null || !hasText(resourceTypeName)) {
            return []
        }
        Map<String, Object> rt = resourceTypesByName.get(resourceTypeName)
        if (rt == null) {
            rt = resourceTypesByName.entrySet().find { it.key?.equalsIgnoreCase(resourceTypeName) }?.value
        }
        Object rawExts = rt != null ? getIgnoreCase(rt, "schemaExtensions") : null
        if (!(rawExts instanceof List)) {
            return []
        }
        List<String> extensions = []
        (rawExts as List).each { Object entry ->
            if (entry instanceof Map) {
                Map ext = (Map) entry
                String schema = getIgnoreCase(ext, "schema")?.toString()?.trim()
                boolean include = !requiredOnly || ScimBaseSpec.asBoolean(getIgnoreCase(ext, "required"), false)
                if (hasText(schema) && include && !containsIgnoreCase(extensions, schema)) {
                    extensions << schema
                }
            }
        }
        return extensions
    }

    /**
     * Find an attribute (or nested sub-attribute) definition along the given path segments
     * (case-insensitive) inside a schema definition.
     */
    static Map<String, Object> findAttribute(Map<String, Object> schemaDef, String... pathSegments) {
        if (schemaDef == null || pathSegments == null || pathSegments.length == 0) {
            return null
        }
        Object currentAttrs = getIgnoreCase(schemaDef, "attributes")
        Map<String, Object> matched = null
        for (int i = 0; i < pathSegments.length; i++) {
            String segment = pathSegments[i]
            if (!(currentAttrs instanceof List) || !hasText(segment)) {
                return null
            }
            matched = (currentAttrs as List).find { Object item ->
                item instanceof Map && segment.equalsIgnoreCase(getIgnoreCase((Map) item, "name")?.toString()?.trim())
            } as Map<String, Object>
            if (matched == null) {
                return null
            }
            currentAttrs = getIgnoreCase(matched, "subAttributes")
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
        if (schemaDef == null || !(getIgnoreCase(schemaDef, "attributes") instanceof List)) {
            return new ArrayList<>(candidates)
        }
        List<String> result = []
        candidates.each { String candidate ->
            Map<String, Object> attr = findAttribute(schemaDef, candidate)
            if (attr != null && isReadWriteOptional(attr)) {
                result << (getIgnoreCase(attr, "name")?.toString()?.trim() ?: candidate)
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
        if (complexAttr == null || !(getIgnoreCase(complexAttr, "subAttributes") instanceof List)) {
            return new ArrayList<>(candidates)
        }
        List<String> result = []
        candidates.each { String candidate ->
            Map<String, Object> sub = findAttribute(schemaDef, complexAttrName, candidate)
            if (sub != null && isReadWriteOptional(sub)) {
                result << (getIgnoreCase(sub, "name")?.toString()?.trim() ?: candidate)
            }
        }
        return result
    }

    /**
     * Return writable ({@code readWrite} or {@code immutable}), default-returned (not {@code never} or {@code request}),
     * single-valued string sub-attributes of {@code complexAttrName} from {@code candidates}.
     * When the schema (or complex attribute) is unavailable, all candidates are returned in order.
     */
    static List<String> findWritableSubAttributes(Map<String, Map<String, Object>> schemasById,
                                                  String schemaUrn,
                                                  String complexAttrName,
                                                  List<String> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return []
        }
        Map<String, Object> schemaDef = findSchema(schemasById, schemaUrn)
        Map<String, Object> complexAttr = findAttribute(schemaDef, complexAttrName)
        if (complexAttr == null || !(getIgnoreCase(complexAttr, "subAttributes") instanceof List)) {
            return new ArrayList<>(candidates)
        }
        List<String> result = []
        candidates.each { String candidate ->
            Map<String, Object> sub = findAttribute(schemaDef, complexAttrName, candidate)
            if (sub != null
                && effectiveMutability(sub) in ["readwrite", "immutable"]
                && !(effectiveReturned(sub) in ["never", "request"])
                && effectiveType(sub) == "string"
                && !isMultiValued(sub)) {
                result << (getIgnoreCase(sub, "name")?.toString()?.trim() ?: candidate)
            }
        }
        return result
    }

    /**
     * Return true iff the core schema, any declared schema extension (required or optional) for
     * {@code resourceTypeName}, or any URN in {@code extraSchemaUrns} declares a non-server-managed
     * top-level or complex sub-attribute with {@code mutability: "immutable"} (case-insensitive, trimmed).
     */
    static boolean hasWritableImmutableAttributes(String resourceTypeName,
                                                  String coreSchemaUrn,
                                                  Map<String, Map<String, Object>> schemasById,
                                                  Map<String, Map<String, Object>> resourceTypesByName,
                                                  Collection<String> extraSchemaUrns = []) {
        List<String> urnsToCheck = []
        if (hasText(coreSchemaUrn)) {
            urnsToCheck << coreSchemaUrn
        }
        allSchemaExtensions(resourceTypesByName, resourceTypeName).each { String extUrn ->
            if (!containsIgnoreCase(urnsToCheck, extUrn)) {
                urnsToCheck << extUrn
            }
        }
        if (extraSchemaUrns != null) {
            extraSchemaUrns.each { String extra ->
                if (hasText(extra) && !containsIgnoreCase(urnsToCheck, extra)) {
                    urnsToCheck << extra
                }
            }
        }
        return urnsToCheck.any { String urn ->
            Map<String, Object> schemaDef = findSchema(schemasById, urn)
            Object rawAttrs = schemaDef != null ? getIgnoreCase(schemaDef, "attributes") : null
            return rawAttrs instanceof List && containsImmutableAttribute(rawAttrs as List)
        }
    }

    private static boolean containsImmutableAttribute(List attrs) {
        return attrs.any { Object item ->
            if (!(item instanceof Map)) {
                return false
            }
            Map attr = (Map) item
            String attrName = getIgnoreCase(attr, "name")?.toString()?.trim()
            if (!hasText(attrName) || isServerManaged(attrName) || isReadOnly(attr)) {
                return false
            }
            if (isImmutable(attr)) {
                return true
            }
            if (effectiveType(attr) == "complex") {
                Object rawSubs = getIgnoreCase(attr, "subAttributes")
                if (rawSubs instanceof List) {
                    return (rawSubs as List).any { Object sub ->
                        sub instanceof Map && isImmutable((Map) sub)
                    }
                }
            }
            return false
        }
    }

    /**
     * Copy existing values of {@code immutable} top-level attributes, {@code immutable} complex
     * sub-attributes, and {@code immutable} extension attributes/sub-attributes from
     * {@code existingResource} into {@code targetPayload} (deep-copying Map/List values so
     * {@code existingResource} is never mutated), unless the caller explicitly provided that
     * attribute or sub-attribute in {@code callerOverrides}.
     */
    static void preserveImmutableValues(Map<String, Object> targetPayload,
                                        Map<String, Object> existingResource,
                                        String resourceTypeName,
                                        String coreSchemaUrn,
                                        Map<String, Map<String, Object>> schemasById,
                                        Map<String, Map<String, Object>> resourceTypesByName,
                                        Map<?, ?> callerOverrides = [:]) {
        if (targetPayload == null || existingResource == null || existingResource.isEmpty()) {
            return
        }
        Map<?, ?> overrides = callerOverrides ?: [:]

        Map<String, Object> coreSchema = findSchema(schemasById, coreSchemaUrn)
        Object coreAttrs = coreSchema != null ? getIgnoreCase(coreSchema, "attributes") : null
        if (coreAttrs instanceof List) {
            copyImmutableAttributes(targetPayload, existingResource, coreAttrs as List, overrides)
        }

        String schemasKey = findKeyIgnoreCase(targetPayload, "schemas")
        Object targetSchemas = schemasKey != null ? targetPayload.get(schemasKey) : null
        boolean preserveNegativeSchemas = schemasKey != null && (!(targetSchemas instanceof List) || ((List) targetSchemas).isEmpty())

        List<String> extUrns = []
        requiredSchemaExtensions(resourceTypesByName, resourceTypeName).each { String urn ->
            if (!containsIgnoreCase(extUrns, urn)) {
                extUrns << urn
            }
        }
        if (targetSchemas instanceof List) {
            (targetSchemas as List).each { Object entry ->
                String urn = entry?.toString()
                if (hasText(urn) && !urn.equalsIgnoreCase(coreSchemaUrn) && !containsIgnoreCase(extUrns, urn)) {
                    extUrns << urn
                }
            }
        }
        Object existingSchemas = getIgnoreCase(existingResource, "schemas")
        if (!preserveNegativeSchemas && existingSchemas instanceof List) {
            (existingSchemas as List).each { Object entry ->
                String urn = entry?.toString()
                if (hasText(urn) && !urn.equalsIgnoreCase(coreSchemaUrn) && !containsIgnoreCase(extUrns, urn)) {
                    extUrns << urn
                }
            }
        }

        extUrns.each { String extUrn ->
            Map<String, Object> extSchema = findSchema(schemasById, extUrn)
            Object extAttrs = extSchema != null ? getIgnoreCase(extSchema, "attributes") : null
            if (!(extAttrs instanceof List)) {
                return
            }
            String existingExtKey = findKeyIgnoreCase(existingResource, extUrn)
            Object existingExtObj = existingExtKey != null ? existingResource.get(existingExtKey) : null
            if (!(existingExtObj instanceof Map)) {
                return
            }
            String overrideExtKey = findKeyIgnoreCase(overrides, extUrn)
            Object overrideExtObj = overrideExtKey != null ? overrides.get(overrideExtKey) : null
            if (overrideExtKey != null && !(overrideExtObj instanceof Map)) {
                return
            }
            Map<?, ?> extOverrides = (overrideExtObj instanceof Map) ? (Map<?, ?>) overrideExtObj : [:]
            String targetExtKey = findKeyIgnoreCase(targetPayload, extUrn)
            Object targetExtObj = targetExtKey != null ? targetPayload.get(targetExtKey) : null
            Map<String, Object> targetExtMap = (targetExtObj instanceof Map)
                ? new LinkedHashMap<>((Map) targetExtObj)
                : new LinkedHashMap<>()
            boolean changed = copyImmutableAttributes(targetExtMap, (Map<?, ?>) existingExtObj, extAttrs as List, extOverrides)
            if (changed) {
                targetPayload.put(targetExtKey ?: extUrn, targetExtMap)
                if (!preserveNegativeSchemas) {
                    if (schemasKey == null) {
                        List<Object> initializedSchemas = hasText(coreSchemaUrn) ? [coreSchemaUrn, extUrn] : [extUrn]
                        targetPayload.put("schemas", initializedSchemas)
                        schemasKey = "schemas"
                        targetSchemas = initializedSchemas
                    } else if (targetSchemas instanceof List && !containsIgnoreCase(targetSchemas as List, extUrn)) {
                        List<Object> mutableSchemas = new ArrayList<>(targetSchemas as List)
                        mutableSchemas << extUrn
                        targetPayload.put(schemasKey, mutableSchemas)
                        targetSchemas = mutableSchemas
                    }
                }
            }
        }
    }

    private static boolean copyImmutableAttributes(Map<String, Object> target,
                                                   Map<?, ?> existing,
                                                   List attrs,
                                                   Map<?, ?> callerOverrides) {
        boolean anyChanged = false
        attrs.each { Object item ->
            if (!(item instanceof Map)) {
                return
            }
            Map attr = (Map) item
            String attrName = getIgnoreCase(attr, "name")?.toString()?.trim()
            if (!hasText(attrName) || isServerManaged(attrName) || isReadOnly(attr)) {
                return
            }
            String existingKey = findKeyIgnoreCase(existing, attrName)
            if (existingKey == null) {
                return
            }
            Object existingVal = existing.get(existingKey)
            if (existingVal == null) {
                return
            }
            String overrideKey = findKeyIgnoreCase(callerOverrides, attrName)
            String targetKey = findKeyIgnoreCase(target, attrName) ?: attrName

            if (isImmutable(attr)) {
                if (overrideKey != null) {
                    return
                }
                target.put(targetKey, deepCopyValue(existingVal))
                anyChanged = true
                return
            }

            if (effectiveType(attr) == "complex") {
                Object rawSubs = getIgnoreCase(attr, "subAttributes")
                if (!(rawSubs instanceof List)) {
                    return
                }
                List subAttrs = rawSubs as List
                boolean hasImmutableSub = subAttrs.any { it instanceof Map && isImmutable((Map) it) }
                if (!hasImmutableSub) {
                    return
                }

                if (!isMultiValued(attr) && existingVal instanceof Map) {
                    Map<?, ?> subOverrides = [:]
                    if (overrideKey != null) {
                        Object overrideVal = callerOverrides.get(overrideKey)
                        if (!(overrideVal instanceof Map)) {
                            return
                        }
                        subOverrides = (Map<?, ?>) overrideVal
                    }
                    Object existingTargetVal = target.get(targetKey)
                    Map<String, Object> subCopy = (existingTargetVal instanceof Map)
                        ? new LinkedHashMap<>((Map) existingTargetVal)
                        : new LinkedHashMap<>()
                    boolean subChanged = false
                    subAttrs.each { Object subItem ->
                        if (!(subItem instanceof Map)) {
                            return
                        }
                        Map sub = (Map) subItem
                        if (!isImmutable(sub)) {
                            return
                        }
                        String subName = getIgnoreCase(sub, "name")?.toString()?.trim()
                        if (!hasText(subName) || findKeyIgnoreCase(subOverrides, subName) != null) {
                            return
                        }
                        String existingSubKey = findKeyIgnoreCase((Map<?, ?>) existingVal, subName)
                        if (existingSubKey == null) {
                            return
                        }
                        Object existingSubVal = ((Map<?, ?>) existingVal).get(existingSubKey)
                        if (existingSubVal != null) {
                            subCopy.put(findKeyIgnoreCase(subCopy, subName) ?: subName, deepCopyValue(existingSubVal))
                            subChanged = true
                        }
                    }
                    if (subChanged) {
                        target.put(targetKey, subCopy)
                        anyChanged = true
                    }
                } else if (isMultiValued(attr) && existingVal instanceof List && !((List) existingVal).isEmpty()) {
                    Object targetListObj = target.get(targetKey)
                    if (overrideKey == null && findKeyIgnoreCase(target, attrName) == null) {
                        if (isClientRequired(attr)) {
                            target.put(targetKey, deepCopyValue(existingVal))
                            anyChanged = true
                        }
                    } else if (targetListObj instanceof List && !((List) targetListObj).isEmpty()) {
                        List existingList = (List) existingVal
                        List targetList = (List) targetListObj
                        List overrideList = (overrideKey != null && callerOverrides.get(overrideKey) instanceof List)
                            ? (List) callerOverrides.get(overrideKey)
                            : null
                        List updatedList = []
                        boolean listChanged = false
                        targetList.eachWithIndex { Object elem, int idx ->
                            if (!(elem instanceof Map)) {
                                updatedList << deepCopyValue(elem)
                                return
                            }
                            Map<?, ?> targetElem = (Map<?, ?>) elem
                            Map<String, Object> elemCopy = new LinkedHashMap<>((Map<String, Object>) deepCopyValue(targetElem))
                            Map<?, ?> matchedExisting = findMatchingExistingElement(existingList, targetElem)
                            if (matchedExisting != null) {
                                Map<?, ?> elemOverrides = (overrideList != null && idx < overrideList.size() && overrideList[idx] instanceof Map)
                                    ? (Map<?, ?>) overrideList[idx]
                                    : [:]
                                subAttrs.each { Object subItem ->
                                    if (!(subItem instanceof Map)) {
                                        return
                                    }
                                    Map sub = (Map) subItem
                                    if (!isImmutable(sub)) {
                                        return
                                    }
                                    String subName = getIgnoreCase(sub, "name")?.toString()?.trim()
                                    if (!hasText(subName)
                                        || findKeyIgnoreCase(elemCopy, subName) != null
                                        || findKeyIgnoreCase(elemOverrides, subName) != null) {
                                        return
                                    }
                                    String existingSubKey = findKeyIgnoreCase(matchedExisting, subName)
                                    if (existingSubKey != null) {
                                        Object existingSubVal = matchedExisting.get(existingSubKey)
                                        if (existingSubVal != null) {
                                            elemCopy.put(subName, deepCopyValue(existingSubVal))
                                            listChanged = true
                                        }
                                    }
                                }
                            }
                            updatedList << elemCopy
                        }
                        if (listChanged) {
                            target.put(targetKey, updatedList)
                            anyChanged = true
                        }
                    }
                }
            }
        }
        return anyChanged
    }

    private static Map<?, ?> findMatchingExistingElement(List existingList, Map<?, ?> targetElem) {
        String targetVal = getIgnoreCase(targetElem, "value")?.toString()?.trim()
        if (hasText(targetVal)) {
            return existingList.find { Object candidate ->
                candidate instanceof Map && targetVal.equalsIgnoreCase(getIgnoreCase((Map<?, ?>) candidate, "value")?.toString()?.trim())
            } as Map<?, ?>
        }
        String targetRef = getIgnoreCase(targetElem, '$ref')?.toString()?.trim()
        if (hasText(targetRef)) {
            return existingList.find { Object candidate ->
                candidate instanceof Map && targetRef.equalsIgnoreCase(getIgnoreCase((Map<?, ?>) candidate, '$ref')?.toString()?.trim())
            } as Map<?, ?>
        }
        return null
    }

    private static Object deepCopyValue(Object value) {
        if (value instanceof Map) {
            Map<Object, Object> copy = new LinkedHashMap<>()
            ((Map<?, ?>) value).each { k, v ->
                copy.put(k, deepCopyValue(v))
            }
            return copy
        }
        if (value instanceof List) {
            return ((List<?>) value).collect { deepCopyValue(it) }
        }
        return value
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
            Object coreAttrs = getIgnoreCase(coreSchema, "attributes")
            if (coreAttrs instanceof List) {
                populateRequiredAttributes(
                    payload,
                    coreAttrs as List,
                    resourceTypeName,
                    effectiveSuffix,
                    faker,
                    baseUrl,
                    fillComplexSubAttributes
                )
            }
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
            Object rawExtAttrs = extSchema != null ? getIgnoreCase(extSchema, "attributes") : null
            if (!(rawExtAttrs instanceof List)) {
                return
            }
            List extAttrs = rawExtAttrs as List
            boolean hasRequiredAttrs = extAttrs.any { Object a ->
                a instanceof Map && isClientRequired((Map) a) && !isServerManaged(getIgnoreCase((Map) a, "name")?.toString())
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
            String attrName = getIgnoreCase(attr, "name")?.toString()?.trim()
            if (!hasText(attrName) || isServerManaged(attrName)) {
                return
            }
            if (isReadOnly(attr)) {
                return
            }

            String existingKey = findKeyIgnoreCase(container, attrName)
            if (existingKey != null) {
                if (fillComplexSubAttributes && effectiveType(attr) == "complex" && getIgnoreCase(attr, "subAttributes") instanceof List) {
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

            if (!ScimBaseSpec.asBoolean(getIgnoreCase(attr, "required"), false)) {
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
        String parentName = getIgnoreCase(parentAttr, "name")?.toString()?.trim()
        Object rawSubAttrs = getIgnoreCase(parentAttr, "subAttributes")
        if (!(rawSubAttrs instanceof List)) {
            return
        }
        List subAttrs = rawSubAttrs as List

        // 1. Populate all non-value, non-$ref required sub-attributes first so hints such as 'type'
        //    (including canonicalValues defaults) are already present before deriving '$ref'.
        subAttrs.each { Object item ->
            if (!(item instanceof Map)) {
                return
            }
            Map sub = (Map) item
            String subName = getIgnoreCase(sub, "name")?.toString()?.trim()
            if (!hasText(subName) || isReadOnly(sub)) {
                return
            }
            if ("value".equalsIgnoreCase(subName) || '$ref'.equalsIgnoreCase(subName)) {
                return
            }
            if (!ScimBaseSpec.asBoolean(getIgnoreCase(sub, "required"), false)) {
                return
            }
            if (findKeyIgnoreCase(subContainer, subName) != null) {
                return
            }
            Object synthesized = synthesizeAttributeValue(sub, parentName, resourceTypeName, uniqueSuffix, faker, baseUrl)
            if (synthesized != null) {
                subContainer.put(subName, synthesized)
            }
        }

        // 2. Keep 'value' and '$ref' consistent on reference-bearing complex objects
        //    (e.g. EnterpriseUser.manager, Group.members) regardless of sub-attribute declaration order.
        Map valueSub = subAttrs.find { Object item ->
            item instanceof Map && "value".equalsIgnoreCase(getIgnoreCase((Map) item, "name")?.toString()?.trim())
        } as Map
        Map refSub = subAttrs.find { Object item ->
            item instanceof Map && '$ref'.equalsIgnoreCase(getIgnoreCase((Map) item, "name")?.toString()?.trim())
        } as Map
        boolean valueRequired = valueSub != null && isClientRequired(valueSub)
        boolean refRequired = refSub != null && isClientRequired(refSub)

        String existingValueKey = findKeyIgnoreCase(subContainer, "value")
        String existingRefKey = findKeyIgnoreCase(subContainer, '$ref')
        Object existingVal = existingValueKey != null ? subContainer.get(existingValueKey) : null
        Object existingRef = existingRefKey != null ? subContainer.get(existingRefKey) : null
        String preferredType = getIgnoreCase(subContainer, "type")?.toString()?.trim()

        if (valueRequired && refRequired && existingValueKey == null && existingRefKey == null) {
            String valueSubName = getIgnoreCase(valueSub, "name")?.toString()?.trim() ?: "value"
            String refSubName = getIgnoreCase(refSub, "name")?.toString()?.trim() ?: '$ref'
            Object synthesizedVal = (effectiveType(valueSub) == "string" && !hasCanonicalStringValues(valueSub))
                ? UUID.randomUUID().toString()
                : synthesizeAttributeValue(valueSub, parentName, resourceTypeName, uniqueSuffix, faker, baseUrl)
            if (synthesizedVal != null) {
                subContainer.put(valueSubName, synthesizedVal)
                String idStr = synthesizedVal.toString()
                Object derivedRef = hasText(idStr)
                    ? synthesizeReferenceValueForId(refSub, idStr, baseUrl, preferredType)
                    : synthesizeAttributeValue(refSub, parentName, resourceTypeName, uniqueSuffix, faker, baseUrl)
                if (derivedRef != null) {
                    subContainer.put(refSubName, derivedRef)
                }
            }
        } else if (refRequired && existingRefKey == null && existingValueKey != null) {
            String valStr = existingVal?.toString()?.trim()
            // Do not fabricate a concrete resource URI from an unresolved RFC 7644 bulkId surrogate;
            // leave $ref for the service provider to derive once the bulkId is resolved.
            if (!isBulkIdSurrogate(valStr)) {
                String refSubName = getIgnoreCase(refSub, "name")?.toString()?.trim() ?: '$ref'
                Object derivedRef = hasText(valStr)
                    ? synthesizeReferenceValueForId(refSub, valStr, baseUrl, preferredType)
                    : synthesizeAttributeValue(refSub, parentName, resourceTypeName, uniqueSuffix, faker, baseUrl)
                if (derivedRef != null) {
                    subContainer.put(refSubName, derivedRef)
                }
            }
        } else if (valueRequired && existingValueKey == null && existingRefKey != null) {
            String valueSubName = getIgnoreCase(valueSub, "name")?.toString()?.trim() ?: "value"
            String extractedId = extractIdFromReference(existingRef?.toString())
            Object derivedVal = (hasText(extractedId) && effectiveType(valueSub) == "string" && !hasCanonicalStringValues(valueSub))
                ? extractedId
                : synthesizeAttributeValue(valueSub, parentName, resourceTypeName, uniqueSuffix, faker, baseUrl)
            if (derivedVal != null) {
                subContainer.put(valueSubName, derivedVal)
            }
        } else {
            if (valueRequired && existingValueKey == null) {
                String valueSubName = getIgnoreCase(valueSub, "name")?.toString()?.trim() ?: "value"
                Object synthesizedVal = synthesizeAttributeValue(valueSub, parentName, resourceTypeName, uniqueSuffix, faker, baseUrl)
                if (synthesizedVal != null) {
                    subContainer.put(valueSubName, synthesizedVal)
                }
            }
            if (refRequired && existingRefKey == null) {
                String refSubName = getIgnoreCase(refSub, "name")?.toString()?.trim() ?: '$ref'
                Object synthesizedRef = hasText(preferredType)
                    ? synthesizeReferenceValueForId(refSub, UUID.randomUUID().toString(), baseUrl, preferredType)
                    : synthesizeAttributeValue(refSub, parentName, resourceTypeName, uniqueSuffix, faker, baseUrl)
                if (synthesizedRef != null) {
                    subContainer.put(refSubName, synthesizedRef)
                }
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
        String attrName = getIgnoreCase(attr, "name")?.toString()?.trim() ?: "attr"
        String lowerName = attrName.toLowerCase(Locale.ROOT)
        String lowerParent = parentName?.toLowerCase(Locale.ROOT) ?: ""

        if (type == "complex") {
            return synthesizeComplexObject(attr, resourceTypeName, effectiveSuffix, faker, baseUrl)
        }

        // Honor canonicalValues when declared
        Object canonical = getIgnoreCase(attr, "canonicalValues")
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
                return isUnique(attr) ? nextUniquePositiveInt() : 42
            case "decimal":
                return isUnique(attr) ? Double.valueOf("${nextUniquePositiveInt()}.5") : 1.5d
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
        Object rawSubs = getIgnoreCase(attr, "subAttributes")
        List subAttrs = rawSubs instanceof List ? (rawSubs as List) : []
        String attrName = getIgnoreCase(attr, "name")?.toString()?.trim() ?: ""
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
            Map valueSub = writableSubs.find { "value".equalsIgnoreCase(getIgnoreCase(it, "name")?.toString()?.trim()) }
            Map chosen = valueSub ?: writableSubs.first()
            String chosenName = getIgnoreCase(chosen, "name")?.toString()?.trim()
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
        Map sub = writableSubs.find { targetName.equalsIgnoreCase(getIgnoreCase(it, "name")?.toString()?.trim()) }
        if (sub == null) {
            return
        }
        String actualName = getIgnoreCase(sub, "name")?.toString()?.trim()
        if (hasText(actualName) && !obj.containsKey(actualName)) {
            Object val = synthesizeAttributeValue(sub, parentName, resourceTypeName, uniqueSuffix, faker, baseUrl)
            if (val != null) {
                obj.put(actualName, val)
            }
        }
    }

    private static String synthesizeReferenceValue(Map attr, String uniqueSuffix, String baseUrl) {
        Object rawRefTypes = getIgnoreCase(attr, "referenceTypes")
        List<String> refTypes = (rawRefTypes instanceof List)
            ? (rawRefTypes as List).collect { it?.toString()?.trim()?.toLowerCase(Locale.ROOT) }.findAll { it }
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

    private static String synthesizeReferenceValueForId(Map attr,
                                                        String resourceId,
                                                        String baseUrl,
                                                        String preferredResourceType = null) {
        String id = hasText(resourceId) ? resourceId.trim() : UUID.randomUUID().toString()
        Object rawRefTypes = getIgnoreCase(attr, "referenceTypes")
        List<String> refTypes = (rawRefTypes instanceof List)
            ? (rawRefTypes as List).collect { it?.toString()?.trim()?.toLowerCase(Locale.ROOT) }.findAll { it }
            : []
        String trimmedBase = hasText(baseUrl) ? baseUrl.replaceAll('/+$', '') : "https://example.com/scim/v2"
        String preferred = hasText(preferredResourceType) ? preferredResourceType.trim().toLowerCase(Locale.ROOT) : null
        if (preferred != null && refTypes.contains(preferred)) {
            if (preferred == "uri") {
                return "urn:example:scim:ref:${id}".toString()
            }
            if (preferred == "user") {
                return "${trimmedBase}/Users/${id}".toString()
            }
            if (preferred == "group") {
                return "${trimmedBase}/Groups/${id}".toString()
            }
            if (preferred == "external") {
                return "https://example.com/scim/ref/${id}".toString()
            }
        }
        if (refTypes.contains("uri")) {
            return "urn:example:scim:ref:${id}".toString()
        }
        if (refTypes.contains("user")) {
            return "${trimmedBase}/Users/${id}".toString()
        }
        if (refTypes.contains("group")) {
            return "${trimmedBase}/Groups/${id}".toString()
        }
        return "https://example.com/scim/ref/${id}".toString()
    }

    private static String extractIdFromReference(String refStr) {
        if (!hasText(refStr)) {
            return null
        }
        String cleaned = refStr.trim()
        int fragIdx = cleaned.indexOf('#')
        if (fragIdx >= 0) {
            cleaned = cleaned.substring(0, fragIdx)
        }
        int queryIdx = cleaned.indexOf('?')
        if (queryIdx >= 0) {
            cleaned = cleaned.substring(0, queryIdx)
        }
        cleaned = cleaned.replaceAll('/+$', '')
        if (!hasText(cleaned)) {
            return null
        }
        int slashIdx = cleaned.lastIndexOf('/')
        if (slashIdx >= 0) {
            String segment = cleaned.substring(slashIdx + 1).trim()
            return hasText(segment) ? segment : null
        }
        int colonIdx = cleaned.lastIndexOf(':')
        if (colonIdx >= 0) {
            String segment = cleaned.substring(colonIdx + 1).trim()
            return hasText(segment) ? segment : null
        }
        return cleaned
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

    private static int nextUniquePositiveInt() {
        long bits = UUID.randomUUID().getLeastSignificantBits() & 0x7FFF_FFFFL
        return (int) (bits == 0L ? 1L : bits)
    }

    private static boolean hasCanonicalStringValues(Map attr) {
        Object canonical = getIgnoreCase(attr, "canonicalValues")
        return canonical instanceof List && ((List) canonical).any { it != null && !it.toString().isBlank() }
    }

    private static boolean isClientRequired(Map attr) {
        return ScimBaseSpec.asBoolean(getIgnoreCase(attr, "required"), false) && !isReadOnly(attr)
    }

    private static boolean isReadWriteOptional(Map attr) {
        return effectiveMutability(attr) == "readwrite" && !ScimBaseSpec.asBoolean(getIgnoreCase(attr, "required"), false)
    }

    private static boolean isReadOnly(Map attr) {
        return effectiveMutability(attr) == "readonly"
    }

    private static boolean isImmutable(Map attr) {
        return effectiveMutability(attr) == "immutable"
    }

    private static String effectiveMutability(Map attr) {
        String raw = getIgnoreCase(attr, "mutability")?.toString()?.trim()
        return hasText(raw) ? raw.toLowerCase(Locale.ROOT) : "readwrite"
    }

    private static String effectiveReturned(Map attr) {
        String raw = getIgnoreCase(attr, "returned")?.toString()?.trim()
        return hasText(raw) ? raw.toLowerCase(Locale.ROOT) : "default"
    }

    private static String effectiveType(Map attr) {
        String raw = getIgnoreCase(attr, "type")?.toString()?.trim()
        return hasText(raw) ? raw.toLowerCase(Locale.ROOT) : "string"
    }

    private static boolean isMultiValued(Map attr) {
        return ScimBaseSpec.asBoolean(getIgnoreCase(attr, "multiValued"), false)
    }

    private static boolean isUnique(Map attr) {
        String uniq = getIgnoreCase(attr, "uniqueness")?.toString()?.trim()?.toLowerCase(Locale.ROOT)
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

    private static boolean isBulkIdSurrogate(String value) {
        return value != null && value.regionMatches(true, 0, "bulkId:", 0, "bulkId:".length())
    }

    /**
     * Case-insensitive map lookup returning the value for {@code targetKey}, or {@code null} if absent.
     */
    static Object getIgnoreCase(Map<?, ?> map, String targetKey) {
        if (map == null || targetKey == null) {
            return null
        }
        if (map.containsKey(targetKey)) {
            return map.get(targetKey)
        }
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.key != null && entry.key.toString().equalsIgnoreCase(targetKey)) {
                return entry.value
            }
        }
        return null
    }

    /**
     * Case-insensitive map key lookup returning the actual key string in {@code map}, or {@code null} if absent.
     */
    static String findKeyIgnoreCase(Map<?, ?> map, String targetKey) {
        if (map == null || targetKey == null) {
            return null
        }
        if (map.containsKey(targetKey)) {
            return targetKey
        }
        Object found = map.keySet().find { it != null && it.toString().equalsIgnoreCase(targetKey) }
        return found != null ? found.toString() : null
    }

    private static boolean containsIgnoreCase(List<?> list, String target) {
        return list != null && target != null && list.any { it != null && it.toString().equalsIgnoreCase(target) }
    }
}
