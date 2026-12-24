#!/usr/bin/env python3
"""Inspect task for the commit-hygiene stage.

Each case is a deterministic fixture git repository plus a list of planted
history defects. The solver builds the fixture in a fresh worktree, renders its
series dump, runs the commit-hygiene skill through an opencode agent, and reads
the findings JSON it writes. Code scorers compare the findings with the planted
defects: recall of planted defects, and count of findings that match none.
"""
from __future__ import annotations

import json
import os
import subprocess
import sys
import tempfile
from pathlib import Path

from inspect_ai import Task, task
from inspect_ai.dataset import Sample
from inspect_ai.model import ModelOutput
from inspect_ai.scorer import Score, Target, mean, scorer
from inspect_ai.solver import Generate, TaskState, solver

EVALS_DIR = Path(__file__).resolve().parent
REVIEW_AGENT_DIR = EVALS_DIR.parent
REPO_ROOT = REVIEW_AGENT_DIR.parent
CASES_DIR = EVALS_DIR / "cases" / "hygiene"
SKILL_PATH = REPO_ROOT / ".agents" / "skills" / "commit-hygiene" / "SKILL.md"
SERIES_DUMP = REVIEW_AGENT_DIR / "history" / "series_dump.py"
EVAL_DATA_ROOT = REVIEW_AGENT_DIR / "data" / "evals" / "hygiene"

sys.path.insert(0, str(EVALS_DIR))
sys.path.insert(0, str(REVIEW_AGENT_DIR / "history"))
from agent_runner import run_opencode_agent  # noqa: E402
from fixtures import build_fixture  # noqa: E402
from series_dump import list_commits  # noqa: E402


def load_cases() -> list[dict]:
    cases = [json.loads(path.read_text()) for path in sorted(CASES_DIR.glob("*.json"))]
    if os.environ.get("HYGIENE_EVAL_PROBES") != "1":
        cases = [case for case in cases if not case.get("probe")]
    return cases


@solver
def hygiene_solver():
    async def solve(state: TaskState, generate: Generate) -> TaskState:
        case = state.metadata["case"]
        EVAL_DATA_ROOT.mkdir(parents=True, exist_ok=True)
        workdir = Path(tempfile.mkdtemp(prefix=f"{case['id']}-", dir=EVAL_DATA_ROOT))
        repo = workdir / "repo"
        if "fixture" in case:
            shas = build_fixture(case["fixture"], repo)
            base, head = shas[case["base_index"]], shas[case["head_index"]]
        else:
            base, head = case["git_base"], case["git_head"]
            subprocess.run(
                ["git", "worktree", "add", "--quiet", "--detach", str(repo), head],
                cwd=REPO_ROOT, check=True, capture_output=True, text=True,
            )
            shas = [base, *list_commits(repo, base, head)]
        dump = workdir / "series.txt"
        subprocess.run(
            [sys.executable, str(SERIES_DUMP), "-C", str(repo), base, head,
             "--format", "text", "-o", str(dump)],
            capture_output=True, text=True, check=True,
        )
        out = workdir / "findings.json"
        log = workdir / "agent.log"
        run_hygiene_agent(repo, dump, out, log, workdir, base, head)
        text = out.read_text() if out.exists() else ""
        state.output = ModelOutput.from_content(model="hygiene-agent", content=text)
        state.metadata["shas"] = shas
        state.metadata["workdir"] = str(workdir)
        return state
    return solve


def run_hygiene_agent(repo: Path, dump: Path, out: Path, log: Path,
                      workdir: Path, base: str, head: str) -> None:
    instruction = (
        "You are performing a commit-hygiene review. Read and follow the skill at "
        f"{SKILL_PATH} exactly.\n\n"
        f"- Worktree (the repository under review): {repo}\n"
        f"- Base: {base}\n"
        f"- Head: {head}\n"
        f"- Series dump already generated: {dump}\n"
        f"- Write the findings JSON to: {out}\n\n"
        "Do not push, fetch, or use GitHub. Write only the findings file and reply briefly."
    )
    run_opencode_agent(instruction, repo, workdir, log)
    if not out.exists():
        raise RuntimeError(f"hygiene agent did not write {out} (log: {log})")


def match_findings(findings: list[dict], expected: list[dict], shas: list[str]):
    used: set[int] = set()
    matched: list[str] = []
    for exp in expected:
        for i, finding in enumerate(findings):
            if i in used:
                continue
            try:
                commit_index = shas.index(finding.get("commit", ""))
            except ValueError:
                continue
            if commit_index not in exp["commit_indices"]:
                continue
            if exp.get("path") is not None and finding.get("path") != exp["path"]:
                continue
            body = (finding.get("body") or "").lower()
            terms = exp.get("body_any", [])
            if terms and not any(term.lower() in body for term in terms):
                continue
            used.add(i)
            matched.append(exp["kind"])
            break
    missed = [exp["kind"] for exp in expected if exp["kind"] not in matched]
    extra = [findings[i] for i in range(len(findings)) if i not in used]
    return matched, missed, extra


def parsed_findings(state: TaskState) -> tuple[list | None, str | None]:
    try:
        doc = json.loads(state.output.completion)
        findings = doc["findings"]
        if not isinstance(findings, list):
            raise ValueError("findings is not a list")
        return findings, None
    except Exception as e:
        return None, f"invalid findings JSON: {e}"


@scorer(metrics=[mean()])
def hygiene_recall():
    async def score(state: TaskState, target: Target) -> Score:
        case = state.metadata["case"]
        findings, error = parsed_findings(state)
        if findings is None:
            return Score(value=0.0, explanation=error)
        expected = case.get("expected", [])
        shas = state.metadata["shas"]
        matched, missed, _extra = match_findings(findings, expected, shas)
        recall = 1.0 if not expected else len(matched) / len(expected)
        return Score(value=recall,
                     explanation=f"matched={matched} missed={missed}")
    return score


@scorer(metrics=[mean()])
def hygiene_false_positives():
    async def score(state: TaskState, target: Target) -> Score:
        case = state.metadata["case"]
        findings, error = parsed_findings(state)
        if findings is None:
            return Score(value=0.0, explanation=error)
        expected = case.get("expected", [])
        shas = state.metadata["shas"]
        _matched, _missed, extra = match_findings(findings, expected, shas)
        bodies = [f.get("body", "")[:160] for f in extra]
        return Score(value=float(len(extra)), explanation=f"unmatched findings: {bodies}")
    return score


@task
def hygiene_eval() -> Task:
    cases = load_cases()
    return Task(
        dataset=[
            Sample(input=case["id"], target=str(len(case.get("expected", []))),
                   id=case["id"], metadata={"case": case})
            for case in cases
        ],
        solver=hygiene_solver(),
        scorer=[hygiene_recall(), hygiene_false_positives()],
    )
