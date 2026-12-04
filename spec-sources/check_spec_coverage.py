#!/usr/bin/env python3
"""Check that the Spock specs and the requirements catalogs correspond exactly (no judgment).

Usage: python3 -I check_spec_coverage.py [RFC numbers, default 7643 7644 9865 9967]

Loads both the 4 generated keyword catalogs (src/main/resources/spec/rfcNNNN-requirements.yaml)
and any curated implicit catalogs (src/main/resources/spec/implicit/*-requirements.yaml).
Scans src/main/groovy/.../specs/Rfc[0-9]*Spec.groovy and ScimImplicit*Spec.groovy.
For every feature `def "<id>: ..."` it reads the annotations above it. Checks:
  * exactly one @SpecRef, with an id that exists in the loaded catalogs
  * the display name starts with that id; no id is used by two features
  * for keyword entries: the feature sits in Rfc<rfc><CamelArea>Spec
  * for implicit entries: the feature sits in entry["spec_class"]
  * @RequiresCapability equals the requirement's capability (absent = core)
  * every requirement with disposition other than na has exactly one feature; na requirements have none
Reports separate keyword vs implicit totals (implemented vs @Ignore'd skeletons).
Prints every problem; exit code 1 if any.
"""
import glob
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import rfc_config as cfg  # noqa: E402
from check_requirements import parse  # noqa: E402

EXPLICIT_RFCS = [a for a in sys.argv[1:] if a.isdigit()]
RFCS = EXPLICIT_RFCS or ["7643", "7644", "9865", "9967"]
SPECS = os.path.join(cfg.HERE, "..", "src", "main", "groovy", "de", "palsoftware", "scim", "validator", "specs")
errors = []


def err(w, msg):
    errors.append(f"{w}: {msg}")


def camel(area):
    return "".join(p.capitalize() for p in area.split("-"))


def features(path):
    """(class_anns, [(display name, [annotation lines])]) for every `def "..."()` of a Groovy spec."""
    lines = open(path, encoding="utf-8").read().split("\n")
    class_ann = []
    out = []
    for i, l in enumerate(lines):
        if re.match(r"^\s*(?:public\s+)?class\s+\w+", l):
            j = i - 1
            while j >= 0 and (lines[j].strip().startswith("@") or lines[j].strip().startswith("//")):
                class_ann.append(lines[j].strip())
                j -= 1
        m = re.match(r'^\s*def\s+"((?:[^"\\]|\\.)*)"\s*\(', l)
        if m:
            ann, j = [], i - 1
            while j >= 0 and (lines[j].strip().startswith("@") or lines[j].strip().startswith("//")):
                ann.append(lines[j].strip())
                j -= 1
            out.append((m.group(1), ann))
    return class_ann, out


