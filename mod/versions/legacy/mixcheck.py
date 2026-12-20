"""Check the legacy adapter's mixin hooks against one Minecraft version.

Usage: python mod/versions/legacy/mixcheck.py 1.12.2
(compile that version first: Loom caches its named jar, and the sources are
read as that build preprocessed them; JDK on JAVA_HOME). Prints hooked methods
(and their descriptors, when given), @Shadow and accessor members, mixin target
classes and INVOKE targets that don't exist in that version: each would crash
the game at startup. Exit code 1 when anything is printed as a problem
(mod/check.py runs it for the legacy targets). Hooked methods must be the
class's own (Mixin can't inject into an inherited one); other members are
looked up in the class and its superclasses; targets outside net.minecraft /
com.mojang (LWJGL, the JDK) are not checked.
"""
import glob
import os
import re
import subprocess
import sys

problems = []


def bad(message):
    print(message)
    problems.append(message)


ver = sys.argv[1]
mine = tuple(int(x) for x in ver.split("."))
if not os.environ.get("JAVA_HOME"):
    sys.exit("JAVA_HOME is not set (javap is needed)")
J = os.path.join(os.environ["JAVA_HOME"], "bin", "javap")
gradle_home = os.environ.get("GRADLE_USER_HOME", os.path.expanduser("~/.gradle"))
# Not the -sources.jar Loom's genSources leaves next to it.
JAR = [j for j in glob.glob(gradle_home + f"/caches/fabric-loom/minecraftMaven/net/minecraft/minecraft-merged-legacy-intermediary-1-v2/{ver}-*/*.jar")
       if not j.endswith("-sources.jar")][0]
cache = {}
here = os.path.dirname(os.path.abspath(__file__))
# The sources as this version compiles them (build.gradle's preprocessJava: //#if blocks resolved, 1.7.10's renames
# applied), when the build made them; else the sources themselves, filtered by active() below.
preprocessed = os.path.join(here, "build/preprocessed", ver, "java/com/arcticlauncher/legacy/mixin")
os.chdir(preprocessed if os.path.isdir(preprocessed) else os.path.join(here, "src/main/java/com/arcticlauncher/legacy/mixin"))


def members(cls):
    if cls not in cache:
        cache[cls] = subprocess.run([J, "-cp", JAR, "-p", "-s", cls], capture_output=True, text=True).stdout
    return cache[cls]


def declares(cls, name, depth=0, inherited=True):
    """Whether cls (or, with inherited, a superclass/interface the jar knows) has a member called name."""
    mem = members(cls)
    if name == "<clinit>":
        return "static {};" in mem
    if name == "<init>":
        # javap lists constructors by the class's own name.
        return re.search(r"[ .$]" + re.escape(cls.split(".")[-1].split("$")[-1]) + r"\(", mem) is not None
    if re.search(r"[ .]" + re.escape(name) + r"[(;]", mem):
        return True
    if not inherited:
        return False
    head = mem.split("{", 1)[0]
    # "public class A<T> extends B implements C, D": what follows the class name, split at the keywords.
    tail = re.sub(r"^.*?\b(?:class|interface|enum)\s+[\w.$]+(?:<[^>]*>)?\s*", "", head, flags=re.S)
    for parent in (p.strip() for p in re.split(r"\bextends\b|\bimplements\b|,", tail)):
        if depth < 6 and parent.startswith(("net.minecraft", "com.mojang")) and declares(parent, name, depth + 1):
            return True
    return False


def pairs(cls):
    """{(name, descriptor)} of cls's members, from javap -s."""
    out = set()
    last = None
    for line in members(cls).splitlines():
        line = line.strip()
        if line.startswith("descriptor:"):
            if last:
                out.add((last, line.split(":", 1)[1].strip()))
            last = None
            continue
        m = re.search(r"([\w$<>]+)\(", line)
        if m:
            name = m.group(1)
            # Constructors are listed by the class's own name.
            last = "<init>" if name == cls.split(".")[-1].split("$")[-1] or name == cls else name
        else:
            last = None
    return out


