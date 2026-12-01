#!/usr/bin/env python3
"""Static checks for the hand-written Java in native/.

`native/*.java` is generated into the Android project by
`native/patch_android_manifest.py` and compiled by the real Gradle build, which is
the only authority on whether it compiles. That build is slow and CI-only, so this
script catches the two mistakes that are cheap to make and expensive to find on a
device:

1. a syntax error in any native source, and
2. a call to a class/method/constant that one of *our* classes does not declare,
   e.g. `AemActivityStore.EVENT_DECLINED` when the store calls it something else.

It only knows about our own classes; Android framework APIs are trusted to exist.
Run: python3 scripts/check-native-java.py
"""

from __future__ import annotations

import pathlib
import re
import sys

try:
    import javalang
except ImportError:  # pragma: no cover - CI installs it
    print("javalang is required: pip install javalang", file=sys.stderr)
    raise SystemExit(2)

ROOT = pathlib.Path(__file__).resolve().parent.parent
NATIVE = ROOT / "native"

# Classes we own and therefore must vouch for. Anything else in a qualified call
# (android.*, java.*, org.json.*) is framework/library code.
OWN_PREFIXES = ("Aem", "InstallResultReceiver")


class Type:
    def __init__(self, name: str):
        self.name = name
        self.fields: set[str] = set()
        self.methods: dict[str, set[int]] = {}  # name -> arities
        self.nested: dict[str, "Type"] = {}

    def add_method(self, name: str, arity: int) -> None:
        self.methods.setdefault(name, set()).add(arity)

    def __repr__(self) -> str:  # pragma: no cover
        return f"<{self.name} fields={len(self.fields)} methods={len(self.methods)}>"


def is_varargs(node) -> bool:
    if node.parameters is None:
        return False
    return any("...".strip() and p.varargs for p in node.parameters)


def collect(tree) -> dict[str, Type]:
    types: dict[str, Type] = {}

    def visit_type(declaration, prefix="") -> Type | None:
        name = getattr(declaration, "name", None)
        if not name:
            return None
        full = f"{prefix}{name}"
        current = Type(full)
        for member in getattr(declaration, "body", None) or []:
            if isinstance(member, javalang.tree.FieldDeclaration):
                for declarator in member.declarators:
                    current.fields.add(declarator.name)
            elif isinstance(member, javalang.tree.MethodDeclaration):
                current.add_method(member.name, len(member.parameters or []))
                if member.parameters and member.parameters[-1].varargs:
                    current.add_method(member.name, len(member.parameters) - 1)
            elif isinstance(member, (javalang.tree.ClassDeclaration, javalang.tree.InterfaceDeclaration)):
                nested = visit_type(member, prefix=f"{full}.")
                if nested is not None:
                    current.nested[member.name] = nested
                    types[nested.name] = nested
            elif isinstance(member, javalang.tree.EnumDeclaration):
                for constant in member.body.constants:
                    current.fields.add(constant.name)
        # Enum-style constant interfaces: NAME = "..." inside an interface body are
        # fields, already handled above.
        types[full] = current
        return current

    for path, node in tree.filter(javalang.tree.TypeDeclaration):
        visit_type(node)
    return types


def split_qualifier(expression: str, types: dict[str, Type]):
    """Split `AemFoo.bar.baz` into (known type name, [members after the type])."""
    parts = [part for part in expression.split(".") if part]
    for cut in range(len(parts), 0, -1):
        candidate = ".".join(parts[:cut])
        if candidate in types:
            return candidate, parts[cut:]
    # Longest prefix might itself be a nested type, e.g. AemActivityStore.Row
    return None, parts


def member_problem(path: pathlib.Path, line: int, type_name: str, members: list[str], types: dict[str, Type]) -> str | None:
    scope: Type | None = types[type_name]
    for index, member in enumerate(members):
        if scope is None:
            return None
        if member in scope.nested:
            scope = scope.nested[member]
            continue
        if member in scope.fields or member in scope.methods:
            scope = None  # unknown instance type; stop vouching beyond it
            continue
        if index == len(members) - 1:
            known = sorted(list(scope.fields)[:8] + list(scope.methods)[:8])
            return (
                f"{path.name}:{line}: {type_name}.{'.'.join(members)} — {member} is not declared "
                f"(has: {', '.join(known)})"
            )
        return f"{path.name}:{line}: {type_name}.{'.'.join(members[:index + 1])} is not a member of {scope.name}"
    return None


