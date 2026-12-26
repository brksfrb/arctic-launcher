"""Fail if a built jar's mixin config is broken.

Usage: python mod/tools/check_mixin_jars.py JAR [JAR ...]
For every root-level *.mixins.json in each jar: it must parse as JSON, contain no
//#if/#else/#elif/#endif directive left over from a template, and every class in
its "mixins"/"client"/"server" lists (and its "plugin") must exist in the jar.
Exit code 1 on any problem. Also importable: check_jar(path) returns the problems.
"""
import json
import re
import sys
import zipfile

LISTS = ("mixins", "client", "server")
DIRECTIVE = re.compile(r"//\s*#(?:if|elif|else|endif)\b")


def check_jar(path):
    problems = []
    with zipfile.ZipFile(path) as jar:
        names = set(jar.namelist())
        configs = [n for n in names if "/" not in n and n.endswith(".mixins.json")]
        if not configs:
            return [f"{path}: no *.mixins.json in jar root"]
        for config in sorted(configs):
            text = jar.read(config).decode("utf-8")
            where = f"{path}!{config}"
            if DIRECTIVE.search(text):
                problems.append(f"{where}: unexpanded //#if/#else/#endif directive")
            try:
                data = json.loads(text)
            except ValueError as e:
                problems.append(f"{where}: invalid JSON: {e}")
                continue
            package = data.get("package", "")
            seen = set()
            for key in LISTS:
                for name in data.get(key, []):
                    if (key, name) in seen:
                        problems.append(f"{where}: duplicate entry {name} in {key}")
                    seen.add((key, name))
                    cls = f"{package}.{name}".replace(".", "/") + ".class"
                    if cls not in names:
                        problems.append(f"{where}: {key} lists {package}.{name}, missing from jar")
            plugin = data.get("plugin")
            if plugin and plugin.replace(".", "/") + ".class" not in names:
                problems.append(f"{where}: plugin {plugin} missing from jar")
    return problems


def main(paths):
    bad = [p for path in paths for p in check_jar(path)]
    for p in bad:
        print(p, file=sys.stderr)
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