def declares_desc(cls, name, desc):
    """Whether cls itself declares the method name with exactly this descriptor."""
    return (name, desc) in pairs(cls)


def string_constants(src):
    """String constants by name, a "a" + "b" concatenation joined."""
    out = {}
    for name, value in re.findall(r'String (\w+) = ((?:"[^"]*"\s*\+?\s*)+);', src):
        out[name] = "".join(re.findall(r'"([^"]*)"', value))
    return out


def vt(s):
    return tuple(int(x) for x in s.split("."))


def active(src):
    """Source with only this version's //#if branches (simple, one level)."""
    out = []
    stack = []
    for line in src.splitlines():
        t = line.strip()
        m = re.match(r"//#(if|elif) MC (>=|<) ([\d.]+)$", t)
        if m:
            on = mine >= vt(m.group(3)) if m.group(2) == ">=" else mine < vt(m.group(3))
            if m.group(1) == "if":
                stack.append([on, on])
            else:
                stack[-1][0] = on and not stack[-1][1]
                stack[-1][1] = stack[-1][1] or on
            continue
        if t == "//#else":
            stack[-1][0] = not stack[-1][1]
            continue
        if t == "//#endif":
            stack.pop()
            continue
        if all(s[0] for s in stack):
            out.append(line)
    return "\n".join(out)


for f in sorted(glob.glob("*.java")):
    src = active(open(f, encoding="utf-8").read())
    m = re.search(r"@Mixin\(\s*(?:value\s*=\s*)?([\w.]+)\.class(?:,\s*priority\s*=\s*\d+)?\s*\)", src)
    named = re.search(r'@Mixin\(\s*targets\s*=\s*"([\w.$]+)"', src)
    if not m and named:
        # A class the source can't name (anonymous, private): only whether it exists is checked.
        if named.group(1).startswith("net.minecraft") and not members(named.group(1)):
            bad(f"{f}: CLASS MISSING {named.group(1)}")
        continue
    if not m:
        print(f"({f}: not in {ver})")
        continue
    imports = dict((i.group(2), i.group(1) + "." + i.group(2)) for i in re.finditer(r"import ((?:net\.minecraft|com\.mojang)[\w.]*)\.(\w+);", src))
    cls = imports.get(m.group(1), m.group(1))
    mem = members(cls)
    if not mem:
        bad(f"{f}: CLASS MISSING {cls}")
        continue
    consts = string_constants(src)
    targets = re.findall(r'method\s*=\s*"([^"]+)"', src)
    targets += [consts[c] for c in re.findall(r"method\s*=\s*(\w+)\s*[,)]", src) if c in consts]
    # In a {a, b} list one may be absent on purpose (an overload of another version): only the names are checked.
    grouped = []
    for grp in re.findall(r"method\s*=\s*\{([^}]+)\}", src):
        grouped += re.findall(r'"([^"]+)"', grp)
    for t in targets + grouped:
        n = t.split("(")[0]
        if not declares(cls, n, inherited=False):
            # Injectors only reach methods the class declares itself (not ones it inherits).
            bad(f"{f}: method {t} missing in {cls}")
        elif "(" in t and t not in grouped and n not in ("<init>", "<clinit>") and not declares_desc(cls, n, t[len(n):]):
            # The name is there, but not with this descriptor (an overload that changed between versions).
            bad(f"{f}: method {t} missing in {cls} (no such descriptor)")
    # Fields and methods borrowed with @Shadow must exist (a missing one fails as the mixin is applied).
    for sh in re.findall(r"@Shadow\s+(?:@Final\s+)?(?:@Mutable\s+)?(?:(?:public|protected|private|static|final|abstract)\s+)*[\w.$<>\[\], ?]+?\s+(\w+)\s*[;=(]", src):
        if not declares(cls, sh):
            bad(f"{f}: @Shadow {sh} missing in {cls}")
    for acc in re.findall(r'@Accessor\("(\w+)"\)', src):
        if not declares(cls, acc):
            bad(f"{f}: field {acc} missing in {cls}")
    # INVOKE targets: Lowner;name(desc)
    for owner, name in re.findall(r'target\s*=\s*"L([\w/$]+);([\w<>$]+)\(', src):
        if not owner.startswith(("net/minecraft", "com/mojang")):
            continue
        owner_cls = owner.replace("/", ".")
        if not members(owner_cls):
            # Libraries the game bundles (authlib...) are not in the game jar: nothing to check against.
            if owner.startswith("net/minecraft"):
                bad(f"{f}: target class missing {owner}")
        elif not declares(owner_cls, name):
            bad(f"{f}: target {owner}.{name} missing")
