"""Run the opencode agent headlessly on a worktree, isolated from GitHub."""
from __future__ import annotations

import os
import signal
import subprocess
from pathlib import Path

DEFAULT_MODEL = "deepseek/deepseek-flash"
DEFAULT_TIMEOUT = int(os.environ.get("AGENT_EVAL_TIMEOUT", "900"))


def kill_process_tree(pid: int) -> None:
    tree = [pid]
    frontier = [pid]
    while frontier:
        parent = frontier.pop()
        out = subprocess.run(["pgrep", "-P", str(parent)], capture_output=True, text=True).stdout
        for kid in out.split():
            if kid.isdigit():
                tree.append(int(kid))
                frontier.append(int(kid))
    for p in tree:
        try:
            os.killpg(os.getpgid(p), signal.SIGKILL)
        except (ProcessLookupError, PermissionError):
            pass
    for p in tree:
        try:
            os.kill(p, signal.SIGKILL)
        except ProcessLookupError:
            pass


def run_opencode_agent(instruction: str, repo: Path, workdir: Path, log: Path,
                       *, model: str | None = None, timeout: int | None = None) -> None:
    """Run `opencode run` in `repo`, with GitHub credentials blanked out."""
    model = model or os.environ.get("AGENT_EVAL_MODEL", DEFAULT_MODEL)
    timeout = timeout or DEFAULT_TIMEOUT
    empty_gh = workdir / "empty-gh-config"
    empty_gh.mkdir(parents=True, exist_ok=True)
    env = dict(os.environ)
    env["GH_TOKEN"] = ""
    env["GITHUB_TOKEN"] = ""
    env["GH_CONFIG_DIR"] = str(empty_gh)
    cmd = ["opencode", "run", "--auto", "--model", model, "--format", "json", instruction]
    with log.open("w") as f:
        proc = subprocess.Popen(cmd, env=env, stdout=f, stderr=subprocess.STDOUT,
                                start_new_session=True, cwd=repo)
        try:
            proc.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            kill_process_tree(proc.pid)
            try:
                proc.wait(timeout=30)
            except subprocess.TimeoutExpired:
                pass
            raise RuntimeError(f"agent timed out after {timeout}s (log: {log})")
    if proc.returncode != 0:
        raise RuntimeError(f"agent failed with rc {proc.returncode} (log: {log})")
