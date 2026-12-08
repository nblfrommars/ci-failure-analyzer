import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path
from typing import Any

from mcp.server.fastmcp import FastMCP


mcp = FastMCP("testgen-mcp")
PROJECT_ROOT = Path(__file__).resolve().parents[2]
TARGET_ROOT = Path(os.getenv("CI_SANDBOX_ROOT", str(PROJECT_ROOT.parent / "ci-sandbox"))).resolve()
ALLOWED_ROOT = (TARGET_ROOT / "app" / "e2e" / "tests" / "ai-generated").resolve()
MAX_OUTPUT_CHARS = 800
MAX_SPEC_PREVIEW_CHARS = 1600
STAGING_URL = re.compile(r"http://127\.0\.0\.1:([1-9][0-9]{0,4})")
PRIVATE_KEY = re.compile(r"-----BEGIN [^\n]*PRIVATE KEY-----.*?(?:-----END [^\n]*PRIVATE KEY-----|\Z)", re.DOTALL)
PRIVATE_LOG_LINE = re.compile(
    r"""^.*(?:authorization|cookie|password|passwd|secret|api[-_ ]?key|token|private[-_ ]?key)\s*["']?\s*[:=].*$""",
    re.IGNORECASE | re.MULTILINE,
)
CREDENTIAL = re.compile(
    r"(?:gh[pousr]_|github_pat_|sk-|AIza|AKIA)[a-z0-9_-]{12,}|[0-9]{7,12}:[a-z0-9_-]{30,}|https?://[^/\s@]+:[^/\s@]+@",
    re.IGNORECASE,
)
debug_log_path = os.getenv("TESTGEN_DEBUG_LOG")
DEBUG_LOG = Path(debug_log_path) if debug_log_path else None


def _debug_log(message: str) -> None:
    """Ghi log chẩn đoán ngoài stdout để không làm hỏng giao thức MCP stdio."""
    if DEBUG_LOG is None:
        return
    try:
        with DEBUG_LOG.open("a", encoding="utf-8") as handle:
            handle.write(f"{message}\n")
    except OSError:
        pass


def _allowed_test_path(relative_path: str) -> Path:
    path = (TARGET_ROOT / "app" / relative_path).resolve()
    if path.parent != ALLOWED_ROOT or path.suffix != ".ts" or path.name in {"", ".", ".."}:
        raise ValueError("Chỉ được dùng file .ts trực tiếp trong app/e2e/tests/ai-generated/")
    return path


def _existing_spec_path(relative_path: str) -> Path:
    app_root = TARGET_ROOT / "app"
    relative = Path(relative_path)
    path = app_root / relative
    test_roots = (("tests",), ("e2e", "tests"))
    if (relative.anchor or ".." in relative.parts
            or not any(relative.parts[:len(root)] == root for root in test_roots)
            or not path.name.endswith(".spec.ts") or path.resolve() != path or not path.is_file()):
        raise ValueError("Chỉ dùng spec TypeScript trong tests/ hoặc e2e/tests/ của app")
    return path


@mcp.tool()
def get_test_evidence(relative_path: str) -> dict[str, Any]:
    """Đọc đoạn đầu một spec hiện có để đối chiếu thao tác và assertion; không chạy hay sửa spec."""
    path = _existing_spec_path(relative_path)
    app_root = TARGET_ROOT / "app"
    with path.open(encoding="utf-8", errors="replace") as spec:
        source = spec.read(MAX_SPEC_PREVIEW_CHARS + 1)
    truncated = len(source) > MAX_SPEC_PREVIEW_CHARS
    if truncated:
        source = source.rpartition("\n")[0]
    preview = _clean_output(PRIVATE_KEY.sub("[redacted]", source), app_root)
    return {
        "test_path": path.relative_to(app_root).as_posix(),
        "preview": preview[:MAX_SPEC_PREVIEW_CHARS],
        "truncated": truncated or len(preview) > MAX_SPEC_PREVIEW_CHARS,
    }


