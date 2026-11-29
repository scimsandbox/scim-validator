package de.palsoftware.scim.validator.base

import de.palsoftware.scim.validator.base.spec.SpecMatrixGenerator
import de.palsoftware.scim.validator.base.spec.SpecMatrixGenerator.Feature
import de.palsoftware.scim.validator.base.spec.SpecMatrixGenerator.Requirement
import spock.lang.Specification
import spock.lang.TempDir
import spock.lang.Unroll

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * CI Verification Spec for SCIM Specification Traceability.
 * Runs fast without needing Docker or a live SCIM server.
 */
class SpecTraceabilitySpec extends Specification {

    def "specification catalog loads and requirement references are valid"() {
        given: "Project root directory"
        Path projectRoot = Paths.get("").toAbsolutePath()
        SpecMatrixGenerator generator = new SpecMatrixGenerator(projectRoot)

        when: "Catalog is loaded and feature specs are scanned"
        def requirements = generator.loadCatalog()
        def features = generator.scanFeatures()

        then: "Catalogs are non-empty and every requirement has a self-contained summary"
        !requirements.isEmpty()
        !features.isEmpty()
        requirements.values().every { Requirement r ->
            String s = (r.summary ?: "").trim()
            String q = (r.quote ?: "").trim()
            !s.isEmpty() && (q.split(/\s+/).size() > 3 || s != q)
        }

        and: "Traceability validation succeeds"
        def errors = generator.validate(requirements, features)
        if (!errors.isEmpty()) {
            System.err.println("Spec Traceability Errors:\n" + errors.join("\n"))
        }
        errors.isEmpty()
    }

    def "generated documentation files are up to date"() {
        given: "Spec matrix generator"
        Path projectRoot = Paths.get("").toAbsolutePath()
        SpecMatrixGenerator generator = new SpecMatrixGenerator(projectRoot)
        boolean verifyOnly = !Boolean.getBoolean("scim.spec.regenerate")

        expect: "Generated docs match current specs"
        generator.run(verifyOnly)
    }

    def "every non-na requirement has exactly one feature with a unique id"() {
        given: "Spec matrix generator"
        SpecMatrixGenerator generator = new SpecMatrixGenerator(Paths.get("").toAbsolutePath())

        when: "Catalog and features are loaded"
        def requirements = generator.loadCatalog()
        def features = generator.scanFeatures()
        def ids = features.collect { it.id }

        then: "Feature ids are unique and every feature name starts with its id"
        ids.size() == ids.unique().size()
        features.every { it.name.startsWith(it.id + ":") }

        and: "Features and non-na requirements correspond one to one"
        features.size() == requirements.values().count { it.disposition != "na" }
    }

    def "validation rejects broken traceability"() {
        given: "A tiny catalog with one core, one gated and one na requirement"
        SpecMatrixGenerator generator = new SpecMatrixGenerator(Paths.get("").toAbsolutePath())
        def requirements = [
            "R-core": new Requirement(id: "R-core", rfc: "1", section: "1", level: "MUST", capability: "core", disposition: "tested"),
            "R-patch": new Requirement(id: "R-patch", rfc: "1", section: "2", level: "MAY", capability: "patch", disposition: "tested"),
            "R-na": new Requirement(id: "R-na", rfc: "1", section: "3", level: "MAY", capability: "core", disposition: "na", reason: "not observable"),
            "R-open": new Requirement(id: "R-open", rfc: "1", section: "4", level: "MAY", capability: "core", disposition: "unassigned")
        ]
        List<Feature> good = [
            feature("R-core", "R-core: ok", "core"),
            feature("R-patch", "R-patch: ok", "patch"),
            feature("R-open", "R-open: ok", "core")
        ]

        expect: "The consistent set is valid and unassigned is only reported"
        generator.validate(requirements, good).isEmpty()

        and: "Each broken rule is reported"
        generator.validate(requirements, good + [feature("R-unknown", "R-unknown: x", "core")]).any { it.contains("unknown requirement") }
        generator.validate(requirements, good + [new Feature(name: "R-core: none", fileName: "X.groovy")]).any { it.contains("exactly one @SpecRef") }
        generator.validate(requirements, good + [feature("R-core", "R-core: again", "core")]).any { it.contains("referenced by 2 features") }
        generator.validate(requirements, [feature("R-core", "wrong name", "core"), good[1], good[2]]).any { it.contains("must be named starting with") }
        generator.validate(requirements, good.take(2)).any { it.contains("R-open") && it.contains("has no feature") }
        generator.validate(requirements, good + [feature("R-na", "R-na: x", "core")]).any { it.contains("R-na is na") }
        generator.validate(requirements, [good[0], feature("R-patch", "R-patch: ok", "core"), good[2]]).any { it.contains("has capability 'core' but R-patch requires 'patch'") }
    }

