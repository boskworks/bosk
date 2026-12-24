#!/usr/bin/env python3
"""Inspect task for the design/craft reviewer prompt.

Same frozen cases and scorers as review_eval, but the prompt is
review-agent/review/craft-reviewer.md instead of reviewer.md.
"""
from __future__ import annotations

import os
from pathlib import Path

from inspect_ai import task

EVALS_DIR = Path(__file__).resolve().parent
REVIEW_AGENT_DIR = EVALS_DIR.parent
os.environ.setdefault("REVIEW_EVAL_PROMPT", str(REVIEW_AGENT_DIR / "review" / "craft-reviewer.md"))

from review_eval import review_eval as _review_eval  # noqa: E402


@task
def craft_review_eval():
    return _review_eval()


if __name__ == "__main__":
    raise SystemExit("Run with: inspect eval craft_review_eval.py --model mockllm/model")