@mcp.tool()
def write_test(relative_path: str, content: str) -> dict[str, Any]:
    """Ghi một test TypeScript vào đúng allowlist ai-generated; không ghi file app."""
    path = _allowed_test_path(relative_path)
    if not content.strip():
        raise ValueError("Nội dung test không được rỗng")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8", newline="\n")
    return {"ok": True, "path": str(path.relative_to(TARGET_ROOT)), "bytes": len(content.encode("utf-8"))}


@mcp.tool()
def run_tests(relative_path: str, timeout_seconds: int = 300, staging_url: str = "") -> dict[str, Any]:
    """Chạy đúng một file .spec.ts trong app mục tiêu, chỉ định bằng relative_path."""
    return _run_tests(relative_path, timeout_seconds, staging_url, verify_results=True)


def _run_tests(relative_path: str, timeout_seconds: int, staging_url: str,
               verify_results: bool = False) -> dict[str, Any]:
    _debug_log(f"START relative_path={relative_path!r} timeout_seconds={timeout_seconds} target_root={TARGET_ROOT}")
    app_root = TARGET_ROOT / "app"
    test_arg = _existing_spec_path(relative_path).relative_to(app_root).as_posix()

    if staging_url:
        match = STAGING_URL.fullmatch(staging_url)
        if not match or int(match[1]) > 65535:
            raise ValueError("URL staging phải là địa chỉ HTTP loopback với cổng hợp lệ")
    timeout_seconds = max(10, min(timeout_seconds, 600))
    node = shutil.which("node") or ("node.exe" if os.name == "nt" else "node")
    playwright_cli = app_root / "node_modules" / "playwright" / "cli.js"
    if not playwright_cli.is_file():
        raise RuntimeError("Không tìm thấy Playwright CLI trong app/node_modules/playwright/cli.js")
    artifact_dir = Path(tempfile.mkdtemp(prefix="ci-failure-testgen-"))
    test_filter = r"[\\\\/]" + r"[\\\\/]".join(map(re.escape, test_arg.split("/"))) + "$"
    command = [node, str(playwright_cli), "test", test_filter,
               "--reporter=line", "--output", str(artifact_dir)]
    with tempfile.TemporaryDirectory(prefix="cfa-playwright-config-") as directory:
        env = os.environ.copy()
        report_path = Path(directory) / "results.json"
        if verify_results:
            command[command.index("--reporter=line")] = "--reporter=line,json"
            env["PLAYWRIGHT_JSON_OUTPUT_FILE"] = str(report_path)
            env.pop("PLAYWRIGHT_JSON_ONLY_FAILURES", None)
        if staging_url:
            config = Path(directory) / "playwright.config.cjs"
            source = app_root / "playwright.config.ts"
            config.write_text(
                "const path = require('node:path');\n"
                f"const imported = require({json.dumps(source.as_posix())});\n"
                "const base = imported.default ?? imported;\n"
                f"const root = {json.dumps(app_root.as_posix())};\n"
                f"const baseURL = {json.dumps(staging_url)};\n"
                "module.exports = { ...base, webServer: undefined,\n"
                "  testDir: path.resolve(root, base.testDir ?? '.'), use: { ...base.use, baseURL },\n"
                "  projects: base.projects?.map(project => ({ ...project,\n"
                "    testDir: path.resolve(root, project.testDir ?? base.testDir ?? '.'),\n"
                "    use: { ...project.use, baseURL } })) };\n",
                encoding="utf-8",
            )
            command.extend(["--config", str(config)])
        _debug_log(f"SPAWN test_path={test_arg} staging_url={staging_url!r}")
        try:
            result = subprocess.run(command, cwd=app_root, stdin=subprocess.DEVNULL,
                                    capture_output=True, encoding="utf-8", errors="replace",
                                    timeout=timeout_seconds, check=False, env=env)
            output = result.stdout + "\n" + result.stderr
            exit_code = result.returncode
        except subprocess.TimeoutExpired as exc:
            output = (exc.stdout or b"").decode("utf-8", errors="replace")
            output += "\n" + (exc.stderr or b"").decode("utf-8", errors="replace")
            exit_code = None
        summary = {}
        if verify_results and report_path.is_file():
            report = json.loads(report_path.read_text(encoding="utf-8"))
            summary = _test_outcomes(report.get("suites", []))
    output = _clean_output(output, app_root)
    status = "timeout" if exit_code is None else "passed" if exit_code == 0 else "failed"
    if verify_results and status != "timeout":
        if status == "passed" and not summary.get("passed") or status == "failed" and not summary.get("failed"):
            status = "inconclusive"
    _debug_log(f"END status={status} test_path={test_arg}")
    response = {
        "ok": status == "passed",
        "status": status,
        "exit_code": exit_code,
        "test_path": test_arg,
        "output": output[-MAX_OUTPUT_CHARS:],
        "output_truncated": len(output) > MAX_OUTPUT_CHARS,
    }
    if staging_url:
        response["staging_url"] = staging_url
    if verify_results:
        response["failed_titles"] = summary.get("failed", [])[:8]
        response["failure_messages"] = [
            _clean_output(message, app_root)[:MAX_OUTPUT_CHARS]
            for message in summary.get("failure_messages", [])[:8]
        ]
    if status != "passed" and any(file.is_file() for file in artifact_dir.rglob("*")):
        response["artifact_ref"] = artifact_dir.name
    return response


