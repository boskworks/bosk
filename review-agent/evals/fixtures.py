#!/usr/bin/env python3
"""Deterministic synthetic git-repository fixtures for the history evals.

Each fixture is a list of commits, oldest first. The first commit is the base
of the series; the rest are the commits under evaluation. Commits are dated
in a fixed sequence so their SHAs are stable across runs and machines.

Usage as a script:
    python3 fixtures.py <name> <destination-dir>
prints the commit SHAs, one per line.
"""
from __future__ import annotations

import os
import subprocess
import sys
from pathlib import Path

CLAUDE_MD = """# Commit conventions

- Each logical change gets its own commit: one per bug fix, one per refactoring, one per feature.
- Preparatory refactorings start with `Refactor:` and must never change behaviour.
- Fixes for pre-existing bugs start with `Fix:`.
- Tests belong in the same commit as the code that motivated them.
- No commit references anything that appears in a future commit.
- If a commit introduces a bug and a later commit fixes it, squash the fix into the introducing commit.
- For multi-line commit messages, the first line ends with a period. Single-line messages do not.
"""

_BASE_FILES = {"CLAUDE.md": CLAUDE_MD}

FIXTURES: dict[str, list[dict]] = {
    "hygiene-behavior-in-refactor-1": [
        {
            "message": "Base",
            "files": {
                **_BASE_FILES,
                "widget.py": "def width(value):\n    return value\n",
            },
        },
        {
            "message": (
                "Refactor: Rename width to size.\n\n"
                "Give the helper a clearer name.\n"
            ),
            "files": {
                "widget.py": "def size(value):\n    return value * 2\n",
            },
        },
        {
            "message": (
                "Document the helper.\n\n"
                "Add a docstring to size.\n"
            ),
            "files": {
                "widget.py": (
                    "def size(value):\n"
                    '    """Return the widget size."""\n'
                    "    return value * 2\n"
                ),
            },
        },
    ],
    "hygiene-test-in-wrong-commit-1": [
        {
            "message": "Base",
            "files": {
                **_BASE_FILES,
                "greeter.py": "def render(name):\n    return name\n",
            },
        },
        {
            "message": (
                "Add greeting helper.\n\n"
                "Add greet() around render().\n"
            ),
            "files": {
                "greeter.py": (
                    "def render(name):\n"
                    "    return name\n"
                    "\n"
                    "def greet(name):\n"
                    '    return f"Hello, {render(name)}"\n'
                ),
            },
        },
        {
            "message": (
                "Add tests.\n\n"
                "Test greet().\n"
            ),
            "files": {
                "tests/test_greeter.py": (
                    "from greeter import greet\n"
                    "\n"
                    "def test_greet():\n"
                    '    assert greet("bob") == "Hello, bob"\n'
                ),
            },
        },
    ],
    "hygiene-clean-2": [
        {
            "message": "Base",
            "files": {
                **_BASE_FILES,
                "util.py": (
                    "def parse_name(raw):\n"
                    "    return raw.strip()\n"
                ),
            },
        },
        {
            "message": (
                "Fix: Handle an empty name.\n\n"
                "parse_name() returned an empty string for blank input; "
                "return None instead.\n"
            ),
            "files": {
                "util.py": (
                    "def parse_name(raw):\n"
                    "    stripped = raw.strip()\n"
                    "    return stripped or None\n"
                ),
                "tests/test_util.py": (
                    "from util import parse_name\n"
                    "\n"
                    "def test_parse_blank_name():\n"
                    '    assert parse_name("   ") is None\n'
                    "\n"
                    "def test_parse_name():\n"
                    '    assert parse_name(" bob ") == "bob"\n'
                ),
            },
        },
        {
            "message": (
                "Refactor: Rename parse_name to clean_name.\n\n"
                "No behaviour change.\n"
            ),
            "files": {
                "util.py": (
                    "def clean_name(raw):\n"
                    "    stripped = raw.strip()\n"
                    "    return stripped or None\n"
                ),
                "tests/test_util.py": (
                    "from util import clean_name\n"
                    "\n"
                    "def test_parse_blank_name():\n"
                    '    assert clean_name("   ") is None\n'
                    "\n"
                    "def test_parse_name():\n"
                    '    assert clean_name(" bob ") == "bob"\n'
                ),
            },
        },
        {
            "message": (
                "Add name normalizer.\n\n"
                "Add normalize(), which uses clean_name(), with tests.\n"
            ),
            "files": {
                "util.py": (
                    "def clean_name(raw):\n"
                    "    stripped = raw.strip()\n"
                    "    return stripped or None\n"
                    "\n"
                    "def normalize(raw):\n"
                    '    return clean_name(raw) or "unknown"\n'
                ),
                "tests/test_util.py": (
                    "from util import clean_name, normalize\n"
                    "\n"
                    "def test_parse_blank_name():\n"
                    '    assert clean_name("   ") is None\n'
                    "\n"
                    "def test_parse_name():\n"
                    '    assert clean_name(" bob ") == "bob"\n'
                    "\n"
                    "def test_normalize():\n"
                    '    assert normalize(" bob ") == "bob"\n'
                    '    assert normalize("  ") == "unknown"\n'
                ),
            },
        },
    ],
    "hygiene-clean-1": [
        {
            "message": "Base",
            "files": {
                **_BASE_FILES,
                "greeting.py": "def format_value(value):\n    return str(value)\n",
            },
        },
        {
            "message": "Refactor: Rename format_value to render.\n\nNo behaviour change.\n",
            "files": {
                "greeting.py": "def render(value):\n    return str(value)\n",
            },
        },
        {
            "message": (
                "Add greeting feature.\n\n"
                "Add greet(), which prefixes a rendered name, with tests.\n"
            ),
            "files": {
                "greeting.py": (
                    'PREFIX = "Hello, "\n'
                    "\n"
                    "def render(value):\n"
                    "    return str(value).upper()\n"
                    "\n"
                    "def greet(name):\n"
                    '    return f"{PREFIX}{render(name)}"\n'
                ),
                "tests/test_greeting.py": (
                    "from greeting import greet\n"
                    "\n"
                    "def test_greet():\n"
                    '    assert greet("bob") == "Hello, BOB"\n'
                ),
            },
        },
    ],
    "hygiene-planted-1": [
        {
            "message": "Base",
            "files": {
                **_BASE_FILES,
                "greeting.py": "def format_value(value):\n    return str(value)\n",
            },
        },
        {
            "message": (
                "Refactor: Simplify the render helper.\n\n"
                "Rename format_value to render and tidy it up.\n"
            ),
            "files": {
                "greeting.py": "def render(value):\n    return str(value).upper()\n",
            },
        },
        {
            "message": (
                "Add greeting feature.\n\n"
                "Add greet(), which prefixes a rendered name.\n"
            ),
            "files": {
                "greeting.py": (
                    "def render(value):\n"
                    "    return str(value).upper()\n"
                    "\n"
                    "def greet(name):\n"
                    '    return f"{PREFIX}{render(name)}"\n'
                    "\n"
                    "def debug_greet(name):\n"
                    '    return greet(name) + "!"\n'
                    "\n"
                ),
            },
        },
        {
            "message": (
                "Add tests.\n\n"
                "Add greeting tests and the prefix constant.\n"
            ),
            "files": {
                "greeting.py": (
                    'PREFIX = "Hello, "\n'
                    "\n"
                    "def render(value):\n"
                    "    return str(value).upper()\n"
                    "\n"
                    "def greet(name):\n"
                    '    return f"{PREFIX}{render(name)}"\n'
                    "\n"
                    "def debug_greet(name):\n"
                    '    return greet(name) + "!"\n'
                    "\n"
                ),
                "tests/test_greeting.py": (
                    "from greeting import greet\n"
                    "\n"
                    "def test_greet():\n"
                    '    assert greet("bob") == "Hello, BOB"\n'
                ),
            },
        },
        {
            "message": (
                "Fix: Correct greeting punctuation.\n\n"
                "Drop the unused debug helper and add a period.\n"
            ),
            "files": {
                "greeting.py": (
                    'PREFIX = "Hello, "\n'
                    "\n"
                    "def render(value):\n"
                    "    return str(value).upper()\n"
                    "\n"
                    "def greet(name):\n"
                    '    return f"{PREFIX}{render(name)}."\n'
                    "\n"
                ),
                "tests/test_greeting.py": (
                    "from greeting import greet\n"
                    "\n"
                    "def test_greet():\n"
                    '    assert greet("bob") == "Hello, BOB."\n'
                ),
            },
        },
    ],
}


