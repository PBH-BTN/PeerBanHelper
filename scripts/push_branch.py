#!/usr/bin/env python3
"""Push the PeerBanHelper-Go directory to a dedicated GitHub branch safely.

Authentication uses the GITHUB_TOKEN environment variable via an ephemeral
GIT_ASKPASS helper so the token is never written to .git/config or shell logs.
"""

from __future__ import annotations

import argparse
import os
import stat
import subprocess
import sys
import tempfile
from pathlib import Path


def run(cmd: list[str], cwd: Path, env: dict[str, str] | None = None, check: bool = True) -> subprocess.CompletedProcess[str]:
    return subprocess.run(cmd, cwd=str(cwd), env=env, text=True, capture_output=True, check=check)


def main() -> int:
    parser = argparse.ArgumentParser(description="Push peerbanhelper-go to a dedicated GitHub branch.")
    parser.add_argument("--repo", default="PBH-BTN/PeerBanHelper", help="GitHub owner/repo (default: PBH-BTN/PeerBanHelper)")
    parser.add_argument("--branch", default="golang-migration", help="Target branch name (default: golang-migration)")
    parser.add_argument("--message", default="feat(go): PeerBanHelper Go migration with CI and >=96% coverage", help="Git commit message")
    parser.add_argument("--author-name", default="PBH-Go-Migration", help="Git author/committer name")
    parser.add_argument("--author-email", default="pbh-go@users.noreply.github.com", help="Git author/committer email")
    parser.add_argument("--force", action="store_true", help="Force-push the branch")
    args = parser.parse_args()

    token = os.environ.get("GITHUB_TOKEN", "").strip()
    if not token:
        print("ERROR: GITHUB_TOKEN environment variable is required.", file=sys.stderr)
        return 1

    repo_root = Path(__file__).resolve().parent.parent
    remote_url = f"https://github.com/{args.repo}.git"

    if not (repo_root / ".git").exists():
        run(["git", "init"], cwd=repo_root)

    run(["git", "config", "user.name", args.author_name], cwd=repo_root)
    run(["git", "config", "user.email", args.author_email], cwd=repo_root)

    # Ensure target branch is active
    cur = run(["git", "rev-parse", "--abbrev-ref", "HEAD"], cwd=repo_root, check=False)
    if cur.returncode != 0 or cur.stdout.strip() != args.branch:
        chk = run(["git", "checkout", "-B", args.branch], cwd=repo_root, check=False)
        if chk.returncode != 0:
            run(["git", "checkout", "--orphan", args.branch], cwd=repo_root)

    # Configure clean token-free remote URL
    rem = run(["git", "remote", "get-url", "origin"], cwd=repo_root, check=False)
    if rem.returncode == 0:
        run(["git", "remote", "set-url", "origin", remote_url], cwd=repo_root)
    else:
        run(["git", "remote", "add", "origin", remote_url], cwd=repo_root)

    # Stage and commit if there are changes
    run(["git", "add", "-A"], cwd=repo_root)
    status = run(["git", "status", "--porcelain"], cwd=repo_root)
    if status.stdout.strip():
        run(["git", "commit", "-m", args.message], cwd=repo_root)
        print(f"Committed changes on branch '{args.branch}'.")
    else:
        print(f"No new changes to commit on branch '{args.branch}'.")

    # Push using ephemeral GIT_ASKPASS script (token never written to .git/config)
    fd, askpass_path = tempfile.mkstemp(prefix="pbh_askpass_", suffix=".sh")
    try:
        with os.fdopen(fd, "w") as f:
            f.write("#!/bin/sh\n")
            f.write('case "$1" in\n')
            f.write('  *Username*) echo "x-access-token" ;;\n')
            f.write('  *) printf "%s\\n" "$PBH_PUSH_TOKEN" ;;\n')
            f.write("esac\n")
        os.chmod(askpass_path, stat.S_IRUSR | stat.S_IWUSR | stat.S_IXUSR)

        push_env = os.environ.copy()
        push_env["GIT_ASKPASS"] = askpass_path
        push_env["GIT_TERMINAL_PROMPT"] = "0"
        push_env["PBH_PUSH_TOKEN"] = token

        push_cmd = ["git", "push", "-u", "origin", args.branch]
        if args.force:
            push_cmd.insert(2, "--force-with-lease")
            # Fallback to --force for brand-new orphan histories when remote exists
            res = run(push_cmd, cwd=repo_root, env=push_env, check=False)
            if res.returncode != 0:
                res = run(["git", "push", "-u", "--force", "origin", args.branch], cwd=repo_root, env=push_env, check=False)
        else:
            res = run(push_cmd, cwd=repo_root, env=push_env, check=False)

        if res.returncode != 0:
            print("Push failed:", res.stderr.strip(), file=sys.stderr)
            return res.returncode

        head_sha = run(["git", "rev-parse", "--short", "HEAD"], cwd=repo_root).stdout.strip()
        print(f"Successfully pushed {head_sha} to https://github.com/{args.repo}/tree/{args.branch}")
        return 0
    finally:
        if os.path.exists(askpass_path):
            os.remove(askpass_path)


if __name__ == "__main__":
    raise SystemExit(main())
