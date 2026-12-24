#!/usr/bin/env python3
"""Inspect task for design-feedback review cases.

Each case freezes a review state: the PR snapshot at the anchor commit, the
gold findings are the maintainer's own top-level review comments written
against that commit, and the gold comments are excluded from the snapshot
(cutoff = earliest gold comment time). The solver runs the current reviewer
prompt on that state and a matcher scores how many gold findings the review
captures. A comment-count scorer tracks how many findings were produced.
"""
from __future__ import annotations

import asyncio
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
CASES_DIR = EVALS_DIR / "cases" / "review"
REVIEWER_PROMPT = Path(os.environ.get(
    "REVIEW_EVAL_PROMPT", str(REVIEW_AGENT_DIR / "review" / "reviewer.md")))
EVAL_DATA_ROOT = REVIEW_AGENT_DIR / "data" / "evals" / "review"

sys.path.insert(0, str(EVALS_DIR))
sys.path.insert(0, str(REVIEW_AGENT_DIR / "eval"))
from agent_runner import DEFAULT_MODEL, run_opencode_agent  # noqa: E402
from match_findings import extract_json, match_findings  # noqa: E402

MODEL = os.environ.get("AGENT_EVAL_MODEL", DEFAULT_MODEL)


def load_cases() -> list[dict]:
    include_holdout = os.environ.get("REVIEW_EVAL_HOLDOUT") == "1"
    cases = []
    for path in sorted(CASES_DIR.glob("*.json")):
        case = json.loads(path.read_text())
        if case.get("holdout") and not include_holdout:
            continue
        case["_case_dir"] = str(path.parent)
        cases.append(case)
    return cases


def review_instruction(case: dict, snapshot: Path, out: Path) -> str:
    return (
        "You are the review agent for PR {pr}. The repository under review is checked out "
        "in the current working directory, at the commit being reviewed. The PR's GitHub "
        "information — its title, description, the changed files, the review-time diffs, and "
        "any comments present when this review was requested — is in the snapshot at "
        "{snapshot}. The snapshot's diffs are the complete change set; do not reconstruct it "
        "from git history (no git log, merge-base, or ancestry exploration — examine the "
        "files directly in the working tree). gh is not available in this environment, so the "
        "snapshot is the only source of GitHub information; use it for the changed-file list "
        "and the diffs. Read the reviewer prompt at {prompt} and follow it exactly. Produce "
        "the review as the JSON document described in that prompt and write it to {out}. Do "
        "not post anything."
    ).format(pr=case["pr"], snapshot=snapshot, prompt=REVIEWER_PROMPT, out=out)


@solver
def review_solver():
    async def solve(state: TaskState, generate: Generate) -> TaskState:
        case = state.metadata["case"]
        EVAL_DATA_ROOT.mkdir(parents=True, exist_ok=True)
        workdir = Path(tempfile.mkdtemp(prefix=f"{case['id']}-", dir=EVAL_DATA_ROOT))
        repo = workdir / "repo"
        anchor = case["anchor"]
        subprocess.run(
            ["git", "worktree", "add", "--quiet", "--detach", str(repo), anchor],
            cwd=REPO_ROOT, check=True, capture_output=True, text=True,
        )
        snapshot_src = Path(case["_case_dir"]) / case["snapshot"]
        snapshot = workdir / "snapshot.json"
        snapshot.write_text(snapshot_src.read_text())
        out = workdir / "review.json"
        log = workdir / "agent.log"
        instruction = review_instruction(case, snapshot, out)
        await asyncio.to_thread(run_opencode_agent, instruction, repo, workdir, log)
        text = out.read_text() if out.exists() else ""
        state.output = ModelOutput.from_content(model="review-agent", content=text)
        state.metadata["workdir"] = str(workdir)
        return state
    return solve


def parsed_review(state: TaskState) -> tuple[dict | None, str | None]:
    try:
        doc = json.loads(state.output.completion)
        comments = doc.get("comments", [])
        if not isinstance(comments, list):
            return None, "comments is not a list"
        return doc, None
    except Exception:
        try:
            doc = extract_json(state.output.completion)
            if isinstance(doc, dict) and isinstance(doc.get("comments", []), list):
                return doc, None
        except Exception:
            pass
        return None, "invalid review JSON"


@scorer(metrics=[mean()])
def review_recall():
    async def score(state: TaskState, target: Target) -> Score:
        case = state.metadata["case"]
        doc, error = parsed_review(state)
        if doc is None:
            return Score(value=0.0, explanation=error or "invalid review JSON")
        comments = doc.get("comments", [])
        gold = case.get("gold", [])
        if not gold:
            return Score(value=1.0, explanation="no gold findings")
        workdir = Path(state.metadata["workdir"])
        repo = workdir / "repo"
        log = workdir / "match.log"
        matched = await asyncio.to_thread(
            match_findings, repo, MODEL, [g["body"] for g in gold], comments, log)
        matched_gold = {m.get("finding") for m in matched
                        if isinstance(m, dict) and isinstance(m.get("finding"), int)}
        recall = len(matched_gold & set(range(len(gold)))) / len(gold)
        return Score(value=recall,
                     explanation=f"matched {len(matched_gold)}/{len(gold)} gold; "
                                 f"comments={len(comments)}; matched={sorted(matched_gold)}")
    return score


@scorer(metrics=[mean()])
def review_comment_count():
    async def score(state: TaskState, target: Target) -> Score:
        doc, error = parsed_review(state)
        if doc is None:
            return Score(value=0.0, explanation=error or "invalid review JSON")
        comments = doc.get("comments", [])
        return Score(value=float(len(comments)), explanation=f"{len(comments)} comments")
    return score


@task
def review_eval() -> Task:
    cases = load_cases()
    return Task(
        dataset=[
            Sample(input=case["id"], target=str(len(case.get("gold", []))),
                   id=case["id"], metadata={"case": case})
            for case in cases
        ],
        solver=review_solver(),
        scorer=[review_recall(), review_comment_count()],
    )
