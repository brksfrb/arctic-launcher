"""Check the Fabric adapter's mixin hooks against Minecraft versions, without starting the game.

Usage (from anywhere, JDK on JAVA_HOME):
    python mod/versions/fabric/mixcheck.py 1.21.4 1.19.4 ...
Each version must have been compiled once (python mod/build.py <version>, or
gradlew compileJava), so its preprocessed sources and Loom's named jar exist.

Prints, per version, every hooked method, accessor, INVOKE target and
@Shadow member that doesn't exist, and every INVOKE target the hooked method
never calls, as well as mismatched @Inject callback descriptors. These can crash
the game at startup or silently do nothing. Mixins excluded from the expanded
arctic.mixins.json are skipped. Also rejects instance handlers at constructor
HEAD, which runs before super(). Exit code 1 if anything is wrong.
"""
import glob
import json
import zipfile
import os
import re
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
JAVAP = os.path.join(os.environ.get("JAVA_HOME", ""), "bin", "javap")
GRADLE_HOME = os.environ.get("GRADLE_USER_HOME", os.path.expanduser("~/.gradle"))
LOOM = os.path.join(GRADLE_HOME, "caches/fabric-loom/minecraftMaven/net/minecraft")
# Methods a mixin target inherits from classes it doesn't declare; javap -p on
# the target alone can't see them, so only these are looked up the hierarchy.
MAX_SUPERS = 6
INJECTIONS = re.compile(r"@(?:[\w.]+\.)?(?:Inject|Redirect|ModifyArg|ModifyArgs|ModifyVariable|ModifyConstant|WrapOperation|WrapWithCondition|ModifyExpressionValue)\((.*?)\)\n\s*(?://[^\n]*\n\s*)*(?:private|public|protected)([^{;]*)", re.S)
CALLBACK = "org.spongepowered.asm.mixin.injection.callback.CallbackInfo"
PRIMITIVES = dict(zip("ZBCSIJFDV", ("boolean", "byte", "char", "short", "int", "long", "float", "double", "void")))
JVM_TYPE = re.compile(r"\[*(?:L[^;]+;|[ZBCSIJFDV])")


def method_selectors(annotation, consts):
    method = re.search(r'method\s*=\s*("[^"]+"|\{[^}]+\}|\w+)', annotation)
    if method:
        value = method.group(1)
        return re.findall(r'"([^"]+)"', value) or ([consts[value]] if value in consts else [])
    return []


def constructor_head_problems(src):
    """Constructor HEAD is before super(): invoking an instance handler is illegal.

    Run on preprocessed sources so inactive version branches don't cause failures.
    This is a source guard, not a substitute for applying mixins in a real client.
    """
    consts = dict(re.findall(r'String (\w+) = "([^"]+)"', src))
    problems = []
    for ann in INJECTIONS.finditer(src):
        annotation, handler = ann.groups()
        if not any(s.split("(")[0] == "<init>" for s in method_selectors(annotation, consts)):
            continue
        if not re.search(r'@At\(\s*(?:value\s*=\s*)?"HEAD"', annotation):
            continue
        declaration = handler.split("(", 1)[0]
        if not re.search(r"\bstatic\b", declaration):
            name = declaration.split()[-1]
            problems.append(f"{name}: handler at <init> HEAD must be static (before super())")
    return problems


def jar_for(version):
    found = glob.glob(f"{LOOM}/minecraft-merged-deobf/{version}/*.jar") + glob.glob(f"{LOOM}/minecraft-merged/{version}-loom*/*.jar")
    # Legacy Fabric (1.13.2): the jar with the carried-over names, not the intermediary one next to it.
    found += [j for j in glob.glob(f"{LOOM}/minecraft-merged-legacy*/{version}-*/*.jar")
              if not os.path.basename(os.path.dirname(os.path.dirname(j))).endswith("-intermediary")]
    found = [j for j in found if not j.endswith("-sources.jar")]
    return max(found, key=os.path.getmtime) if found else None


