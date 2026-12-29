"""檢查「程式改了，文件有沒有跟上」：程式碼比 docs/HANDOFF.md 新，就是沒跟上。

  （不加參數）  結束工作前手動執行；沒跟上時結束碼是 1。
  --staged     在 git 提交前（pre-commit）：只看這次要提交的程式碼檔案。
  --hook       Claude Code 每輪結束時（Stop hook）：同一輪只提醒一次。
"""
import json
import os
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
HANDOFF = ROOT / "docs/HANDOFF.md"
CODE_SUFFIXES = {".kt", ".kts", ".java", ".xml", ".py", ".yml", ".yaml"}
WATCH_PATHS = ("app/src", "app/build.gradle.kts", ".github/workflows")


def git_files(*git_args):
    result = subprocess.run(["git", *git_args], cwd=ROOT, capture_output=True, check=True)
    return [ROOT / name for name in result.stdout.decode("utf-8").split("\0") if name]


def uncommitted_files():
    return (
        git_files("diff", "HEAD", "--name-only", "-z")
        + git_files("ls-files", "--others", "--exclude-standard", "-z")
    )


def watched_files():
    collected = []
    for rel in WATCH_PATHS:
        target = ROOT / rel
        if target.is_file():
            collected.append(target)
        elif target.is_dir():
            collected.extend(p for p in target.rglob("*") if p.is_file())
    return collected


def is_code_file(path: Path) -> bool:
    if path.suffix not in CODE_SUFFIXES or not path.is_file():
        return False
    rel = path.relative_to(ROOT).as_posix()
    return rel.startswith("app/src/") or rel == "app/build.gradle.kts" or rel.startswith(".github/workflows/")


def newer_than_handoff(paths):
    if not HANDOFF.exists():
        return ["docs/HANDOFF.md 缺失"]
    documented = HANDOFF.stat().st_mtime
    seen = set()
    newer = []
    for path in paths:
        if path in seen or not is_code_file(path):
            continue
        seen.add(path)
        if path.stat().st_mtime > documented:
            newer.append(path.relative_to(ROOT).as_posix())
    return sorted(newer)


def problem(paths):
    changed = newer_than_handoff(paths)
    if not changed:
        return None
    names = "、".join(changed[:5]) + (f" 等 {len(changed)} 個檔案" if len(changed) > 5 else "")
    return (
        f"程式比文件新（{names}）。請更新 docs/HANDOFF.md；"
        "新增檔案、功能位置或操作方式有變時，也要更新 AGENTS.md 和 README.md。"
    )


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    mode = sys.argv[1] if len(sys.argv) > 1 else ""
    if mode == "--staged":
        if os.environ.get("SKIP_DOC_CHECK") == "1":
            return 0
        found = problem(git_files("diff", "--cached", "--name-only", "--diff-filter=ACMR", "-z"))
    else:
        if mode == "--hook" and json.loads(sys.stdin.read() or "{}").get("stop_hook_active"):
            return 0
        found = problem(uncommitted_files() + watched_files())
    if mode == "--hook":
        if found:
            print(json.dumps({"decision": "block", "reason": found}, ensure_ascii=False))
        return 0
    print(f"❌ {found}" if found else "✅ 文件有跟上程式。")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
