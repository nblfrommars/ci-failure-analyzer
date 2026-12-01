import os
import re
from typing import Any

import psycopg
from mcp.server.fastmcp import FastMCP


mcp = FastMCP("readonly-mcp")
REPO_PATTERN = re.compile(r"^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")
DEFAULT_DSN = "postgresql://cfa:cfa_dev_password@localhost:5432/cfa"
SHA_PATTERN = re.compile(r"[0-9a-f]{40}")
ANSI = re.compile(r"\x1b\[[0-9;?]*[ -/]*[@-~]")
PRIVATE_KEY = re.compile(r"-----BEGIN [^\n]*PRIVATE KEY-----.*?(?:-----END [^\n]*PRIVATE KEY-----|\Z)", re.DOTALL)
PRIVATE_LINE = re.compile(
    r"""^.*\b(?:authorization|cookie|password|passwd|secret|api[-_ ]?key|token|private[-_ ]?key)\b[\t "'\]]*[:=].*$""",
    re.IGNORECASE | re.MULTILINE,
)
CREDENTIAL = re.compile(
    r"(?:gh[pousr]_|github_pat_|sk-|AIza|AKIA)[a-z0-9_-]{12,}|[0-9]{7,12}:[a-z0-9_-]{30,}"
    r"|[a-z][a-z0-9+.-]*://[^/\s@]+:[^/\s@]+@",
    re.IGNORECASE,
)


def _dsn() -> str:
    return os.getenv("CFA_DB_DSN", DEFAULT_DSN)


def _connect():
    conn = psycopg.connect(_dsn(), row_factory=psycopg.rows.dict_row)
    conn.read_only = True
    return conn


def _clean_log(raw: str) -> str:
    clean = ANSI.sub("", raw).replace("\r\n", "\n").replace("\r", "\n").replace("\x00", "")
    clean = PRIVATE_KEY.sub("[redacted]", clean)
    clean = PRIVATE_LINE.sub("[redacted]", clean)
    return CREDENTIAL.sub("[redacted]", clean).strip()


def _validate_run(repo_full_name: str, run_id: int, run_attempt: int) -> None:
    if not REPO_PATTERN.fullmatch(repo_full_name):
        raise ValueError("repo_full_name phải có dạng owner/repository")
    if run_id <= 0 or run_attempt <= 0:
        raise ValueError("run_id và run_attempt phải là số dương")


@mcp.tool()
def get_build_status(
    repo_full_name: str,
    run_id: int,
    run_attempt: int = 1,
) -> dict[str, Any]:
    """Đọc trạng thái một workflow run đã được lưu trong PostgreSQL."""
    _validate_run(repo_full_name, run_id, run_attempt)
    query = """
        SELECT p.repo_full_name, r.github_run_id, r.run_attempt,
               r.status, r.conclusion, r.head_sha, r.head_branch,
               r.pull_request_number, r.received_at
          FROM pipeline_run r
          JOIN project p ON p.id = r.project_id
         WHERE p.repo_full_name = %s
           AND r.github_run_id = %s
           AND r.run_attempt = %s
    """
    with _connect() as conn:
        row = conn.execute(query, (repo_full_name, run_id, run_attempt)).fetchone()
    if row is None:
        return {"found": False, "repo_full_name": repo_full_name, "run_id": run_id}
    row["found"] = True
    for key, value in list(row.items()):
        if hasattr(value, "isoformat"):
            row[key] = value.isoformat()
    return row


@mcp.tool()
def get_logs(
    repo_full_name: str,
    run_id: int,
    run_attempt: int = 1,
    max_chars: int = 8000,
) -> dict[str, Any]:
    """Đọc log lỗi đã làm sạch của workflow run; không gọi API ghi dữ liệu."""
    _validate_run(repo_full_name, run_id, run_attempt)
    max_chars = max(500, min(max_chars, 20000))
    query = """
        SELECT j.github_job_id, j.job_name, j.failed_step,
               j.is_flaky, j.error_type, j.root_cause,
               j.key_evidence, j.cleaned_log
          FROM job_failure j
          JOIN pipeline_run r ON r.id = j.pipeline_run_id
          JOIN project p ON p.id = r.project_id
         WHERE p.repo_full_name = %s
           AND r.github_run_id = %s
           AND r.run_attempt = %s
         ORDER BY j.github_job_id
    """
    with _connect() as conn:
        rows = conn.execute(query, (repo_full_name, run_id, run_attempt)).fetchall()
    failures = []
    for row in rows:
        log = _clean_log(row.pop("cleaned_log") or "")
        for key in ("job_name", "failed_step", "root_cause", "key_evidence"):
            if isinstance(row[key], str):
                row[key] = _clean_log(row[key])
        row["log"] = log[-max_chars:]
        row["log_truncated"] = len(log) > max_chars
        failures.append(row)
    return {
        "found": bool(rows),
        "repo_full_name": repo_full_name,
        "run_id": run_id,
        "run_attempt": run_attempt,
        "failures": failures,
    }


