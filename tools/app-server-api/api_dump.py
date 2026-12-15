"""The app server's public API by level, checked against agent-app-server/api/agent-app-server-levels.txt.

Every public declaration of :agent-app-server, with the public members of its public classes, objects and interfaces
(overrides left out), one line each: where it is, its level, then its header with comments and line breaks taken out.
The binary API is api/agent-app-server.api, which the build's apiCheck compares as for every module; this listing says
what may use each declaration, which the binary listing cannot (its markers do not reach nested classes, default
arguments' methods or interfaces' DefaultImpls). The level is what may use it:

- host: a host app (plain public): what the host guide names and the interfaces a host may implement;
- plugin: a plugin module, which opts in (@AppServerPluginApi);
- test: another module's tests only (@InternalAppServerApi; never a module's main code).

A member has its container's level unless marked itself. A change to that surface, or to a declaration's level, fails
the check until the file is written again on purpose, so a change to what hosts see shows in review.

Usage: python3 api_dump.py [--write] [--counts] [--sources DIR]   (from anywhere; paths are relative to this file)
`./gradlew apiCheck` (and ciCheck) runs the check, `./gradlew apiDump` writes the listing again.
"""
import argparse
import difflib
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SERVER_SRC = ROOT / "agent-app-server" / "src"
DEFAULT_SOURCE_ROOTS = (
    ("common", SERVER_SRC / "commonMain" / "kotlin"),
    ("common", SERVER_SRC / "commonMain" / "java"),
    ("jvmAndAndroid", SERVER_SRC / "jvmAndAndroidMain" / "kotlin"),
    ("android", SERVER_SRC / "androidMain" / "kotlin"),
    ("android", SERVER_SRC / "androidMain" / "java"),
    ("android", SERVER_SRC / "main" / "java"),
    ("android", SERVER_SRC / "main" / "kotlin"),
    ("jvm", SERVER_SRC / "jvmMain" / "kotlin"),
    ("ios", SERVER_SRC / "iosMain" / "kotlin"),
)
DUMP = ROOT / "agent-app-server" / "api" / "agent-app-server-levels.txt"
TEST_MARK_NAMES = frozenset({"InternalAppServerApi", "cc.noharry.agent.appserver.InternalAppServerApi"})
PLUGIN_MARK_NAMES = frozenset({"AppServerPluginApi", "cc.noharry.agent.appserver.AppServerPluginApi"})
EXPERIMENTAL_MARK_NAMES = frozenset({
    "ExperimentalAppServerApi",
    "cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi",
})
REQUIRED_EXPERIMENTAL_ENTRY_POINTS = (
    "cc.noharry.agent.appserver.server.AppServer",
    "cc.noharry.agent.appserver.server.AppServerConfig",
    "cc.noharry.agent.appserver.server.CoreAppServerConfig",
    "cc.noharry.agent.appserver.server.AppServerInstance",
    "cc.noharry.agent.appserver.server.AppServerPlugin",
    "cc.noharry.agent.appserver.server.PluginDiscovery",
)
CROSS_MODULE_EXPERIMENTAL_ENTRY_POINTS = (
    ("agent-app-protocol", ROOT / "agent-app-protocol" / "src" / "commonMain" / "kotlin", (
        "cc.noharry.agent.appserver.protocol.client.ServerClient",
    )),
    ("agent-app-models", ROOT / "agent-app-models" / "src" / "commonMain" / "kotlin", (
        "cc.noharry.agent.appserver.models.CoreModelsPlugin",
    )),
    ("agent-app-models", ROOT / "agent-app-models" / "src" / "androidMain" / "kotlin", (
        "cc.noharry.agent.appserver.models.ModelsPlugin",
    )),
    ("agent-android-use", ROOT / "agent-android-use" / "src" / "main" / "kotlin", (
        "cc.noharry.agent.androiduse.appserver.AndroidUsePlugin",
    )),
)
LEVELS = ("host", "plugin", "test")
MODIFIERS = (
    r"(?:(?:public|internal|private|protected|override|abstract|open|final|const|lateinit|inline|suspend|operator|"
    r"infix|data|enum|sealed|inner|annotation|tailrec|value|companion|expect|actual|external|"
    r"fun(?=\s+interface))\s+)*"
)
ANNOTATIONS = r"((?:@[\w.:]+(?:\((?:[^()]|\([^()]*\))*\))?\s+)*)"
DECL = re.compile(r"^(\s*)" + ANNOTATIONS + "(" + MODIFIERS + r")(class|interface|object|fun|val|var|typealias|constructor)\b(.*)$")
VISIBILITY = re.compile(r"\b(public|internal|private|protected)\b")
ENUM_ENTRY = re.compile(r"^\s*([A-Z][A-Za-z0-9_]*)\s*(?:\(.*)?[,;]?\s*\{?\s*$")


