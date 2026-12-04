#!/usr/bin/env python3
"""Mechanical validation of curated implicit requirement catalogs (src/main/resources/spec/implicit/*-requirements.yaml).

Usage:
  python3 -I check_implicit_requirements.py [file.yaml ...]
      Validate every *-requirements.yaml in src/main/resources/spec/implicit/ (or explicit files).
      Passes cleanly when 0 implicit catalog files exist.

  python3 -I check_implicit_requirements.py --compute-id --rfc 7643 --section 2.2 --subject mutability --quote "..."
  python3 -I check_implicit_requirements.py --compute-id --rfc none --area schema-conformance --subject user-roundtrip
      Compute the deterministic ID for an implicit requirement entry.

Per entry checks:
  * id is unique across all implicit catalogs and does not collide with any keyword catalog
  * id matches RFC<rfc>-<section>-imp-<hash6+> (rfc != "none") or IMP-<area>-<hash6+> (rfc == "none")
    with hash matching rfc_config.implicit_digest(...)
  * kind == "implicit", valid rfc/level/polarity/area/capability/disposition/reason
  * non-blank summary and rationale
  * spec_class matches ^(Rfc\\d+\\w+Implicit|ScimImplicit\\w+)Spec$
  * when rfc != "none": non-empty section, verbatim quote at lines in rfc<rfc>-fixed.txt
    (loaded via .read().split("\\n"), supporting in_table: true), and quote MUST NOT contain any
    upper-case RFC 2119 keyword
  * when rfc == "none": section == "", quote == "", lines/in_table omitted, and subject matches
    ^[a-z0-9][a-z0-9._-]*$
Prints every problem; exit code 1 if any.
"""
import argparse
import json
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import rfc_config as cfg  # noqa: E402
from check_requirements import KW, column_texts, parse, plain  # noqa: E402

RFCS = ("7643", "7644", "9865", "9967")
VALID_RFCS = RFCS + ("none",)
VALID_LEVELS = ("MUST", "SHOULD", "MAY")
VALID_POLARITIES = ("positive", "negative")
IMPLICIT_DISPOSITIONS = ("tested", "optional", "na", "gap")
SPEC_CLASS_RE = re.compile(r"^(Rfc\d+\w+Implicit|ScimImplicit\w+)Spec$")
NONE_SUBJECT_RE = re.compile(r"^[a-z0-9][a-z0-9._-]*$")

REQUIRED_FIELDS = (
    "kind", "rfc", "section", "subject", "level", "polarity",
    "quote", "summary", "rationale", "area", "capability", "disposition", "spec_class",
)


def compute_id_cli(argv):
    parser = argparse.ArgumentParser(description="Compute deterministic ID for an implicit requirement.")
    parser.add_argument("--compute-id", action="store_true", required=True)
    parser.add_argument("--rfc", required=True, choices=VALID_RFCS)
    parser.add_argument("--section", default="")
    parser.add_argument("--area", default="")
    parser.add_argument("--subject", required=True)
    parser.add_argument("--quote", default="")
    parser.add_argument("--occurrence", type=int, default=1)
    parser.add_argument("--length", type=int, default=6)
    args = parser.parse_args(argv)

    if args.occurrence < 1:
        parser.error("--occurrence must be >= 1")
    if args.length < 6:
        parser.error("--length must be >= 6")

    if args.rfc == "none":
        if args.section:
            parser.error("--section must be empty when --rfc is 'none'")
        if args.quote:
            parser.error("--quote must be empty when --rfc is 'none'")
        if args.area not in cfg.AREAS:
            parser.error(f"--area must be one of {cfg.AREAS} when --rfc is 'none'")
        if not NONE_SUBJECT_RE.fullmatch(args.subject):
            parser.error("--subject must match ^[a-z0-9][a-z0-9._-]*$ when --rfc is 'none'")
        digest = cfg.implicit_digest("none", "", args.area, args.subject, "", args.occurrence)
        print(f"IMP-{args.area}-{digest[:args.length]}")
    else:
        if not args.section.strip():
            parser.error("--section is required when --rfc != 'none'")
        if not args.quote.strip():
            parser.error("--quote is required when --rfc != 'none'")
        digest = cfg.implicit_digest(args.rfc, args.section, args.area, args.subject, args.quote, args.occurrence)
        print(f"RFC{args.rfc}-{args.section}-imp-{digest[:args.length]}")
    return 0


