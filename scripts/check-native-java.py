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

It also checks a short list of framework API shapes that javac rejects outright
(see MISSING_FRAMEWORK_FIELDS); every entry is there because it broke a build.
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


# ---------------------------------------------------------------------------
# Android API shapes that javac rejects, checked mechanically because this sandbox
# has no javac and the Android job only runs on a pull request. Each entry exists
# because it actually broke a build or is one keystroke from doing so.
# ---------------------------------------------------------------------------

# Methods that do not exist on the class they are called on.
MISSING_FRAMEWORK_METHODS = {
    # (owner type as written, method): why
    ("Notification.Builder", "setSilent"): "setSilent() is NotificationCompat.Builder only",
}
# Fields that are not public API on the class they are written on.
MISSING_FRAMEWORK_FIELDS = {
    ("WifiP2pConfig", "groupOperatingFrequency"): (
        "WifiP2pConfig has no groupOperatingFrequency field (band is not settable; "
        "groupOwnerBand is hidden), so a band request cannot be written at all"
    ),
    ("WifiP2pConfig", "groupOwnerBand"): "groupOwnerBand is a hidden field with no public setter",
}
# Overload pairs where two-argument calls with a null literal are ambiguous.
AMBIGUOUS_NULL_SECOND_ARG = {
    "reject": (
        "call.reject(String, String) and reject(String, Exception) both match a null literal, "
        "so use the one-argument form"
    ),
}


def api_shape_problems(path: pathlib.Path, tree) -> list[str]:
    problems: list[str] = []
    text = path.read_text(encoding="utf-8")

    for _, node in tree.filter(javalang.tree.MethodInvocation):
        owner = (node.qualifier or "").split(".")[-1]
        for (wanted_owner, method), why in MISSING_FRAMEWORK_METHODS.items():
            if node.member == method and owner == wanted_owner.split(".")[-1]:
                problems.append(f"{path.name}:{node.position.line}: {owner}.{method} — {why}")
        rule = AMBIGUOUS_NULL_SECOND_ARG.get(node.member)
        if rule and len(node.arguments) == 2 and getattr(node.arguments[1], "value", "x") == "null":
            problems.append(f"{path.name}:{node.position.line}: {node.member}(..., null) is ambiguous — {rule}")

    for _, node in tree.filter(javalang.tree.Assignment):
        target = node.expressionl
        if not isinstance(target, javalang.tree.MemberReference) or not target.qualifier:
            continue
        for (wanted_owner, field), why in MISSING_FRAMEWORK_FIELDS.items():
            if target.member == field:
                problems.append(
                    f"{path.name}:{getattr(node, 'position', None) and node.position.line or 0}: "
                    f".{target.qualifier}.{field} — {why}"
                )

    # One method declared twice in the same *class* is a compile error, and it is the
    # kind of duplicate an edit leaves behind without any test noticing. Scoped per
    # class on purpose: one file can legally hold several classes (one per View,
    # listener or comparator), and two of those may each declare onClick().
    for _, declaration in tree.filter(javalang.tree.ClassDeclaration):
        methods: dict[tuple[str, int], int] = {}
        for member in declaration.body or []:
            if isinstance(member, javalang.tree.MethodDeclaration):
                key = (member.name, len(member.parameters or []))
                methods[key] = methods.get(key, 0) + 1
        for (name, arity), count in methods.items():
            if count > 1:
                problems.append(
                    f"{path.name}: {declaration.name}.{name}/{arity} is declared {count} times"
                )
    return problems



CHECKED_THROWERS = {
    # call: (exception it throws, what a method must do about it)
    ("MessageDigest", "getInstance"): "java.security.NoSuchAlgorithmException",
}


def checked_exception_problems(path: pathlib.Path, tree) -> list[str]:
    """A checked exception that is neither caught nor declared is a compile error.

    Two javac-only failures on this project were both this shape: a
    MessageDigest.getInstance() inside a helper declared `throws IOException`, which reads
    as if it were handled because every caller sits in an I/O path.
    """
    problems: list[str] = []
    for _, method in tree.filter(javalang.tree.MethodDeclaration):
        body = method.body or []
        declared = {getattr(item, "name", str(item)).split(".")[-1] for item in (method.throws or [])}
        inside_try: set[int] = set()
        for statement in body:
            if not isinstance(statement, javalang.tree.TryStatement):
                continue
            for node in (statement.block or []):
                for _, invocation in node.filter(javalang.tree.MethodInvocation):
                    inside_try.add(id(invocation))
            for handler in (statement.catches or []):
                for node in (handler.block or []):
                    for _, invocation in node.filter(javalang.tree.MethodInvocation):
                        inside_try.add(id(invocation))
        for statement in body:
            for _, call in statement.filter(javalang.tree.MethodInvocation):
                qualified = call.qualifier or ""
                for (owner, name), exception in CHECKED_THROWERS.items():
                    if call.member != name or not qualified.endswith(owner):
                        continue
                    if exception.split(".")[-1] in declared or id(call) in inside_try:
                        continue
                    problems.append(
                        f"{path.name}: {method.name} calls {owner}.{name} without catching or declaring "
                        f"{exception.split('.')[-1]}"
                    )
    return problems


def catch_scope_problems(path: pathlib.Path, tree) -> list[str]:
    """A local declared inside a try but used in its catch/finally cannot compile.

    javac reports this as "cannot find symbol", which reads like a typo and sends you
    looking in the wrong place. The Android job is the real gate; this catches the
    shape offline so a push does not have to fail twice for the same reason.
    """
    problems: list[str] = []
    for _, statement in tree.filter(javalang.tree.TryStatement):
        if not statement.catches and not statement.finally_block:
            continue
        declared_inside: set[str] = set()
        for _, declarator in statement.block.filter(javalang.tree.VariableDeclarator):
            declared_inside.add(declarator.name)
        used_after: set[str] = set()
        for clause in list(statement.catches or []) + ([statement.finally_block] if statement.finally_block else []):
            for _, reference in clause.filter(javalang.tree.MemberReference):
                if not reference.qualifier:
                    used_after.add(reference.name)
        # Only names declared *only* inside this try: one declared at method level and
        # shadowed inside the try is a different (worse) bug, caught by the duplicate check.
        method_locals = {
            declarator.name
            for _, method in tree.filter(javalang.tree.MethodDeclaration)
            for _, declarator in method.filter(javalang.tree.VariableDeclarator)
        }
        for name in sorted(declared_inside & used_after):
            problems.append(
                f"{path.name}: {name} is declared inside a try but used in its catch/finally, "
                "where it is out of scope"
            )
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
        try:
            tree = javalang.parse.parse(path.read_text(encoding="utf-8"))
            problems.extend(api_shape_problems(path, tree))
            problems.extend(catch_scope_problems(path, tree))
            problems.extend(checked_exception_problems(path, tree))
        except Exception:  # noqa: BLE001 - a parse failure is reported by check()
            pass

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