def extract_annotation_names(annotation_text):
    """Returns real @Annotation names in [annotation_text], ignoring strings and annotation argument lists."""
    names, i, n, paren_depth = [], 0, len(annotation_text), 0
    while i < n:
        c = annotation_text[i]
        if annotation_text.startswith('"""', i):
            close = annotation_text.find('"""', i + 3)
            i = n if close < 0 else close + 3
        elif c in ('"', "'"):
            i += 1
            while i < n:
                if annotation_text[i] == "\\":
                    i += 2
                elif annotation_text[i] == c:
                    i += 1
                    break
                else:
                    i += 1
        elif c == "(":
            paren_depth += 1
            i += 1
        elif c == ")":
            paren_depth = max(0, paren_depth - 1)
            i += 1
        elif c == "@" and paren_depth == 0:
            m = re.match(r"@(?:[a-z]+:)?([A-Za-z_][A-Za-z0-9_.]*)", annotation_text[i:])
            if m:
                names.append(m.group(1))
                i += m.end()
            else:
                i += 1
        else:
            i += 1
    return names


def paren_delta_outside_strings(line):
    """Net '(' minus ')' count on [line], ignoring string and char literals."""
    delta, i, n = 0, 0, len(line)
    while i < n:
        c = line[i]
        if line.startswith('"""', i):
            close = line.find('"""', i + 3)
            i = n if close < 0 else close + 3
        elif c in ('"', "'"):
            i += 1
            while i < n:
                if line[i] == "\\":
                    i += 2
                elif line[i] == c:
                    i += 1
                    break
                else:
                    i += 1
        else:
            if c == "(":
                delta += 1
            elif c == ")":
                delta -= 1
            i += 1
    return delta


def level_of(annotation_text, inherited):
    """The level a declaration's own [annotation_text] gives it, else its container's ([inherited])."""
    names = set(extract_annotation_names(annotation_text))
    if names & TEST_MARK_NAMES:
        return "test"
    if (names & PLUGIN_MARK_NAMES) and inherited == "host":
        return "plugin"
    return inherited


def has_experimental_mark(annotation_text):
    return bool(set(extract_annotation_names(annotation_text)) & EXPERIMENTAL_MARK_NAMES)


class Scan:
    """Kotlin source with comments blanked ([code]) and, per character, the brace depth outside strings (None inside one
    or in a comment)."""

    def __init__(self, text):
        self.text, self.out, self.depths, self.depth, self.stack, self.i = text, [], [], 0, [], 0
        while self.i < len(text):
            top = self.stack[-1] if self.stack else None
            if top in ("line", "block"):
                self.comment(top)
            elif top in ("str", "raw"):
                self.string(top)
            else:
                self.code_char(top)
        self.code = "".join(self.out)

    def emit(self, written, depth=None, length=None):
        self.out.append(written)
        self.depths += [depth] * len(written)
        self.i += len(written) if length is None else length

    def comment(self, top):
        c = self.text[self.i]
        if top == "line" and c == "\n":
            self.stack.pop()
            self.emit(c, self.depth)
        elif top == "block" and self.text.startswith("/*", self.i):
            self.stack.append("block")
            self.emit("  ")
        elif top == "block" and self.text.startswith("*/", self.i):
            self.stack.pop()
            self.emit("  ")
        else:
            self.emit("\n" if c == "\n" else " ")

    def string(self, top):
        end = '"' if top == "str" else '"""'
        if top == "str" and self.text[self.i] == "\\":
            self.emit(self.text[self.i:self.i + 2])
        elif self.text.startswith(end, self.i):
            self.stack.pop()
            self.emit(end)
        elif self.text.startswith("${", self.i):
            self.stack.append(["tpl", 0])
            self.emit("${")
        else:
            self.emit(self.text[self.i])

    def code_char(self, top):
        text, i = self.text, self.i
        opener = next((o for o in ("//", "/*", '"""', '"') if text.startswith(o, i)), None)
        if opener:
            self.stack.append({"//": "line", "/*": "block", '"""': "raw", '"': "str"}[opener])
            self.emit(opener if opener.startswith('"') else "  ")
        elif text[i] == "'":
            m = re.match(r"'(\\.|[^\\'])+'", text[i:])
            self.emit(text[i:i + (m.end() if m else 1)])
        elif isinstance(top, list):
            if text[i] == "}" and top[1] == 0:
                self.stack.pop()
            elif text[i] in "{}":
                top[1] += 1 if text[i] == "{" else -1
            self.emit(text[i])
        else:
            self.emit(text[i], self.depth)
            self.depth += {"{": 1, "}": -1}.get(text[i], 0)


