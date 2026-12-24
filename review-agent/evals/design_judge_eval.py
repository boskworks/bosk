#!/usr/bin/env python3
"""Calibration task for the design-feedback judge.

Runs the judge prompt on the maintainer-labelled [test review] comments with
leave-one-review-out examples: for each comment, few-shot examples come only
from different reviews, so the judge is always graded on unseen labels.
"""
from __future__ import annotations

import json
import os
import subprocess
from pathlib import Path

from inspect_ai import Task, task
from inspect_ai.dataset import Sample
from inspect_ai.model import GenerateConfig, get_model
from inspect_ai.scorer import Score, Target, mean, scorer
from inspect_ai.solver import TaskState, solver

EVALS_DIR = Path(__file__).resolve().parent
REVIEW_AGENT_DIR = EVALS_DIR.parent
REPO_ROOT = REVIEW_AGENT_DIR.parent
FEEDBACK_FILE = EVALS_DIR / "feedback" / "test-reviews-2026-12-23.json"
JUDGE_PROMPT = EVALS_DIR / "judges" / "design_feedback_judge.md"
JUDGE_MODEL = os.environ.get("DESIGN_JUDGE_MODEL", "deepseek/deepseek-flash")
# Lines of source shown around the comment; 0 means the whole file.
CONTEXT_RADIUS = int(os.environ.get("DESIGN_JUDGE_RADIUS", "0"))

_FILE_CACHE: dict[tuple[str, str], list[str]] = {}


def load_entries() -> list[dict]:
    doc = json.loads(FEEDBACK_FILE.read_text())
    entries = []
    for review in doc["rounds"]:
        for comment in review["comments"]:
            if comment["label"] == "unlabeled":
                continue
            entry = dict(comment)
            entry["review_id"] = review["review_id"]
            entries.append(entry)
    return entries


def _file_lines(commit: str, path: str) -> list[str]:
    key = (commit, path)
    if key not in _FILE_CACHE:
        result = subprocess.run(["git", "show", f"{commit}:{path}"], cwd=REPO_ROOT,
                                capture_output=True, text=True)
        _FILE_CACHE[key] = result.stdout.splitlines() if result.returncode == 0 else []
    return _FILE_CACHE[key]


def code_context(entry: dict) -> str:
    """Full source file at the reviewed commit, numbered.

    A narrow window around the anchor leaves the judge unable to verify claims
    about imports, sibling methods and conventions, which made it label valid
    comments as unclear. The files in this small labelled set are at most
    ~1,350 lines, so the whole file fits comfortably.
    """
    lines = _file_lines(entry["review_commit_id"], entry["path"])
    if not lines:
        return "(source context unavailable)"
    if CONTEXT_RADIUS <= 0:
        return "\n".join(f"{n}: {line}" for n, line in enumerate(lines, start=1))
    start = entry.get("start_line") or entry.get("line") or 1
    end = entry.get("line") or start
    lo = max(1, start - CONTEXT_RADIUS)
    hi = min(len(lines), end + CONTEXT_RADIUS)
    return "\n".join(f"{n}: {lines[n - 1]}" for n in range(lo, hi + 1))


def select_examples(entry: dict, all_entries: list[dict]) -> list[dict]:
    """Few-shot examples from other reviews: up to two per non-accepted class,
    plus up to eight accepted ones spread across PRs.

    Keeping the examples near the real class balance matters: including every
    non-accepted training example made the judge over-predict corrections.
    """
    training = [e for e in all_entries if e["review_id"] != entry["review_id"]]
    chosen_nonaccepted = []
    for label in ("accepted_with_correction", "unclear", "rejected"):
        examples = sorted((e for e in training if e["label"] == label),
                          key=lambda e: e["comment_id"])
        chosen_nonaccepted.extend(examples[:2])
    accepted = sorted((e for e in training if e["label"] == "accepted"),
                      key=lambda e: e["comment_id"])
    chosen_accepted = []
    per_pr: dict[int, int] = {}
    for e in accepted:
        if per_pr.get(e["pr"], 0) < 3:
            chosen_accepted.append(e)
            per_pr[e["pr"]] = per_pr.get(e["pr"], 0) + 1
        if len(chosen_accepted) >= 8:
            break
    return chosen_nonaccepted + chosen_accepted


