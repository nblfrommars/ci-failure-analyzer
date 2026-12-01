import json
import os
import re
import subprocess
import sys
from pathlib import Path
from typing import Any

from mcp.server.fastmcp import FastMCP


mcp = FastMCP("deploy-mcp")
PROJECT_ROOT = Path(__file__).resolve().parents[2]
COMPOSE_FILE = PROJECT_ROOT / "deploy" / "staging.yml"
STATE_FILE = PROJECT_ROOT / "deploy" / ".staging-state.json"
IMAGE_PATTERN = re.compile(r"^ghcr\.io/nblfrommars/ci-sandbox:sha-[0-9a-f]{40}$")
STAGING_HEALTH_TIMEOUT_SECONDS = 60
PRIVATE_KEY = re.compile(r"-----BEGIN [^\n]*PRIVATE KEY-----.*?(?:-----END [^\n]*PRIVATE KEY-----|\Z)", re.DOTALL)
CREDENTIAL_LINE = re.compile(
    r"""^.*\b(?:authorization|cookie|password|passwd|secret|api[-_ ]?key|token|private[-_ ]?key)\b[\t "'\]]*[:=].*$""",
    re.IGNORECASE | re.MULTILINE,
)
CREDENTIAL = re.compile(
    r"(?:gh[pousr]_|github_pat_|sk-|AIza|AKIA)[a-z0-9_-]{12,}|[0-9]{7,12}:[a-z0-9_-]{30,}"
    r"|[a-z][a-z0-9+.-]*://[^/\s@]+:[^/\s@]+@", re.IGNORECASE,
)


def _redacted_tail(raw: str) -> str:
    clean = re.sub(r"\x1b\[[0-9;?]*[ -/]*[@-~]", "", raw).replace("\r\n", "\n").replace("\r", "\n")
    clean = PRIVATE_KEY.sub("[redacted]", clean)
    clean = CREDENTIAL_LINE.sub("[redacted]", clean)
    return CREDENTIAL.sub("[redacted]", clean).strip()[-2000:]


def _deploy_failure(error: str, log: str = "") -> dict[str, Any]:
    return {"ok": False, "environment": "staging", "error": error, "log": _redacted_tail(log)}


def _run_docker(*args: str, timeout: int = 120) -> str:
    command = ["docker", "compose", "-f", str(COMPOSE_FILE), *args]
    result = subprocess.run(command, cwd=PROJECT_ROOT, capture_output=True,
                            text=True, timeout=timeout, check=False)
    output = (result.stdout + "\n" + result.stderr).strip()
    if result.returncode != 0:
        raise RuntimeError(f"Docker command failed ({result.returncode}): {_redacted_tail(output)}")
    return output[-4000:]


def _validate_staging_image(image: str) -> None:
    if not IMAGE_PATTERN.fullmatch(image):
        raise ValueError("Chỉ chấp nhận image GHCR của ci-sandbox có tag commit SHA 40 ký tự; chỉ deploy staging.")


def _read_state() -> dict[str, Any]:
    if not STATE_FILE.exists():
        return {}
    return json.loads(STATE_FILE.read_text(encoding="utf-8"))