def main():
    all_rfcs = ["7643", "7644", "9865", "9967"]
    lookup = {}
    expected = {}

    for rfc in all_rfcs:
        for e in parse(cfg.catalog_path(rfc)):
            if e["id"] in lookup:
                err(e["id"], "duplicate id across catalogs")
            lookup[e["id"]] = e
            if rfc in RFCS:
                expected[e["id"]] = e

    for imp_path in cfg.implicit_catalog_paths():
        for e in parse(imp_path):
            if e["id"] in lookup:
                err(e["id"], "duplicate id across catalogs")
            lookup[e["id"]] = e
            if not EXPLICIT_RFCS or e.get("rfc") in EXPLICIT_RFCS:
                expected[e["id"]] = e

    referenced_implicit_classes = {
        e["spec_class"] for e in expected.values()
        if e.get("kind") == "implicit" and e.get("spec_class")
    }
    referenced_implicit_paths = [
        os.path.join(SPECS, f"{cls}.groovy")
        for cls in sorted(referenced_implicit_classes)
        if os.path.isfile(os.path.join(SPECS, f"{cls}.groovy"))
    ]

    spec_paths = sorted(set(
        glob.glob(os.path.join(SPECS, "Rfc[0-9]*Spec.groovy"))
        + ([] if EXPLICIT_RFCS else glob.glob(os.path.join(SPECS, "ScimImplicit*Spec.groovy")))
        + referenced_implicit_paths
    ))

    seen_all = {}
    used = {}
    kw_impl = kw_skel = imp_impl = imp_skel = 0

    for path in spec_paths:
        cls = os.path.basename(path)[:-len(".groovy")]
        m_rfc = re.fullmatch(r"Rfc(\d+)(\w+)Spec", cls)
        m_imp = re.fullmatch(r"ScimImplicit(\w+)Spec", cls)
        if m_rfc:
            if m_rfc.group(1) not in RFCS and cls not in referenced_implicit_classes:
                continue
        elif not m_imp:
            continue

        class_ann, feats = features(path)
        class_ignored = any(a.startswith("@Ignore") for a in class_ann)
        class_caps = [re.match(r'@RequiresCapability\("([^"]*)"', a).group(1)
                      for a in class_ann if a.startswith("@RequiresCapability(")]
        class_cap = class_caps[0] if class_caps else None

        for name, ann in feats:
            w = f"{cls}: {name[:50]}"
            refs = [re.match(r'@SpecRef\("([^"]*)"', a).group(1) for a in ann if a.startswith("@SpecRef(")]
            if len(refs) != 1:
                err(w, f"needs exactly one @SpecRef, has {len(refs)}")
                continue
            rid = refs[0]
            e = lookup.get(rid)
            if e is None:
                err(w, f"@SpecRef {rid} is not in the catalog")
                continue
            if not name.startswith(rid + ":"):
                err(w, f"display name must start with '{rid}:'")
            if rid in seen_all:
                err(w, f"{rid} is also used in {seen_all[rid]}")
            seen_all[rid] = cls

            is_implicit = e.get("kind") == "implicit"
            if is_implicit:
                expected_cls = e.get("spec_class")
                if cls != expected_cls:
                    err(w, f"belongs in {expected_cls} (implicit spec_class)")
            else:
                expected_cls = f"Rfc{e['rfc']}{camel(e['area'])}Spec"
                if cls != expected_cls:
                    err(w, f"belongs in {expected_cls} (area {e['area']})")

            caps = [re.match(r'@RequiresCapability\("([^"]*)"', a).group(1)
                    for a in ann if a.startswith("@RequiresCapability(")]
            actual_cap = caps[0] if caps else class_cap
            want = None if e["capability"] == "core" else e["capability"]
            if actual_cap != want:
                err(w, f"@RequiresCapability {caps or ([class_cap] if class_cap else None)} differs from catalog capability {e['capability']!r}")
            if e["disposition"] == "na":
                err(w, "requirement is na and must have no feature")

            if rid not in expected:
                continue
            used[rid] = cls
            is_skeleton = class_ignored or any(a.startswith("@Ignore") for a in ann)
            if is_implicit:
                if is_skeleton:
                    imp_skel += 1
                else:
                    imp_impl += 1
            else:
                if is_skeleton:
                    kw_skel += 1
                else:
                    kw_impl += 1

    for rid, e in expected.items():
        if e["disposition"] != "na" and rid not in used:
            err(rid, f"no feature (area {e['area']})")

    kw_reqs = [e for e in expected.values() if e.get("kind") != "implicit"]
    imp_reqs = [e for e in expected.values() if e.get("kind") == "implicit"]
    kw_todo = sum(1 for e in kw_reqs if e["disposition"] != "na")
    imp_todo = sum(1 for e in imp_reqs if e["disposition"] != "na")
    implemented = kw_impl + imp_impl
    skeleton = kw_skel + imp_skel

    print(f"RFC {', '.join(RFCS)}: {len(expected)} requirements ({kw_todo + imp_todo} need a test), {len(used)} features: "
          f"{implemented} implemented, {skeleton} skeletons")
    print(f"  keyword:  {len(kw_reqs)} requirements ({kw_todo} need a test), {kw_impl} implemented, {kw_skel} skeletons")
    print(f"  implicit: {len(imp_reqs)} requirements ({imp_todo} need a test), {imp_impl} implemented, {imp_skel} skeletons")
    for x in errors:
        print("  PROBLEM", x)
    print("OK" if not errors else f"{len(errors)} problem(s)")
    sys.exit(1 if errors else 0)


if __name__ == "__main__":
    main()