def header(code, depths, start, delegates=False):
    """The declaration starting at [start], up to its body or initializer, on one line."""
    nest, i = 0, start
    while i < len(code):
        c = code[i]
        if depths[i] is None:
            pass
        elif c in "(<[":
            nest += 1
        elif c in ")>]" and not (c == ">" and code[i - 1] == "-"):
            nest = max(0, nest - 1)
        elif nest == 0 and (c == "{" or (c == "=" and code[i - 1] not in "!<>=" and code[i + 1:i + 2] != "=")):
            break
        elif nest == 0 and delegates and c == ":":
            break
        elif nest == 0 and c == "\n":
            rest = code[i + 1:].lstrip(" ")
            if not (rest.startswith((":", ".", "where ")) or code[:i].rstrip().endswith((",", ":", "("))):
                break
        i += 1
    return re.sub(r"\s+", " ", code[start:i]).strip().rstrip(",")


def _decl_name(kind, mods, rest):
    if kind == "constructor":
        return "constructor"
    if kind == "object" and "companion" in mods:
        return "Companion"
    pat = r"\s*(?:<[^>]*>\s*)?(?:[\w.<>?, ]+\.)?(\w+)" if kind in ("fun", "val", "var") else r"\s*(\w+)"
    found = re.match(pat, rest)
    return found.group(1) if found else "?"


def _record_declaration(m, ctx, line_info, collected, seen_expect, experimental_hits):
    indent, annos, mods, kind, rest = m.groups()
    pkg, target, code, depths, owners = ctx
    offset, level, depth, parent, pending_annos = line_info
    vis = (VISIBILITY.search(mods) or [None, None])[1]
    anno_text = annos + " " + " ".join(pending_annos)
    own_level = level_of(anno_text, parent[3] if parent else "host")
    name = _decl_name(kind, mods, rest)
    visible = vis in (None, "public", "protected") and "override" not in mods
    if level == depth and parent is not None and parent[1] and visible:
        fqn_path = f"{parent[0] + '.' if parent[0] else ''}{name}"
        fqn = f"{pkg}.{fqn_path}"
        hdr = header(code, depths, offset + len(indent) + len(annos), delegates=kind == "constructor")
        is_expect, is_actual = bool(re.search(r"\bexpect\b", mods)), bool(re.search(r"\bactual\b", mods))
        if is_expect:
            seen_expect.add(fqn)
        collected.append((fqn, own_level, target, hdr, is_actual))
        experimental_hits.setdefault(fqn, []).append((target, has_experimental_mark(anno_text)))
        owners[level] = (fqn_path, kind in ("class", "interface", "object"), "enum" in mods, own_level)
    elif level == depth:
        owners[level] = (name, False, False, "host")
    for deeper in [k for k in owners if k > level]:
        del owners[deeper]


def _scan_file(path, target, collected, seen_expect, experimental_hits):
    scan = Scan(path.read_text(encoding="utf-8"))
    code, depths = scan.code, scan.depths
    pkg_match = re.search(r"^package ([\w.]+)", code, re.M)
    if not pkg_match:
        return
    ctx = (pkg_match.group(1), target, code, depths, {})
    offset, annotations, annot_parens = 0, [], 0
    for line in code.split("\n"):
        depth = depths[offset] if offset < len(depths) else None
        stripped = line.strip()
        level = (len(line) - len(line.lstrip(" "))) // 4
        parent = ctx[4].get(level - 1) if level else ("", True, False, "host")
        if depth is not None and (annot_parens > 0 or (stripped.startswith("@") and not DECL.match(line))):
            annotations.append(stripped)
            annot_parens = max(0, annot_parens + paren_delta_outside_strings(stripped))
        elif not stripped:
            pass  # Blank lines and blanked comments keep pending annotations attached to the next declaration.
        else:
            m = DECL.match(line) if depth is not None else None
            if m:
                _record_declaration(m, ctx, (offset, level, depth, parent, annotations), collected, seen_expect, experimental_hits)
            elif depth is not None and level == depth and stripped[:1].isalpha() and parent is not None:
                entry = ENUM_ENTRY.match(line) if parent[2] else None
                if entry:
                    collected.append((f"{ctx[0]}.{parent[0]}.{entry.group(1)}", parent[3], target, entry.group(1), False))
                if "{" in line:
                    ctx[4][level] = (entry.group(1) if entry else "?", False, False, "host")
                    for deeper in [k for k in ctx[4] if k > level]:
                        del ctx[4][deeper]
            annotations, annot_parens = [], 0
        offset += len(line) + 1