def _write_state(state: dict[str, Any]) -> None:
    STATE_FILE.write_text(json.dumps(state, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


@mcp.tool()
def deploy(image: str) -> dict[str, Any]:
    """Pull và deploy image ci-sandbox lên staging local; chỉ thành công khi container healthy."""
    _validate_staging_image(image)
    state = _read_state()
    current = state.get("current_image")
    previous = state.get("previous_image") if current == image else current
    env = os.environ.copy()
    env["CI_SANDBOX_IMAGE"] = image
    for args in (("pull",), ("up", "--wait", "--wait-timeout", str(STAGING_HEALTH_TIMEOUT_SECONDS))):
        command = ["docker", "compose", "-f", str(COMPOSE_FILE), *args]
        try:
            result = subprocess.run(command, cwd=PROJECT_ROOT, env=env,
                                    capture_output=True, text=True, timeout=300, check=False)
        except subprocess.TimeoutExpired:
            return _deploy_failure(f"Docker Compose {args[0]} timed out after 300 seconds")
        except OSError:
            return _deploy_failure(f"Could not start Docker Compose {args[0]}")
        output = (result.stdout + "\n" + result.stderr).strip()
        if result.returncode != 0:
            if args[0] == "up":
                logs = subprocess.run(
                    ["docker", "compose", "-f", str(COMPOSE_FILE), "logs", "--no-color", "--tail=100", "ci-sandbox"],
                    cwd=PROJECT_ROOT, env=env, capture_output=True, text=True, timeout=30, check=False,
                )
                output = (output + "\n" + logs.stdout + "\n" + logs.stderr).strip()
            return _deploy_failure(f"Docker Compose {args[0]} failed ({result.returncode})", output)
    _write_state({"current_image": image, "previous_image": previous})
    try:
        published = _run_docker("port", "ci-sandbox", "80").splitlines()
    except (RuntimeError, OSError, subprocess.TimeoutExpired) as exc:
        return _deploy_failure("Could not read the published staging port",
                               str(exc) if isinstance(exc, RuntimeError) else "")
    ports = {address.rsplit(":", 1)[-1] for address in published}
    if len(ports) != 1 or not next(iter(ports)).isdigit():
        return _deploy_failure("Could not determine the published staging port")
    port = ports.pop()
    return {"ok": True, "environment": "staging", "image": image, "health": "healthy",
            "url": f"http://127.0.0.1:{port}", "previous_image": previous}


@mcp.tool()
def health_check() -> dict[str, Any]:
    """Kiểm tra trạng thái container staging qua Docker Compose."""
    return {"ok": True, "environment": "staging", "containers": _run_docker("ps", "--format", "json")}


@mcp.tool()
def rollback(expected_current_image: str = "", expected_previous_image: str = "") -> dict[str, Any]:
    """Rollback staging về image trước đó; không có thao tác production."""
    state = _read_state()
    previous = state.get("previous_image")
    if expected_current_image or expected_previous_image:
        _validate_staging_image(expected_current_image)
        _validate_staging_image(expected_previous_image)
        actual = subprocess.run(
            ["docker", "inspect", "--format", "{{.Config.Image}} {{.State.Health.Status}}", "deploy-ci-sandbox-1"],
            check=True, capture_output=True, encoding="utf-8", timeout=10,
        ).stdout.strip()
        if (state.get("current_image") == expected_previous_image
                and actual == expected_previous_image + " healthy"):
            return {"ok": True, "environment": "staging", "rolled_back_to": expected_previous_image, "health": "healthy"}
        if (expected_current_image == expected_previous_image or state.get("current_image") != expected_current_image
                or previous != expected_previous_image or actual.split(" ", 1)[0] != expected_current_image):
            raise ValueError("Staging rollback does not match the recorded images")
    if not previous:
        raise ValueError("Chưa có image trước đó để rollback staging")
    _validate_staging_image(previous)
    result = deploy(previous)
    if not result["ok"]:
        return result
    return {"ok": True, "environment": "staging", "rolled_back_to": previous, "health": result["health"]}


def _actual_staging() -> tuple[str, str]:
    output = subprocess.run(
        ["docker", "inspect", "--format", "{{.Config.Image}} {{.State.Health.Status}}", "deploy-ci-sandbox-1"],
        check=True, capture_output=True, encoding="utf-8", timeout=10,
    ).stdout.strip()
    image, health = output.split(" ", 1)
    _validate_staging_image(image)
    return image, health


def _fix_staging(action: str, candidate: str, baseline: str = "") -> dict[str, Any]:
    _validate_staging_image(candidate)
    actual, health = _actual_staging()
    state = _read_state()
    if action == "snapshot":
        if actual == candidate or state.get("current_image") != actual or health != "healthy":
            raise ValueError("Could not establish the healthy pre-fix image")
        return {"image": actual}
    _validate_staging_image(baseline)
    if actual not in (candidate, baseline) or candidate == baseline:
        raise ValueError("Staging image changed outside the fix validation")
    if action == "deploy":
        expected = (actual == baseline and state.get("current_image") == baseline and health == "healthy")
        resumed = (actual == candidate and state.get("current_image") == candidate
                   and state.get("previous_image") == baseline and health == "healthy")
        if not (expected or resumed):
            raise ValueError("Staging drifted before the fix deployment")
        return deploy(candidate)
    if action == "restore":
        if actual == baseline and state.get("current_image") == baseline and health == "healthy":
            return {"ok": True, "image": baseline, "health": health}
        if actual == candidate and state.get("current_image") == baseline:
            return deploy(baseline)
        restored = rollback(candidate, baseline)
        return {**restored, "image": restored.get("rolled_back_to")}
    raise ValueError("Unknown fix staging command")


if __name__ == "__main__":
    if len(sys.argv) in (4, 5) and sys.argv[1] == "--fix-staging":
        print(json.dumps(_fix_staging(*sys.argv[2:]), ensure_ascii=True))
    else:
        mcp.run()