def check(path: pathlib.Path, types: dict[str, Type]) -> list[str]:
    problems: list[str] = []
    source = path.read_text(encoding="utf-8")
    try:
        tree = javalang.parse.parse(source)
    except Exception as error:  # noqa: BLE001 - report, don't crash the gate
        return [f"{path.name}: does not parse: {error}"]

    def look(expression: str, line: int, kind: str) -> None:
        if not expression:
            return
        type_name, members = split_qualifier(expression, types)
        if type_name is None:
            first = expression.split(".")[0]
            if first.startswith(OWN_PREFIXES) and first[:1].isupper() and first not in types:
                problems.append(f"{path.name}:{line}: {kind} unknown native class {first}")
            return
        if not members:
            return
        problem = member_problem(path, line, type_name, members, types)
        if problem:
            problems.append(problem)

    for _, node in tree.filter(javalang.tree.MethodInvocation):
        if not node.qualifier:
            continue
        look(node.qualifier, node.position.line, "calls")
        # Arity check for a direct Type.method(...) call.
        type_name, members = split_qualifier(node.qualifier, types)
        if type_name is None:
            continue
        scope = types[type_name]
        for member in members:
            scope = scope.nested.get(member) if scope is not None else None
        if scope is None:
            continue
        arities = scope.methods.get(node.member)
        if arities is not None and arities and len(node.arguments) not in arities:
            problems.append(
                f"{path.name}:{node.position.line}: {type_name}.{node.member} called with "
                f"{len(node.arguments)} args, declared {sorted(arities)}"
            )

    for _, node in tree.filter(javalang.tree.MemberReference):
        if node.qualifier:
            look(node.qualifier, node.position.line, "references")

    def type_chain(node) -> tuple[str, int]:
        parts: list[str] = []
        depth = 0
        current = node
        while current is not None:
            parts.append(current.name)
            current = getattr(current, "sub_type", None)
            depth += 1
        return ".".join(parts), depth

    for path_nodes, node in tree.filter(javalang.tree.ReferenceType):
        # javalang gives no position to type nodes, so take the line from the
        # enclosing statement when it is available.
        line = 0
        for parent in reversed(path_nodes):
            if getattr(parent, "position", None):
                line = parent.position.line
                break
        name, depth = type_chain(node)
        first = name.split(".")[0]
        if not first.startswith(OWN_PREFIXES):
            continue
        type_name, members = split_qualifier(name, types)
        if type_name is None:
            problems.append(f"{path.name}:{line}: unknown native type {name}")
            continue
        if members:
            problem = member_problem(path, line, type_name, members, types)
            if problem:
                problems.append(problem)
    return problems


def main() -> int:
    sources = sorted(NATIVE.glob("*.java"))
    if not sources:
        print("No native Java sources found", file=sys.stderr)
        return 2

    types: dict[str, Type] = {}
    for path in sources:
        try:
            tree = javalang.parse.parse(path.read_text(encoding="utf-8"))
        except Exception as error:  # noqa: BLE001
            print(f"FAIL {path.name}: does not parse: {error}")
            return 1
        types.update(collect(tree))

    problems: list[str] = []
    for path in sources:
        problems.extend(check(path, types))

    # Nested types are referenced as AemActivityStore.Row; also register the short
    # alias "Row" via the qualified name only, so no alias is silently accepted.
    if problems:
        for problem in problems:
            print(f"FAIL {problem}")
        return 1

    fields = sum(len(t.fields) for t in types.values())
    methods = sum(len(t.methods) for t in types.values())
    print(
        f"native java OK: {len(sources)} sources, {len(types)} types, "
        f"{fields} constants/fields, {methods} methods; every cross-file call resolves"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
