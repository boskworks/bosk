#!/usr/bin/env python3
"""Calibrate the design-feedback judge on old [review] comments labeled after
the conditional-reaction cutoff (leave-one-PR-out examples)."""
from __future__ import annotations

import json
import sys
from pathlib import Path

from inspect_ai import Task, task
from inspect_ai.dataset import Sample
from inspect_ai.scorer import Target, Score, mean, scorer
from inspect_ai.solver import TaskState, solver

EVALS_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(EVALS_DIR))
from design_judge_eval import (  # noqa: E402
    JUDGE_MODEL, code_context, format_example, parse_verdict, select_examples,
)
from inspect_ai.model import GenerateConfig, get_model  # noqa: E402

FEEDBACK_FILE = EVALS_DIR / "feedback" / "old-review-feedback-2026-12-23.json"
JUDGE_PROMPT = EVALS_DIR / "judges" / "wanted_if_true_judge.md"


def load_entries() -> list[dict]:
    doc = json.loads(FEEDBACK_FILE.read_text())
    entries = []
    for entry in doc["entries"]:
        e = dict(entry)
        e["review_id"] = f"pr-{e['pr']}"
        entries.append(e)
    return entries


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
    prompt = JUDGE_PROMPT.read_text().rstrip()
    return prompt + "\n\n# Labeled examples\n\n" + examples_text + "\n\n# Comment to judge\n\n" + sample_text


@solver
def judge_solver():
    async def solve(state: TaskState, generate) -> TaskState:
        prompt = judge_input(state.metadata["entry"], state.metadata["all_entries"])
        model = get_model(JUDGE_MODEL, config=GenerateConfig(reasoning_effort="none"))
        state.output = await model.generate(prompt)
        return state
    return solve


@scorer(metrics=[mean()])
def label_accuracy():
    async def score(state: TaskState, target: Target) -> Score:
        predicted, reason = parse_verdict(state.output.completion)
        expected = target.text
        return Score(value=1.0 if predicted == expected else 0.0,
                     explanation=f"predicted={predicted} expected={expected} reason={reason[:180]}")
    return score


@task
def old_review_judge_eval() -> Task:
    entries = load_entries()
    return Task(
        dataset=[
            Sample(input=e["body"], target=e["label"], id=f"c{e['comment_id']}",
                   metadata={"entry": e, "all_entries": entries})
            for e in entries
        ],
        solver=judge_solver(),
        scorer=[label_accuracy()],
    )