def _clean_output(output: str, app_root: Path) -> str:
    output = re.sub(r"\x1b\[[0-9;?]*[ -/]*[@-~]", "", output).replace("\x00", "")
    output = output.replace(str(app_root) + os.sep, "").replace(app_root.as_posix() + "/", "")
    output = re.sub(r"(?m)^\s*Error Context:[^\n]*", "", output)
    output = re.sub(r"─{4,}", "─", output)
    return CREDENTIAL.sub("[redacted]", PRIVATE_LOG_LINE.sub("[redacted]", output)).strip()


def _test_outcomes(suites: list[dict[str, Any]]) -> dict[str, list[str]]:
    outcomes: dict[str, list[str]] = {"passed": [], "failed": [], "failure_messages": []}
    for suite in suites:
        nested = _test_outcomes(suite.get("suites", []))
        for kind in outcomes:
            outcomes[kind].extend(nested[kind])
        for spec in suite.get("specs", []):
            for test in spec.get("tests", []):
                results = test.get("results", [])
                if not results or test.get("expectedStatus") != "passed":
                    continue
                status = results[-1].get("status")
                if status == "passed":
                    outcomes["passed"].append(spec["title"])
                if status in ("failed", "timedOut"):
                    outcomes["failed"].append(spec["title"])
                    errors = results[-1].get("errors", [])
                    outcomes["failure_messages"].append("\n".join(error.get("message", "") for error in errors))
    return outcomes


def _verify_staging(image: str) -> None:
    result = subprocess.run(
        ["docker", "inspect", "--format", "{{.Config.Image}} {{.State.Health.Status}}", "deploy-ci-sandbox-1"],
        capture_output=True, encoding="utf-8", timeout=10, check=True,
    )
    if result.stdout.strip() != image + " healthy":
        raise RuntimeError("Staging image or health changed during heal")


if __name__ == "__main__":
    if len(sys.argv) == 5 and sys.argv[1] in ("--validate-heal", "--validate-fix"):
        _, action, spec, url, expected_image = sys.argv
        _verify_staging(expected_image)
        if not spec:
            raise ValueError("Missing Playwright spec for staged validation")
        if action == "--validate-heal":
            _allowed_test_path(spec)
        result = _run_tests(spec, 60, url, verify_results=True)
        _verify_staging(expected_image)
        result["tested_image"] = expected_image
        print(json.dumps(result, ensure_ascii=True))
    else:
        mcp.run()