def format_example(entry: dict) -> str:
    rng = (f"{entry['start_line']}-{entry['line']}" if entry.get("start_line")
           else str(entry.get("line")))
    note = f"\nMaintainer note: {entry['note']}" if entry.get("note") else ""
    return (
        f"PR #{entry['pr']}, {entry['path']}:{rng}\n"
        f"Comment: {entry['body']}{note}\n"
        f"Label: {entry['label']}"
    )


def judge_input(entry: dict, all_entries: list[dict]) -> str:
    examples = select_examples(entry, all_entries)
    examples_text = "\n\n".join(format_example(e) for e in examples)
    rng = (f"{entry['start_line']}-{entry['line']}" if entry.get("start_line")
           else str(entry.get("line")))
    sample_text = (
        f"PR #{entry['pr']}, {entry['path']}:{rng}\n"
        f"Comment: {entry['body']}\n\n"
        f"Source file at the reviewed commit (line numbers as of {entry['review_commit_id'][:9]}):\n"
        f"{code_context(entry)}"
    )
    return (
        JUDGE_PROMPT.read_text().rstrip()
        + "\n\n# Labeled examples\n\n" + examples_text
        + "\n\n# Comment to judge\n\n" + sample_text
    )


@solver
def judge_solver():
    async def solve(state: TaskState, generate) -> TaskState:
        entry = state.metadata["entry"]
        all_entries = state.metadata["all_entries"]
        prompt = judge_input(entry, all_entries)
        model = get_model(JUDGE_MODEL, config=GenerateConfig(reasoning_effort="none"))
        state.output = await model.generate(prompt)
        return state
    return solve


def parse_verdict(text: str) -> tuple[str | None, str]:
    """Return (label, reason) from the judge's completion, or (None, error)."""
    decoder = json.JSONDecoder()
    best = None
    i = 0
    while True:
        i = text.find("{", i)
        if i < 0:
            break
        try:
            obj, end = decoder.raw_decode(text, i)
            if isinstance(obj, dict) and "label" in obj:
                best = obj
            i = end
        except json.JSONDecodeError:
            i += 1
    if best is None:
        return None, "no JSON verdict found"
    return str(best.get("label")), str(best.get("reason", ""))


@scorer(metrics=[mean()])
def label_accuracy():
    async def score(state: TaskState, target: Target) -> Score:
        predicted, reason = parse_verdict(state.output.completion)
        expected = target.text
        return Score(value=1.0 if predicted == expected else 0.0,
                     explanation=f"predicted={predicted} expected={expected} reason={reason[:200]}")
    return score


@scorer(metrics=[mean()])
def attention_accuracy():
    """Binary: accepted vs needs-attention (anything not accepted)."""
    async def score(state: TaskState, target: Target) -> Score:
        predicted, _ = parse_verdict(state.output.completion)
        expected = target.text
        if predicted is None:
            return Score(value=0.0, explanation="unparseable judge output")
        pred_bin = "accepted" if predicted == "accepted" else "needs_attention"
        exp_bin = "accepted" if expected == "accepted" else "needs_attention"
        return Score(value=1.0 if pred_bin == exp_bin else 0.0,
                     explanation=f"predicted={pred_bin} expected={exp_bin}")
    return score


@task
def design_judge_eval() -> Task:
    entries = load_entries()
    return Task(
        dataset=[
            Sample(input=entry["body"], target=entry["label"], id=f"c{entry['comment_id']}",
                   metadata={"entry": entry, "all_entries": entries})
            for entry in entries
        ],
        solver=judge_solver(),
        scorer=[label_accuracy(), attention_accuracy()],
    )