def parse_implicit(path, errors):
    out, cur = [], None
    with open(path, encoding="utf-8") as f:
        for lineno, line in enumerate(f, 1):
            if line.startswith("#") or not line.strip():
                continue
            m = re.match(r"^- id:\s*(\S+)\s*$", line)
            if m:
                cur = {"id": m.group(1)}
                out.append(cur)
                continue
            m = re.match(r"^  (\w+):\s*(.*?)\s*$", line)
            if m and cur is not None:
                key, raw_val = m.group(1), m.group(2)
                try:
                    cur[key] = json.loads(raw_val)
                except json.JSONDecodeError as ex:
                    errors.append(f"{os.path.basename(path)}:{lineno} ({cur['id']}): invalid JSON value for {key}: {ex.msg}")
                continue
            errors.append(f"{os.path.basename(path)}:{lineno}: unrecognized YAML line: {line.rstrip()!r}")
    return out


def validate_files(files):
    errors = []

    def err(w, msg):
        errors.append(f"{w}: {msg}")

    keyword_ids = set()
    for rfc in RFCS:
        cat_path = cfg.catalog_path(rfc)
        if os.path.exists(cat_path):
            for e in parse(cat_path):
                keyword_ids.add(e["id"])

    rfc_texts = {}

    def rfc_lines(rfc):
        if rfc not in rfc_texts:
            with open(cfg.paths(rfc)["fixed"], encoding="utf-8-sig") as f:
                rfc_texts[rfc] = f.read().split("\n")
        return rfc_texts[rfc]

    seen, occ = set(), {}
    total_entries = 0

    for path in files:
        entries = parse_implicit(path, errors)
        total_entries += len(entries)
        for e in entries:
            w = e["id"]
            if w in keyword_ids:
                err(w, "id collides with keyword catalog")
            if w in seen:
                err(w, "duplicate id")
            seen.add(w)

            for k in REQUIRED_FIELDS:
                if k not in e:
                    err(w, f"missing field {k}")

            if e.get("kind") != "implicit":
                err(w, f"kind must be 'implicit', got {e.get('kind')!r}")

            rfc = e.get("rfc")
            if rfc not in VALID_RFCS:
                err(w, f"rfc {rfc!r} not in {list(VALID_RFCS)}")

            if e.get("level") not in VALID_LEVELS:
                err(w, f"level {e.get('level')!r} not in {list(VALID_LEVELS)}")

            if e.get("polarity") not in VALID_POLARITIES:
                err(w, f"polarity {e.get('polarity')!r} not in {list(VALID_POLARITIES)}")

            area = e.get("area")
            if area not in cfg.AREAS:
                err(w, f"area {area!r} not in {cfg.AREAS}")

            if e.get("capability") not in cfg.CAPABILITIES:
                err(w, f"capability {e.get('capability')!r} not in {cfg.CAPABILITIES}")

            disp = e.get("disposition")
            if disp not in IMPLICIT_DISPOSITIONS:
                err(w, f"disposition {disp!r} not in {list(IMPLICIT_DISPOSITIONS)}")
            elif disp == "na":
                if e.get("reason") not in cfg.NA_REASONS:
                    err(w, f"disposition na needs a reason from {cfg.NA_REASONS}, got {e.get('reason')!r}")
            elif "reason" in e:
                err(w, "reason is only allowed with disposition na")

            summary = e.get("summary")
            if not isinstance(summary, str) or not summary.strip():
                err(w, "summary must be a non-blank string")

            rationale = e.get("rationale")
            if not isinstance(rationale, str) or not rationale.strip():
                err(w, "rationale must be a non-blank string")

            spec_class = e.get("spec_class")
            if not isinstance(spec_class, str) or not SPEC_CLASS_RE.fullmatch(spec_class):
                err(w, f"spec_class {spec_class!r} must match {SPEC_CLASS_RE.pattern}")

            section = e.get("section")
            subject = e.get("subject")
            quote = e.get("quote")

            if rfc == "none":
                if section != "":
                    err(w, f"section must be '' when rfc is 'none', got {section!r}")
                if not isinstance(subject, str) or not NONE_SUBJECT_RE.fullmatch(subject):
                    err(w, f"subject {subject!r} must match {NONE_SUBJECT_RE.pattern} when rfc is 'none'")
                if quote != "":
                    err(w, f"quote must be '' when rfc is 'none', got {quote!r}")
                if "lines" in e:
                    err(w, "lines must be omitted when rfc is 'none'")
                if "in_table" in e:
                    err(w, "in_table must be omitted when rfc is 'none'")
                if isinstance(area, str) and area in cfg.AREAS:
                    m = re.fullmatch(rf"IMP-{re.escape(area)}-([0-9a-f]{{6,}})", w)
                    if not m:
                        err(w, f"id does not have the form IMP-{area}-<hash6+>")
                    elif isinstance(subject, str):
                        key = ("none", area, subject)
                        occ[key] = occ.get(key, 0) + 1
                        want = cfg.implicit_digest("none", "", area, subject, "", occ[key])
                        if not want.startswith(m.group(1)):
                            err(w, f"id hash {m.group(1)} does not match the entry's content (expected {want[:len(m.group(1))]})")
            elif rfc in RFCS:
                if not isinstance(section, str) or not section.strip():
                    err(w, f"section must be a non-empty string when rfc is {rfc!r}")
                if not isinstance(subject, str):
                    err(w, f"subject must be a string, got {type(subject).__name__}")
                if not isinstance(quote, str) or not quote.strip():
                    err(w, f"quote must be a non-blank string when rfc is {rfc!r}")
                else:
                    kws = KW.findall(quote)
                    if kws:
                        err(w, f"implicit quote must not contain upper-case RFC 2119 keyword(s): {kws}")

                if "in_table" in e and not isinstance(e["in_table"], bool):
                    err(w, f"in_table must be a boolean, got {e['in_table']!r}")

                lines_val = e.get("lines")
                if (not isinstance(lines_val, list) or len(lines_val) != 2 or
                        not all(isinstance(x, int) and not isinstance(x, bool) for x in lines_val)):
                    err(w, f"lines must be a [start, end] integer pair when rfc is {rfc!r}, got {lines_val!r}")
                else:
                    text = rfc_lines(rfc)
                    a, b = lines_val
                    if not (1 <= a <= b <= len(text)):
                        err(w, f"lines {lines_val} outside rfc{rfc}-fixed.txt (1..{len(text)})")
                    elif isinstance(quote, str) and quote.strip():
                        body = [l for l in text[a - 1:b] if not cfg.HEADER_RE.match(l.replace("\f", ""))]
                        if e.get("in_table"):
                            chunks = [plain(c) for c in column_texts(body)]
                        else:
                            chunks = [plain(" ".join(l.strip() for l in body))]
                        if not any(plain(quote) in c for c in chunks):
                            err(w, f"quote not found verbatim at lines {a}-{b}: {quote[:60]!r}")

                m = re.fullmatch(rf"RFC{rfc}-(.+)-imp-([0-9a-f]{{6,}})", w)
                if not m or m.group(1) != section:
                    err(w, f"id does not have the form RFC{rfc}-<section>-imp-<hash6+> with section {section!r}")
                elif isinstance(subject, str) and isinstance(quote, str):
                    key = (rfc, section, subject, plain(quote))
                    occ[key] = occ.get(key, 0) + 1
                    want = cfg.implicit_digest(rfc, section, area or "", subject, quote, occ[key])
                    if not want.startswith(m.group(2)):
                        err(w, f"id hash {m.group(2)} does not match the entry's content (expected {want[:len(m.group(2))]})")

    return total_entries, errors


def main():
    if "--compute-id" in sys.argv[1:]:
        sys.exit(compute_id_cli(sys.argv[1:]))

    explicit = [a for a in sys.argv[1:] if a.endswith(".yaml")]
    unknown = [a for a in sys.argv[1:] if not a.endswith(".yaml")]
    if unknown:
        print(f"Unknown argument(s): {' '.join(unknown)}", file=sys.stderr)
        sys.exit(2)

    if explicit:
        files = [f if os.path.isabs(f) else os.path.abspath(f) for f in explicit]
    else:
        files = cfg.implicit_catalog_paths()

    total_entries, errors = validate_files(files)
    print(f"implicit: {len(files)} file(s), {total_entries} entries")
    for x in errors:
        print("  PROBLEM", x)
    print("OK" if not errors else f"{len(errors)} problem(s)")
    sys.exit(1 if errors else 0)


if __name__ == "__main__":
    main()
