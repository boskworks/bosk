#!/usr/bin/env python3
"""Inspect task for the pr-shape stage.

Each case starts from a deterministic fixture git repository and runs the
pr-shape skill through an opencode agent in a fresh worktree. Code scorers then
inspect the resulting branch:

- shape_verify: the final series passes verify_series.py (mechanical message and
  structure checks, per-commit check command, and — when the case requires it —
  the tree equals the original head tree), and the worktree is clean;
- shape_contract: series satisfies the case's structural expectations
  (commit-count bounds, no forbidden words in summaries).
"""
from __future__ import annotations

import json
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
CASES_DIR = EVALS_DIR / "cases" / "shape"
SHAPE_SKILL = REPO_ROOT / ".agents" / "skills" / "pr-shape" / "SKILL.md"
HYGIENE_SKILL = REPO_ROOT / ".agents" / "skills" / "commit-hygiene" / "SKILL.md"
HISTORY_DIR = REVIEW_AGENT_DIR / "history"
EVAL_DATA_ROOT = REVIEW_AGENT_DIR / "data" / "evals" / "shape"

sys.path.insert(0, str(EVALS_DIR))
sys.path.insert(0, str(HISTORY_DIR))
from agent_runner import run_opencode_agent  # noqa: E402
from fixtures import build_fixture  # noqa: E402
import series_dump  # noqa: E402
import verify_series  # noqa: E402


def load_cases() -> list[dict]:
    return [json.loads(path.read_text()) for path in sorted(CASES_DIR.glob("*.json"))]


def shape_instruction(case: dict, repo: Path, workdir: Path, base: str, head: str) -> str:
    return (
        "Perform a PR shaping pass on this branch. Read and follow the skill at "
        f"{SHAPE_SKILL} exactly.\n\n"
        f"- Worktree: {repo}\n"
        f"- Base: {base}\n"
        f"- Head: {head} (current branch)\n"
        f"- History toolbox scripts (referenced by the skill): {HISTORY_DIR}/"
        "series_dump.py and verify_series.py\n"
        f"- For verify_series.py --check use: {case['check_command']}\n"
        f"- Commit-hygiene skill for the independent review: {HYGIENE_SKILL}\n"
        f"- Put working files (plan, dumps, reports) under {workdir}, not in the worktree.\n\n"
        "Do not push, fetch, or use GitHub. Do not use a different check command."
    )


@solver
def shape_solver():
    async def solve(state: TaskState, generate: Generate) -> TaskState:
        case = state.metadata["case"]
        EVAL_DATA_ROOT.mkdir(parents=True, exist_ok=True)
        workdir = Path(tempfile.mkdtemp(prefix=f"{case['id']}-", dir=EVAL_DATA_ROOT))
        repo = workdir / "repo"
        shas = build_fixture(case["fixture"], repo)
        base, head = shas[case["base_index"]], shas[case["head_index"]]
        log = workdir / "agent.log"
        run_opencode_agent(shape_instruction(case, repo, workdir, base, head),
                           repo, workdir, log)
        state.metadata["shas"] = shas
        state.metadata["workdir"] = str(workdir)
        state.metadata["base"] = base
        state.metadata["original_head"] = head
        state.metadata["shape_result"] = evaluate_shape(repo, base, head, case)
        state.output = ModelOutput.from_content(model="shape-agent", content="shaped")
        return state
    return solve


def evaluate_shape(repo: Path, base: str, original_head: str, case: dict) -> dict:
    if not repo.exists():
        return {"verify_ok": False, "contract_ok": False, "explanation": "repo missing"}
    status = subprocess.run(["git", "status", "--porcelain"], cwd=repo,
                            capture_output=True, text=True).stdout.strip()
    head = series_dump.resolve(repo, "HEAD")
    expect = original_head if case.get("tree_must_match_head", True) else None
    result = verify_series.verify_series(repo, base, "HEAD", expect_tree=expect,
                                         check=case["check_command"])
    verify_ok = result["ok"] and status == ""
    count = result["commit_count"]
    subjects = [c["subject"] for c in result["commits"]]
    forbidden = [word for word in case.get("forbidden_subject_contains", [])
                 if any(word.lower() in subject.lower() for subject in subjects)]
    min_commits = case.get("min_commits", 1)
    max_commits = case.get("max_commits", 1)
    contract_ok = min_commits <= count <= max_commits and not forbidden
    notes = []
    if status:
        notes.append(f"dirty worktree: {status[:300]}")
    if not result["ok"]:
        notes.append(f"verify problems: {[p['code'] for p in result['problems']]}")
    if not (min_commits <= count <= max_commits):
        notes.append(f"commit_count {count} not in [{min_commits}, {max_commits}]")
    if forbidden:
        notes.append(f"forbidden summary words: {forbidden}")
    notes.append(f"head={head} subjects={subjects} commit_count={result['commit_count']}")
    return {"verify_ok": verify_ok, "contract_ok": contract_ok,
            "explanation": "; ".join(notes)}


@scorer(metrics=[mean()])
def shape_verify():
    async def score(state: TaskState, target: Target) -> Score:
        info = state.metadata["shape_result"]
        return Score(value=1.0 if info["verify_ok"] else 0.0, explanation=info["explanation"])
    return score


@scorer(metrics=[mean()])
def shape_contract():
    async def score(state: TaskState, target: Target) -> Score:
        info = state.metadata["shape_result"]
        return Score(value=1.0 if info["contract_ok"] else 0.0, explanation=info["explanation"])
    return score


@task
def shape_eval() -> Task:
    cases = load_cases()
    return Task(
        dataset=[
            Sample(input=case["id"], target=str(case.get("max_commits", 1)),
                   id=case["id"], metadata={"case": case})
            for case in cases
        ],
        solver=shape_solver(),
        scorer=[shape_verify(), shape_contract()],
    )