    def "strict mode fails on unassigned requirements"() {
        given: "A consistent catalog with one unassigned requirement"
        SpecMatrixGenerator generator = new SpecMatrixGenerator(Paths.get("").toAbsolutePath())
        def requirements = [
            "R-open": new Requirement(id: "R-open", rfc: "1", section: "4", level: "MAY", capability: "core", disposition: "unassigned")
        ]
        def features = [feature("R-open", "R-open: ok", "core")]

        when: "Strict mode is switched on"
        generator.strict = true

        then: "The unassigned requirement is an error"
        generator.validate(requirements, features).any { it.contains("unassigned") }
    }

    def "loads implicit catalogs, renders rfc none links safely, and separates coverage breakdowns"(@TempDir Path tempRoot) {
        given: "A temporary project with both keyword and implicit requirement catalogs"
        Path specDir = tempRoot.resolve("src/main/resources/spec")
        Path implicitDir = specDir.resolve("implicit")
        Files.createDirectories(implicitDir)

        Files.writeString(specDir.resolve("rfc7643-requirements.yaml"), """\
- id: RFC7643-2.1-aaaaaa
  rfc: "7643"
  section: "2.1"
  subject: "schemas"
  level: "MUST"
  polarity: "positive"
  quote: "SCIM resources MUST specify schema via the schemas attribute."
  summary: "SCIM resources MUST specify schema via the schemas attribute."
  area: "attribute-model"
  capability: "core"
  disposition: "tested"

- id: RFC7643-2.3.1-bbbbbb
  rfc: "7643"
  section: "2.3.1"
  subject: "canonicalValues"
  level: "MAY"
  polarity: "positive"
  quote: "Service providers MAY restrict accepted values."
  summary: "Service providers MAY restrict accepted values to canonicalValues."
  area: "attribute-model"
  capability: "core"
  disposition: "optional"
""")

        Files.writeString(implicitDir.resolve("rfc7643-implicit-requirements.yaml"), """\
- id: RFC7643-2.2-imp-111111
  kind: "implicit"
  rfc: "7643"
  section: "2.2"
  subject: "mutability"
  level: "MUST"
  polarity: "positive"
  quote: "The default value is readWrite."
  lines: [400, 401]
  summary: "Schema attributes omitting mutability default to readWrite."
  rationale: "Default mutability is stated without an upper-case RFC 2119 keyword."
  area: "schema-conformance"
  capability: "core"
  disposition: "tested"
  spec_class: "Rfc7643SchemaConformanceImplicitSpec"

- id: IMP-schema-conformance-222222
  kind: "implicit"
  rfc: "none"
  section: ""
  subject: "user-roundtrip-consistency"
  level: "SHOULD"
  polarity: "positive"
  quote: ""
  summary: "User attributes accepted on POST are returned consistently on GET."
  rationale: "Cross-cutting interoperability check not anchored to a single RFC sentence."
  area: "schema-conformance"
  capability: "core"
  disposition: "optional"
  spec_class: "ScimImplicitSchemaConformanceSpec"
""")

        SpecMatrixGenerator generator = new SpecMatrixGenerator(tempRoot)

        when: "Catalog is loaded, linked to features, and markdown docs are generated"
        Map<String, Requirement> reqs = generator.loadCatalog()
        List<Feature> feats = [
            feature("RFC7643-2.1-aaaaaa", "RFC7643-2.1-aaaaaa: schemas required", "core"),
            feature("RFC7643-2.3.1-bbbbbb", "RFC7643-2.3.1-bbbbbb: canonicalValues optional", "core"),
            feature("RFC7643-2.2-imp-111111", "RFC7643-2.2-imp-111111: default mutability", "core"),
            feature("IMP-schema-conformance-222222", "IMP-schema-conformance-222222: roundtrip", "core")
        ]
        List<String> errors = generator.validate(reqs, feats)
        String coverageMd = generator.generateSpecCoverage(reqs, feats)
        String mapMd = generator.generateTestSpecMap(feats, reqs)

        then: "All 4 requirements load with proper kind, rationale, and clean validation"
        errors.isEmpty()
        reqs.size() == 4
        reqs["RFC7643-2.1-aaaaaa"].kind == "keyword"
        reqs["RFC7643-2.2-imp-111111"].kind == "implicit"
        reqs["RFC7643-2.2-imp-111111"].rationale.contains("Default mutability")
        reqs["IMP-schema-conformance-222222"].kind == "implicit"
        reqs["IMP-schema-conformance-222222"].rfc == "none"
        reqs["IMP-schema-conformance-222222"].section == ""

        and: "rfc: 'none' renders safe '-' section links in both docs"
        !coverageMd.contains("rfcnone")
        !mapMd.contains("rfcnone")
        coverageMd.contains("| IMP-schema-conformance-222222 | implicit | none | - |")
        mapMd.contains("| IMP-schema-conformance-222222 | implicit | roundtrip |")
        mapMd.contains("| none | - | schema-conformance |")

        and: "SCIM_SPEC_COVERAGE.md separates mandatory (tested) vs optional and keyword vs implicit"
        coverageMd.contains("- **Total Requirements Tracked**: 4 (2 keyword, 2 implicit)")
        coverageMd.contains("- **Mandatory (`tested`)**: 2 (2 implemented, 0 skeletons)")
        coverageMd.contains("- **Optional (`optional`)**: 2 (2 implemented, 0 skeletons)")
        coverageMd.contains("### By Kind")
        coverageMd.contains("| keyword | 2 | 1 | 1 | 0 | 2 | 0 | 0 |")
        coverageMd.contains("| implicit | 2 | 1 | 1 | 0 | 2 | 0 | 0 |")
        coverageMd.contains("### By RFC")
        coverageMd.contains("| 7643 | 3 | 2 | 1 | 2 | 1 | 0 | 3 | 0 | 0 |")
        coverageMd.contains("| none | 1 | 0 | 1 | 0 | 1 | 0 | 1 | 0 | 0 |")
        coverageMd.contains("### By Level")
        coverageMd.contains("| MUST | 2 | 1 | 1 | 2 | 0 | 0 | 2 | 0 |")
        coverageMd.contains("| SHOULD | 1 | 0 | 1 | 0 | 1 | 0 | 1 | 0 |")
        coverageMd.contains("| MAY | 1 | 1 | 0 | 0 | 1 | 0 | 1 | 0 |")
        coverageMd.contains("### By Capability")
        coverageMd.contains("| core | 4 | 2 | 2 | 2 | 2 | 0 | 4 | 0 |")
    }

    @Unroll
    def "isLocalOrPrivateHost('#host') returns #expected"() {
        given: "Run overrides prevent ScimBaseSpec static init from bootstrapping Docker in unit tests"
        ValidatorConfiguration.useRunOverrides("https://example.test/scim/v2", "unit-test-token")

        expect:
        ScimBaseSpec.isLocalOrPrivateHost(host) == expected

        cleanup:
        ScimBaseSpec.resetRunState()
        ValidatorConfiguration.clearRunOverrides()

        where:
        host                   || expected
        "localhost"            || true
        "LOCALHOST"            || true
        "printer.local"        || true
        "scim.internal"        || true
        "127.0.0.1"            || true
        "::1"                  || true
        "[::1]"                || true
        "10.0.0.1"             || true
        "192.168.1.5"          || true
        "169.254.1.1"          || true
        "fc00::1"              || true
        "fd12:3456:789a::1"    || true
        "fe80::1"              || true
        "8.8.8.8"              || false
        "2001:4860:4860::8888" || false
        ""                     || false
        "   "                  || false
        null                   || false
    }

    private static Feature feature(String id, String name, String capability) {
        return new Feature(id: id, name: name, fileName: "X.groovy", lineNumber: 1, specRefs: [id], capability: capability)
    }
}