print("checked", ver)

# Pass 2: every INVOKE target must be called inside the hooked method.
code_cache = {}
checked_invokes = []


def code(cls):
    if cls not in code_cache:
        code_cache[cls] = subprocess.run([J, "-cp", JAR, "-p", "-c", cls], capture_output=True, text=True).stdout
    return code_cache[cls]


def body(cls, method):
    name = method.split("(")[0]
    # One chunk per member (they start two spaces in): a body can contain blank lines (switch tables).
    bodies = []
    for chunk in re.split(r"\n(?=  \S)", code(cls)):
        head = chunk.split("\n", 1)[0]
        if name == "<clinit>":
            matches = head.strip() == "static {};"
        elif name == "<init>":
            matches = re.search(r"[ .$]" + re.escape(cls.split(".")[-1].split("$")[-1]) + r"\(", head) is not None
        else:
            matches = re.search(r"[ .]" + re.escape(name) + r"\(", head) is not None
        if matches and "\n" in chunk:
            bodies.append(chunk.split("\n", 1)[1])
    return "\n".join(bodies)


for f in sorted(glob.glob("*.java")):
    src = active(open(f, encoding="utf-8").read())
    m = re.search(r"@Mixin\(\s*(?:value\s*=\s*)?([\w.]+)\.class(?:,\s*priority\s*=\s*\d+)?\s*\)", src)
    if not m:
        continue
    imports = dict((i.group(2), i.group(1) + "." + i.group(2)) for i in re.finditer(r"import ((?:net\.minecraft|com\.mojang)[\w.]*)\.(\w+);", src))
    cls = imports.get(m.group(1), m.group(1))
    consts = string_constants(src)
    for ann in re.finditer(r"@(?:Inject|Redirect|ModifyArg|ModifyArgs|ModifyVariable|ModifyConstant)\((.*?)\)\n\s*(?:private|public|protected)", src, re.S):
        a = ann.group(1)
        mm = re.search(r'method\s*=\s*(?:"([^"]+)"|(\w+))', a)
        tm = re.search(r'value\s*=\s*"INVOKE"[^)]*?target\s*=\s*(?:"([^"]+)"|(\w+))', a, re.S)
        if not mm or not tm:
            continue
        method = mm.group(1) or consts.get(mm.group(2), "?")
        target = tm.group(1) or consts.get(tm.group(2), "?")
        tn = re.match(r"L([\w/$]+);([\w<>$]+)(\(.*)", target)
        if not tn:
            continue
        _, name, desc = tn.groups()
        b = body(cls, method)
        checked_invokes.append(f"{f}:{method}->{name}")
        if not b:
            bad(f"{f}: no body for {method}")
        # javap quotes constructor names: Owner."<init>":(...)V
        elif not re.search(r'[./]"?' + re.escape(name) + r'"?:' + re.escape(desc), b) and not re.search(r'Method "?' + re.escape(name) + r'"?:' + re.escape(desc), b):
            bad(f"{f}: {method} never calls {name}{desc}")
print("invoke check done", ver, len(checked_invokes), "invokes")
sys.exit(1 if problems else 0)