@mcp.tool()
def get_failure_evidence(repo_full_name: str, run_id: int, run_attempt: int, head_sha: str,
                         stage: str, audit_id: int = 0, analysis_id: int = 0) -> dict[str, Any]:
    """Đọc đoạn log đã lọc cho Analyzer theo đúng repo, run, attempt và SHA. Deploy cần thêm audit ID."""
    _validate_run(repo_full_name, run_id, run_attempt)
    if not SHA_PATTERN.fullmatch(head_sha) or stage not in ("ci", "deploy") or analysis_id < 0:
        raise ValueError("SHA hoặc stage không hợp lệ")
    if stage == "deploy" and audit_id <= 0:
        raise ValueError("Thiếu audit_id cho deploy")

    context = {
        "repo_full_name": repo_full_name, "run_id": run_id, "run_attempt": run_attempt,
        "head_sha": head_sha, "stage": stage,
    }
    if stage == "deploy":
        context["audit_id"] = audit_id
    if analysis_id > 0:
        query = """
            SELECT a.evidence FROM failure_analysis a
              JOIN pipeline_run r ON r.id = a.pipeline_run_id
              JOIN project p ON p.id = r.project_id
              LEFT JOIN orchestrator_event e ON e.id = a.deploy_event_id
             WHERE a.id = %s AND p.repo_full_name = %s AND r.github_run_id = %s
               AND r.run_attempt = %s AND a.head_sha = %s AND a.stage = %s
               AND e.orchestrator_run_id IS NOT DISTINCT FROM %s
        """
        with _connect() as conn:
            row = conn.execute(query, (analysis_id, repo_full_name, run_id, run_attempt,
                                       head_sha, stage, audit_id or None)).fetchone()
        lines = row["evidence"] if row else []
        return {**context, "found": bool(lines),
                "lines": [{"line": index, "text": line} for index, line in enumerate(lines, 1)]}
    if stage == "ci":
        status = get_build_status(repo_full_name, run_id, run_attempt)
        if status.get("head_sha") != head_sha or status.get("conclusion") != "failure":
            return {**context, "found": False, "lines": []}
        failures = get_logs(repo_full_name, run_id, run_attempt, max_chars=6000)["failures"]
        logs = [failure["log"] for failure in failures[:12] if failure["log"]]
    else:
        query = """
            SELECT e.payload
              FROM orchestrator_event e
              JOIN orchestrator_run o ON o.id = e.orchestrator_run_id
              JOIN project p ON p.repo_full_name = o.repo_full_name
              JOIN pipeline_run r ON r.project_id = p.id AND r.github_run_id = o.github_run_id
                                 AND r.run_attempt = o.run_attempt
             WHERE o.id = %s AND o.repo_full_name = %s AND o.github_run_id = %s
               AND o.run_attempt = %s AND r.head_sha = %s AND e.event = 'DEPLOY_FAILED'
             ORDER BY e.id DESC LIMIT 1
        """
        with _connect() as conn:
            row = conn.execute(query, (audit_id, repo_full_name, run_id, run_attempt, head_sha)).fetchone()
        payload = (row or {}).get("payload") or {}
        output = payload.get("output", {}) if isinstance(payload, dict) else {}
        logs = [output[key] for key in ("log", "error") if isinstance(output, dict) and isinstance(output.get(key), str)]
    cleaned = _clean_log("\n".join(logs))[-6000:]
    visible = [line.strip()[:320] for line in cleaned.splitlines() if line.strip() and line.strip() != "[redacted]"][-80:]
    return {**context, "found": bool(visible),
            "lines": [{"line": index, "text": line} for index, line in enumerate(visible, 1)]}


if __name__ == "__main__":
    mcp.run()