class Jar:
    def __init__(self, path):
        self.path = path
        self.members_cache = {}
        self.code_cache = {}

    def members(self, cls):
        if cls not in self.members_cache:
            out = subprocess.run([JAVAP, "-cp", self.path, "-p", "-s", cls], capture_output=True, text=True).stdout
            self.members_cache[cls] = out
        return self.members_cache[cls]

    def hierarchy(self, cls):
        """The class and its superclasses (as far as the jar knows them)."""
        chain = [cls]
        for _ in range(MAX_SUPERS):
            head = self.members(chain[-1]).split("{", 1)[0]
            # A type parameter bound can precede the superclass (e.g. <R extends Runnable>).
            m = re.search(r"\b(?:class|interface) [\w.$]+(?:<.*>)? extends ([\w.$]+)", head)
            if not m or not m.group(1).startswith(("net.minecraft", "com.mojang")):
                break
            chain.append(m.group(1))
        return chain

    @staticmethod
    def selector_pattern(name):
        """The regular expression of a Mixin selector written /like this/ (Java source escapes undone), else None."""
        if len(name) > 2 and name.startswith("/") and name.endswith("/"):
            return name[1:-1].replace("\\\\", "\\")
        return None

    def has_member(self, cls, name):
        pattern = self.selector_pattern(name)
        if pattern is not None:
            pat = re.compile(r"[ .](?:" + pattern + r")(\(|;)")
            return any(pat.search(self.members(c)) for c in self.hierarchy(cls))
        if name == "<clinit>":
            # javap lists the static initializer as "static {};".
            return "static {};" in self.members(cls)
        if name == "<init>":
            # javap lists constructors by the class's own name.
            simple = cls.split(".")[-1].split("$")[-1]
            return re.search(r"[ .$]" + re.escape(simple) + r"\(", self.members(cls)) is not None
        pat = re.compile(r"[ .]" + re.escape(name) + r"(\(|;)")
        return any(pat.search(self.members(c)) for c in self.hierarchy(cls))

    def method_descriptors(self, cls, selector):
        name, paren, desc = selector.partition("(")
        pattern = self.selector_pattern(selector)
        simple = cls.rsplit(".", 1)[-1]
        for member, descriptor in re.findall(r"^  [^\n]*?([\w.$]+)\([^\n]*\n    descriptor: (\S+)",
                                             self.members(cls), re.M):
            member = "<init>" if member == cls or member == simple else member
            if pattern is not None:
                if pattern.fullmatch(member):
                    yield descriptor
            elif name == member and (not paren or descriptor == paren + desc):
                yield descriptor
        if name == "<clinit>" and "static {};" in self.members(cls):
            yield "()V"

    def body(self, cls, method):
        if cls not in self.code_cache:
            self.code_cache[cls] = subprocess.run([JAVAP, "-cp", self.path, "-p", "-c", cls], capture_output=True, text=True).stdout
        name = method.split("(")[0]
        desc = method[len(name):]
        # One chunk per member (they start two spaces in); an overload is told apart by its descriptor.
        out = []
        for chunk in re.split(r"\n(?=  \S)", self.code_cache[cls]):
            head = chunk.split("\n", 1)[0]
            if re.search(r"[ .]" + re.escape(name) + r"\(", head) and (not desc or ("descriptor: " + desc) in chunk):
                out.append(chunk.split("\n", 1)[1] if "\n" in chunk else "")
        return "\n".join(out)


def build_dir(version):
    """The fabric build folder holding this version's newest preprocessed sources: build.py
    compiles in worker copies (mod/build/workers/wN), a lone gradle build here."""
    roots = [HERE, os.path.join(HERE, "..", "fabric13")] + glob.glob(os.path.join(HERE, "..", "..", "build", "workers", "*", "versions", "fabric*"))
    found = [r for r in roots if os.path.isdir(os.path.join(r, "build", "preprocessed", version))]
    if not found:
        return HERE
    return max(found, key=lambda r: os.path.getmtime(os.path.join(r, "build", "preprocessed", version)))


def active_mixins(version):
    """Mixin names from this version's processed resources, or the built jar as a fallback."""
    resources = os.path.join(build_dir(version), "build", "resources", "main")
    try:
        # A Gradle project shares its processed resources between Minecraft targets.
        with open(os.path.join(resources, "fabric.mod.json"), encoding="utf-8") as f:
            covers = json.load(f).get("depends", {}).get("minecraft", [])
        if version in covers:
            with open(os.path.join(resources, "arctic.mixins.json"), encoding="utf-8") as f:
                return set(json.load(f).get("client", []))
    except (OSError, ValueError):
        pass
    jar = os.path.join(HERE, "..", "..", "dist", f"arctic-mod-{version}.jar")
    if not os.path.isfile(jar):
        return None
    try:
        with zipfile.ZipFile(jar) as z:
            return set(json.loads(z.read("arctic.mixins.json").decode("utf-8")).get("client", []))
    except (KeyError, ValueError, zipfile.BadZipFile):
        return None