def _git(repo: Path, env: dict[str, str], *args: str) -> str:
    result = subprocess.run(["git", *args], cwd=repo, env=env,
                            capture_output=True, text=True)
    if result.returncode != 0:
        raise RuntimeError(f"git {' '.join(args)} failed: {result.stderr.strip()}")
    return result.stdout.strip()


def build_fixture(name: str, dest: Path) -> list[str]:
    """Create the fixture repository at dest and return its commit SHAs."""
    if name not in FIXTURES:
        raise KeyError(f"unknown fixture: {name}")
    if dest.exists() and any(dest.iterdir()):
        raise FileExistsError(f"fixture destination is not empty: {dest}")
    dest.mkdir(parents=True, exist_ok=True)
    base_env = dict(os.environ)
    base_env.update({
        "GIT_CONFIG_GLOBAL": os.devnull,
        "GIT_CONFIG_SYSTEM": os.devnull,
    })
    _git(dest, base_env, "init", "--quiet", "-b", "main")
    _git(dest, base_env, "config", "user.name", "Fixture")
    _git(dest, base_env, "config", "user.email", "fixture@example.com")

    shas: list[str] = []
    for index, commit in enumerate(FIXTURES[name]):
        for rel_path, content in commit["files"].items():
            path = dest / rel_path
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content)
            _git(dest, base_env, "add", rel_path)
        stamp = f"2026-01-01T00:00:{index:02d}Z"
        env = dict(base_env)
        env.update({
            "GIT_AUTHOR_DATE": stamp,
            "GIT_COMMITTER_DATE": stamp,
        })
        result = subprocess.run(["git", "commit", "--quiet", "-F", "-"], cwd=dest, env=env,
                                input=commit["message"], capture_output=True, text=True)
        if result.returncode != 0:
            raise RuntimeError(f"commit failed: {result.stderr.strip()}")
        shas.append(_git(dest, env, "rev-parse", "HEAD"))
    return shas


def main(argv: list[str] | None = None) -> int:
    args = sys.argv[1:] if argv is None else argv
    if len(args) != 2:
        print("usage: fixtures.py <name> <destination-dir>", file=sys.stderr)
        return 2
    for sha in build_fixture(args[0], Path(args[1])):
        print(sha)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