def scan_entries(sources=None, roots_override=None):
    if roots_override is not None:
        roots = [(t, p) for t, p in roots_override if p.is_dir()]
    elif sources is not None:
        roots = [("custom", sources)]
    else:
        roots = [(t, p) for t, p in DEFAULT_SOURCE_ROOTS if p.is_dir()]
    rows, seen_expect, collected, experimental_hits = [], set(), [], {}
    for target, root in roots:
        for path in sorted(root.rglob("*.kt")):
            _scan_file(path, target, collected, seen_expect, experimental_hits)
    for fqn, own_level, target, hdr, is_actual in collected:
        if is_actual and fqn in seen_expect:
            continue
        rows.append(f"{fqn} | {own_level} | {target} | {hdr}")
    return sorted(set(rows)), experimental_hits


def entries(sources=None):
    rows, _ = scan_entries(sources)
    return rows


def _check_required_marks(experimental_hits, required):
    problems = []
    for fqn in required:
        hits = experimental_hits.get(fqn, [])
        if not hits:
            problems.append(f"Missing required app-server entry point: {fqn}")
            continue
        for target, has_experimental in hits:
            if not has_experimental:
                problems.append(f"{fqn} ({target}) must carry @ExperimentalAppServerApi")
    return problems


def experimental_entry_point_problems(sources=None, required=REQUIRED_EXPERIMENTAL_ENTRY_POINTS, check_cross_module=None):
    """Returns problems if any required core or cross-module entry point is missing or lacks @ExperimentalAppServerApi."""
    _, experimental_hits = scan_entries(sources)
    problems = _check_required_marks(experimental_hits, required)
    include_cross = (sources is None) if check_cross_module is None else check_cross_module
    if include_cross:
        for module_name, root_dir, cross_required in CROSS_MODULE_EXPERIMENTAL_ENTRY_POINTS:
            _, mod_hits = scan_entries(roots_override=[(module_name, root_dir)])
            problems.extend(_check_required_marks(mod_hits, cross_required))
    return problems


def counts(rows):
    """How many declarations each level has, and how many of them are top-level (a type, a function, a constant)."""
    found = {level: [0, 0] for level in LEVELS}
    for row in rows:
        path, level = row.split(" | ")[:2]
        found[level][0] += 1
        rest = path.removeprefix("cc.noharry.agent.appserver.").split(".")
        found[level][1] += 1 if len(rest) == 1 or (len(rest) == 2 and rest[0][:1].islower()) else 0
    return ", ".join(f"{level} {total} ({top} top-level)" for level, (total, top) in found.items())


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--write", action="store_true", help="write the dump instead of checking it")
    parser.add_argument("--counts", action="store_true", help="print how many declarations each level has")
    parser.add_argument("--sources", type=Path, default=None, help="another copy of the module's main sources")
    args = parser.parse_args()
    rows = entries(args.sources)
    if args.counts:
        print(counts(rows))
        return 0
    exp_problems = experimental_entry_point_problems(args.sources)
    if exp_problems:
        print("[FAIL] Core app-server entry points must carry @ExperimentalAppServerApi:\n" +
              "\n".join(f"  - {problem}" for problem in exp_problems))
        return 1
    current = "\n".join(rows) + "\n"
    if args.write:
        DUMP.parent.mkdir(parents=True, exist_ok=True)
        DUMP.write_text(current, encoding="utf-8")
        print(f"[OK] Wrote {DUMP.relative_to(ROOT)}: {counts(rows)}.")
        return 0
    saved = DUMP.read_text(encoding="utf-8") if DUMP.exists() else ""
    if saved == current:
        print(f"[OK] agent-app-server's public API matches {DUMP.relative_to(ROOT)}.")
        return 0
    diff = difflib.unified_diff(saved.splitlines(), current.splitlines(), "saved", "current", lineterm="", n=0)
    print("[FAIL] agent-app-server's public API changed.\n"
          "What: declarations a host may use were added, removed or changed (below).\n"
          "Why: what hosts and plugins may use only grows on purpose.\n"
          "How: make new things `internal` (@AppServerPluginApi for what plugin modules need, @InternalAppServerApi "
          "only for what another module's tests cannot do without), or, when hosts do need it, run "
          "`./gradlew apiDump` (or `python3 tools/app-server-api/api_dump.py --write`) and commit the listing.")
    print("\n".join(list(diff)[2:200]))
    return 1


if __name__ == "__main__":
    sys.exit(main())