def listed_without_class(version, src_dir):
    """Mixins the version's expanded arctic.mixins.json lists whose class its sources don't make (a mixin
    file wrapped in //#if for other versions, but listed for all): Mixin throws ClassNotFoundException and
    the game dies at startup ("A mod crashed on startup")."""
    missing = []
    for name in sorted(active_mixins(version) or []):
        path = os.path.join(src_dir, *name.split(".")) + ".java"
        try:
            with open(path, encoding="utf-8") as f:
                if "@Mixin(" in f.read():
                    continue
        except OSError:
            pass
        missing.append(name)
    return missing


def java_type(descriptor):
    base = descriptor.lstrip("[")
    name = base[1:-1].replace("/", ".").replace("$", ".") if base.startswith("L") else PRIMITIVES[base]
    return name.removeprefix("java.lang.") + "[]" * (len(descriptor) - len(base))


def qualified_type(name, imports):
    root, dot, rest = name.partition(".")
    return imports.get(root, root) + dot + rest


def target_class(name, imports):
    root, dot, rest = name.partition(".")
    if dot and root in imports:
        return imports[root] + "$" + rest.replace(".", "$")
    return qualified_type(name, imports)


def callback_problems(jar, cls, src, imports, consts):
    """Check @Inject's captured arguments and callback type before Mixin applies it."""
    problems = []
    for ann in INJECTIONS.finditer(src):
        if not re.match(r"@(?:[\w.]+\.)?Inject\(", ann[0]):
            continue
        annotation, handler = ann.groups()
        # Mixin can adapt a coerced argument. Check uncoerced handlers here.
        if re.search(r"@(?:[\w.]+\.)?Coerce\b", handler):
            continue
        declaration = re.sub(r"@[\w.]+(?:\([^)]*\))?\s*", "", handler)
        while re.search(r"<[^<>]*>", declaration):
            declaration = re.sub(r"<[^<>]*>", "", declaration)
        match = re.fullmatch(r"\s*(.*?)\s+([\w$]+)\s*\((.*?)\)\s*(?:throws\s+.*)?", declaration, re.S)
        if not match:
            continue
        modifiers, name, params = match.groups()
        types = [qualified_type(param.replace("...", "[]"), imports).removeprefix("java.lang.")
                 for param in re.findall(r"([\w.$]+(?:\[\]|\.\.\.)*)\s+\w+\s*(?:,|$)", params)]
        captures_locals = re.search(r"\blocals\s*=\s*LocalCapture\.CAPTURE_", annotation) or re.search(
            r"@(?:[\w.]+\.)?Local\b", handler
        )
        for selector in method_selectors(annotation, consts):
            descriptors = list(jar.method_descriptors(cls, selector))
            if not descriptors:
                continue
            for desc in descriptors:
                args, result = desc[1:].split(")")
                expected = [java_type(p) for p in JVM_TYPE.findall(args)]
                callback = CALLBACK if result == "V" else CALLBACK + "Returnable"
                prefixes = ([callback], expected + [callback])
                if modifiers.split()[-1] == "void" and any(
                    types[:len(prefix)] == prefix and (len(types) == len(prefix) or captures_locals)
                    for prefix in prefixes
                ):
                    break
            else:
                problems.append(f"{name}: incompatible @Inject descriptor for {cls}.{selector} "
                                f"(target descriptors: {', '.join(descriptors)})")
    return problems


def constant_patterns(kind, value):
    """javap -c spellings of a constant @ModifyConstant looks for (ldc comment or short opcode)."""
    if kind == "floatValue":
        number = float(value.rstrip("fF"))
        text = repr(number)
        found = [rf"// float {re.escape(text)}f\b"]
        if number in (0.0, 1.0, 2.0):
            found.append(rf"\bfconst_{int(number)}\b")
        return found
    if kind == "doubleValue":
        number = float(value.rstrip("dD"))
        found = [rf"// double {re.escape(repr(number))}d\b"]
        if number in (0.0, 1.0):
            found.append(rf"\bdconst_{int(number)}\b")
        return found
    if kind == "intValue":
        number = int(value, 0)
        found = [rf"// int {number}\b", rf"\b[bs]ipush\s+{number}\b"]
        if -1 <= number <= 5:
            found.append(r"\biconst_" + ("m1" if number < 0 else str(number)) + r"\b")
        return found
    if kind == "longValue":
        number = int(value.rstrip("lL"), 0)
        found = [rf"// long {number}l\b"]
        if number in (0, 1):
            found.append(rf"\blconst_{number}\b")
        return found
    if kind == "stringValue":
        return [rf"// String {re.escape(value.strip(chr(34)))}\s*$"]
    return []


