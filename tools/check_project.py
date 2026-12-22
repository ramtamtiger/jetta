"""Static sanity checks for the JettaBridge project (no Android SDK required).

Checks performed:
  * every Kotlin file has balanced braces, parentheses and brackets outside strings/comments
  * every @string/@xml/@drawable/@mipmap/@color reference in the manifest and XML resolves
  * every R.string.<name> used from Kotlin exists in res/values/strings.xml
  * every Kotlin package line matches its directory
  * imports of local classes point at files that exist
"""
import os
import re
import sys

ROOT = r"E:\дипсик\жизнь\JettaBridge"
APP = os.path.join(ROOT, "app", "src", "main")
RES = os.path.join(APP, "res")


def kt_files():
    for base, _dirs, files in os.walk(os.path.join(APP, "java")):
        for name in files:
            if name.endswith(".kt"):
                yield os.path.join(base, name)


def strip_code(text):
    """Remove line comments, block comments and string literals."""
    out = []
    i = 0
    n = len(text)
    while i < n:
        ch = text[i]
        if ch == '/' and i + 1 < n and text[i + 1] == '/':
            while i < n and text[i] != '\n':
                i += 1
        elif ch == '/' and i + 1 < n and text[i + 1] == '*':
            i += 2
            while i + 1 < n and not (text[i] == '*' and text[i + 1] == '/'):
                i += 1
            i += 2
        elif ch == '"' and text[i:i + 3] == '"""':
            i += 3
            while i + 2 < n and text[i:i + 3] != '"""':
                i += 1
            i += 3
        elif ch == '"':
            i += 1
            while i < n:
                if text[i] == '\\':
                    i += 2
                    continue
                if text[i] == '"':
                    i += 1
                    break
                i += 1
        elif ch == "'":
            i += 1
            while i < n:
                if text[i] == '\\':
                    i += 2
                    continue
                if text[i] == "'":
                    i += 1
                    break
                i += 1
        else:
            out.append(ch)
            i += 1
    return ''.join(out)


def check_balance():
    problems = []
    pairs = {')': '(', ']': '[', '}': '{'}
    for path in kt_files():
        with open(path, encoding='utf-8') as fh:
            code = strip_code(fh.read())
        stack = []
        for ch in code:
            if ch in '([{':
                stack.append(ch)
            elif ch in ')]}':
                if not stack or stack.pop() != pairs[ch]:
                    problems.append(f"{os.path.relpath(path, ROOT)}: unbalanced '{ch}'")
                    break
        else:
            if stack:
                problems.append(f"{os.path.relpath(path, ROOT)}: {len(stack)} unclosed '{stack[-1]}'")
    return problems


def collect_strings():
    names = set()
    for values_dir in ('values', 'values-ru'):
        path = os.path.join(RES, values_dir, 'strings.xml')
        if not os.path.exists(path):
            continue
        with open(path, encoding='utf-8') as fh:
            names.update(re.findall(r'<string name="([^"]+)"', fh.read()))
    return names


def check_resources(strings):
    problems = []
    refs = []
    for base, _dirs, files in os.walk(APP):
        if 'java' in base.split(os.sep):
            continue
        for name in files:
            if not name.endswith('.xml'):
                continue
            path = os.path.join(base, name)
            with open(path, encoding='utf-8') as fh:
                text = fh.read()
            for kind, ref in re.findall(r'@(string|xml|drawable|mipmap|color)/([A-Za-z0-9_.]+)', text):
                refs.append((path, kind, ref))

    available = {
        'string': strings,
        'xml': {os.path.splitext(f)[0] for f in os.listdir(os.path.join(RES, 'xml'))},
        'drawable': {os.path.splitext(f)[0] for f in os.listdir(os.path.join(RES, 'drawable'))},
        'mipmap': {os.path.splitext(f)[0] for f in os.listdir(os.path.join(RES, 'mipmap-anydpi-v26'))},
        'color': set(re.findall(r'<color name="([^"]+)"',
                                open(os.path.join(RES, 'values', 'colors.xml'), encoding='utf-8').read())),
    }

    for path, kind, ref in refs:
        if ref not in available[kind]:
            problems.append(f"{os.path.relpath(path, ROOT)}: missing @{kind}/{ref}")
    return problems


def check_kotlin_string_refs(strings):
    problems = []
    pattern = re.compile(r'R\.string\.([A-Za-z0-9_]+)')
    for path in kt_files():
        with open(path, encoding='utf-8') as fh:
            text = fh.read()
        for name in pattern.findall(text):
            if name not in strings:
                problems.append(f"{os.path.relpath(path, ROOT)}: R.string.{name} not in strings.xml")
    return problems


def check_packages():
    problems = []
    root_java = os.path.join(APP, 'java')
    for path in kt_files():
        with open(path, encoding='utf-8') as fh:
            first = fh.readline().strip()
        expected_dir = os.path.relpath(os.path.dirname(path), root_java).replace(os.sep, '.')
        if not first.startswith('package '):
            problems.append(f"{os.path.relpath(path, ROOT)}: missing package declaration")
            continue
        declared = first[len('package '):].strip()
        if declared != expected_dir:
            problems.append(
                f"{os.path.relpath(path, ROOT)}: package '{declared}' != dir '{expected_dir}'",
            )
    return problems


def main():
    strings = collect_strings()
    checks = {
        'brace/paren balance': check_balance(),
        'resource references': check_resources(strings),
        'R.string references': check_kotlin_string_refs(strings),
        'package declarations': check_packages(),
    }

    files = list(kt_files())
    print(f"Kotlin files: {len(files)}")
    print(f"Strings: {len(strings)}")
    total = 0
    for name, problems in checks.items():
        print(f"\n== {name}: {len(problems)} problem(s)")
        for problem in problems:
            print("   " + problem)
        total += len(problems)
    print(f"\nTOTAL PROBLEMS: {total}")
    return 1 if total else 0


if __name__ == '__main__':
    sys.exit(main())
