#!/usr/bin/env python3
"""Repository health check for Homedroid.

Validates the bundled module catalogue, the embedded server payloads, the
localisation catalogues and the resource estimates before a build or release.
Pure standard library, so it runs the same on Windows, Linux and macOS.

Usage:
    python3 tools/doctor.py            # human readable
    python3 tools/doctor.py --json     # machine readable
    python3 tools/doctor.py --root .   # explicit repository root

Exit code is 1 when an error is found, 0 when only warnings (or nothing).
"""
import argparse
import base64
import glob
import json
import os
import re
import sys

STRING_RE = re.compile(r'<string name="([^"]+)"(?:\s[^>]*)?>([\s\S]*?)</string>')
B64_RE = re.compile(r"[A-Za-z0-9+/]{200,}={0,2}")
PLACEHOLDER_RE = re.compile(r"%%|%(?:(\d+)\$)?[-#+ 0,(]*\d*(?:\.\d+)?([tT][a-zA-Z]|[a-zA-Z])")


def placeholders(body):
    out = []
    for position, conversion in PLACEHOLDER_RE.findall(body):
        if not position and not conversion:
            continue
        out.append("%s:%s" % (position or "?", conversion))
    return sorted(out)


def read(path):
    with open(path, encoding="utf-8") as handle:
        return handle.read()


def check_catalogue(root, errors, warnings):
    path = os.path.join(root, "app/src/main/assets/apps.json")
    if not os.path.exists(path):
        errors.append("apps.json is missing: %s" % path)
        return {}
    try:
        apps = json.loads(read(path))
    except ValueError as error:
        errors.append("apps.json is not valid JSON: %s" % error)
        return {}
    if not isinstance(apps, list):
        errors.append("apps.json must be a list")
        return {}
    seen = {}
    for app in apps:
        if not isinstance(app, dict):
            errors.append("apps.json entry is not an object")
            continue
        app_id = app.get("id")
        if not app_id:
            errors.append("apps.json entry without id")
            continue
        if app_id in seen:
            errors.append("duplicate module id: %s" % app_id)
        seen[app_id] = app
        if not app.get("name"):
            warnings.append("%s has no name" % app_id)
        for field in ("install", "run", "update", "uninstall"):
            check_payload(app_id, field, app.get(field) or "", errors, warnings)
    return seen


def check_payload(app_id, field, script, errors, warnings):
    if isinstance(script, dict):
        return
    if isinstance(script, (list, tuple)):
        script = "\n".join(str(part) for part in script)
    if not isinstance(script, str):
        warnings.append("%s.%s has an unexpected type" % (app_id, field))
        return
    for blob in B64_RE.findall(script):
        try:
            decoded = base64.b64decode(blob + "=" * (-len(blob) % 4)).decode("utf-8", "replace")
        except Exception:
            warnings.append("%s.%s has an undecodable base64 blob" % (app_id, field))
            continue
        lines = [line for line in decoded.splitlines() if line.strip()]
        if len(lines) < 3:
            errors.append("%s.%s base64 payload looks truncated (%d non-empty lines)" % (app_id, field, len(lines)))
            continue
        if "def " in decoded or "import " in decoded:
            try:
                compile(decoded, "%s.%s" % (app_id, field), "exec")
            except SyntaxError as error:
                errors.append("%s.%s embedded Python does not compile: %s" % (app_id, field, error))


def check_i18n(root, errors, warnings):
    res = os.path.join(root, "app/src/main/res")
    for name in ("strings.xml", "widget.xml"):
        base = os.path.join(res, "values", name)
        if not os.path.exists(base):
            if name == "strings.xml":
                errors.append("default strings.xml is missing")
            continue
        default = dict(STRING_RE.findall(read(base)))
        if not default:
            continue
        for directory in sorted(glob.glob(os.path.join(res, "values-*"))):
            locale = os.path.basename(directory)[len("values-"):]
            if locale.startswith("night") or locale.startswith("v"):
                continue
            path = os.path.join(directory, name)
            catalog = dict(STRING_RE.findall(read(path))) if os.path.exists(path) else {}
            label = "%s/%s" % (name, locale)
            missing = sorted(set(default) - set(catalog))
            extra = sorted(set(catalog) - set(default))
            if missing:
                errors.append("%s misses %d strings: %s" % (label, len(missing), ", ".join(missing[:6])))
            if extra:
                errors.append("%s has %d unknown strings: %s" % (label, len(extra), ", ".join(extra[:6])))
            for key in set(default) & set(catalog):
                if placeholders(catalog[key]) != placeholders(default[key]):
                    errors.append("%s.%s changed its format placeholders" % (label, key))


def check_resources(root, apps, errors, warnings):
    path = os.path.join(root, "app/src/main/assets/resources.json")
    if not os.path.exists(path):
        warnings.append("resources.json is missing")
        return
    try:
        resources = json.loads(read(path))
    except ValueError as error:
        errors.append("resources.json is not valid JSON: %s" % error)
        return
    if isinstance(resources, dict):
        keyed = set(resources)
        for app_id in apps:
            if app_id not in keyed:
                warnings.append("resources.json has no estimate for %s" % app_id)
    else:
        warnings.append("resources.json is not an object keyed by module id")


def check_dashboard(root, errors):
    path = os.path.join(root, "app/src/main/assets/dashboard.html")
    if not os.path.exists(path):
        errors.append("dashboard.html is missing")
        return
    html = read(path)
    for marker in ("<!doctype html", "data-tab=", "<script"):
        if marker not in html:
            errors.append("dashboard.html is missing marker %r" % marker)


def main():
    parser = argparse.ArgumentParser(description="Check the Homedroid repository for build-breaking problems.")
    parser.add_argument("--root", default=os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
    parser.add_argument("--json", action="store_true", help="print a JSON report")
    args = parser.parse_args()

    errors, warnings = [], []
    apps = check_catalogue(args.root, errors, warnings)
    check_i18n(args.root, errors, warnings)
    check_resources(args.root, apps, errors, warnings)
    check_dashboard(args.root, errors)

    if args.json:
        print(json.dumps({"ok": not errors, "modules": len(apps), "errors": errors, "warnings": warnings}, indent=2))
    else:
        for item in warnings:
            print("warning: %s" % item)
        for item in errors:
            print("error:   %s" % item)
        print("%d module(s), %d error(s), %d warning(s)" % (len(apps), len(errors), len(warnings)))
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