def constant_problems(jar, cls, method, annotation):
    """@ModifyConstant whose constant the hooked method doesn't have: Mixin then changes nothing
    (silently, with require = 0), as LoadingFadeMixin did on 26.4 when the fade moved to fadeOutAnim()."""
    problems = []
    body = jar.body(cls, method)
    if not body:
        return problems
    for kind, value in re.findall(r"@Constant\(\s*(floatValue|doubleValue|intValue|longValue|stringValue)\s*=\s*(\"[^\"]*\"|[-\w.]+)", annotation):
        try:
            patterns = constant_patterns(kind, value)
        except ValueError:
            continue
        if patterns and not any(re.search(p, body, re.M) for p in patterns):
            problems.append(f"{method} has no constant {kind} = {value} (@ModifyConstant)")
    return problems


def check(version):
    jar_path = jar_for(version)
    src_dir = os.path.join(build_dir(version), "build", "preprocessed", version, "java", "com", "arcticlauncher", "mod", "mixin")
    if not jar_path or not os.path.isdir(src_dir):
        print(f"{version}: compile it first (no named jar or preprocessed sources)")
        return 1
    jar = Jar(jar_path)
    listed = active_mixins(version)
    problems = []
    for name in listed_without_class(version, src_dir):
        problems.append(f"{name}: listed in arctic.mixins.json but this version has no such class")
    for path in sorted(glob.glob(os.path.join(src_dir, "*.java"))):
        f = os.path.basename(path)
        src = open(path, encoding="utf-8").read()
        if listed is not None and f[:-5] not in listed:
            continue
        problems.extend(f"{f}: {p}" for p in constructor_head_problems(src))
        imports = {i.group(2): i.group(1) + "." + i.group(2)
                   for i in re.finditer(r"import ([\w.]*)\.(\w+);", src)}
        # "a" + "b" (kept apart so the version renames leave the name alone) is one string.
        src = re.sub(r'"\s*\+\s*"', "", src)
        consts = dict(re.findall(r'String (\w+) = "([^"]+)"', src))
        mixin = re.search(r"@Mixin\(([^)]+)\)", src)
        if mixin:
            targets = [target_class(t, imports) for t in re.findall(r"([\w.]+)\.class", mixin[1])]
            targets += re.findall(r'"((?:net\.minecraft|com\.mojang)\.[\w.$]+)"', mixin[1])
            for cls in targets:
                problems.extend(f"{f}: {p}" for p in callback_problems(jar, cls, src, imports, consts))
        m = re.search(r"@Mixin\(\s*(?:value\s*=\s*)?([\w.]+)\.class(?:,\s*priority\s*=\s*\d+)?\s*\)", src)
        # A single game class named as a string (targets = "..."): checked the same way.
        named = re.search(r'@Mixin\(\s*targets\s*=\s*"((?:net\.minecraft|com\.mojang)\.[\w.$]+)"(?:,\s*priority\s*=\s*\d+)?\s*\)', src)
        if not m and not named:
            continue
        cls = target_class(m.group(1), imports) if m else named.group(1).replace("/", ".")
        if not jar.members(cls):
            problems.append(f"{f}: target class missing {cls}")
            continue
        methods = re.findall(r'method\s*=\s*"([^"]+)"', src)
        for grp in re.findall(r"method\s*=\s*\{([^}]+)\}", src):
            methods += re.findall(r'"([^"]+)"', grp)
        for t in methods:
            name = t.split("(")[0]
            if not jar.has_member(cls, name):
                problems.append(f"{f}: method {t} missing in {cls}")
        for acc in re.findall(r'@(?:Accessor|Invoker)\("(\w+)"\)', src):
            if not jar.has_member(cls, acc):
                problems.append(f"{f}: member {acc} missing in {cls}")
        for shadow in re.finditer(r"@Shadow[^;{]*?\s(\w+)\s*(?:;|\()", src):
            if not jar.has_member(cls, shadow.group(1)):
                problems.append(f"{f}: shadow {shadow.group(1)} missing in {cls}")
        for owner, name in re.findall(r'target\s*=\s*"L([\w/$]+);([\w<>$]+)\(', src):
            if not owner.startswith(("net/minecraft", "com/mojang")):
                # Netty, LWJGL and the JDK aren't in the game jar.
                continue
            owner_cls = owner.replace("/", ".")
            if not jar.members(owner_cls):
                problems.append(f"{f}: target class missing {owner}")
            elif not jar.has_member(owner_cls, name):
                problems.append(f"{f}: target {owner}.{name} missing")
        # at = FIELD targets look like "Lowner;name:Ldesc;" (no parenthesis), see fabric F-C1.
        for owner, name in re.findall(r'target\s*=\s*"L([\w/$]+);(\w+):', src):
            if not owner.startswith(("net/minecraft", "com/mojang")):
                continue
            owner_cls = owner.replace("/", ".")
            if not jar.members(owner_cls):
                problems.append(f"{f}: target class missing {owner}")
            elif not jar.has_member(owner_cls, name):
                problems.append(f"{f}: field target {owner}.{name} missing")
        for ann in INJECTIONS.finditer(src):
            a = ann.group(1)
            mm = re.search(r'method\s*=\s*(?:"([^"]+)"|(\w+))', a)
            # @Local(argsOnly = true) needs the hooked method to take an argument of that type.
            for arg in re.findall(r"@Local\(argsOnly\s*=\s*true\)\s*(?:final\s+)?([\w.$]+)", ann.group(2)):
                if not mm:
                    break
                hooked = (mm.group(1) or consts.get(mm.group(2), "?")).split("(")[0]
                simple = arg.split(".")[-1]
                params = [p for c in jar.hierarchy(cls)
                          for p in re.findall(r"\n  [^\n]*[ .]" + re.escape(hooked) + r"\(([^)]*)\)", jar.members(c))]
                if params and not any(re.search(r"(^|[.$ ,])" + re.escape(simple) + r"($|[ ,])", p) for p in params):
                    problems.append(f"{f}: {hooked} takes no {simple} argument (@Local argsOnly)")
            if ann.group(0).startswith("@ModifyConstant(") and mm:
                hooked = mm.group(1) or consts.get(mm.group(2), "?")
                for problem in constant_problems(jar, cls, hooked, a):
                    problems.append(f"{f}: {problem}")
            tm = re.search(r'value\s*=\s*"INVOKE"[^)]*?target\s*=\s*(?:"([^"]+)"|(\w+))', a, re.S)
            if not mm or not tm:
                continue
            method = mm.group(1) or consts.get(mm.group(2), "?")
            invoke = tm.group(1) or consts.get(tm.group(2), "?")
            tn = re.match(r"L([\w/$]+);([\w<>$]+)(\(.*)", invoke)
            if not tn:
                continue
            _, name, desc = tn.groups()
            body = jar.body(cls, method)
            # javap quotes constructor names: Owner."<init>":(...)V
            called = r'"?' + re.escape(name) + r'"?:' + re.escape(desc)
            if body and not re.search(r"[./]" + called, body) and not re.search(r"Method " + called, body):
                problems.append(f"{f}: {method} never calls {name}{desc}")
    problems = list(dict.fromkeys(problems))
    for p in problems:
        print(f"{version}: {p}")
    print(f"{version}: {'OK' if not problems else str(len(problems)) + ' problem(s)'}")
    return 1 if problems else 0


def probe(version, cls, method=None):
    """Print a game class's members (javap -p) and, with a method name, that method's bytecode."""
    jar_path = jar_for(version)
    if not jar_path:
        print(f"{version}: compile it first (no named jar)")
        return 1
    jar = Jar(jar_path)
    members = jar.members(cls)
    print(members if members else f"{cls}: not in {version}")
    if method:
        for t in jar.hierarchy(cls)[:1]:
            print(f"--- {t}.{method}")
            print(jar.body(t, method))
    return 0


def main():
    versions = sys.argv[1:]
    if versions[:1] == ["--probe"]:
        sys.exit(probe(*versions[1:4]))
    if not versions:
        print(__doc__)
        sys.exit(2)
    sys.exit(max(check(v) for v in versions))


if __name__ == "__main__":
    main()
