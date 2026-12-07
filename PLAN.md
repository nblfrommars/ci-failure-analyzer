# Kế hoạch hoàn thiện CI Failure Analyzer

> Cập nhật phạm vi và kế hoạch nghiệm thu: 2026-12-04
> Nguồn yêu cầu: `AGENTS.md` và đối chiếu code hiện tại của repo này.
> Checklist triển khai scope mới nằm ở mục [Phạm vi đã chốt và tiêu chí nghiệm thu](#phạm-vi-đã-chốt-và-tiêu-chí-nghiệm-thu--2026-11-30). Các mốc chạy thật được ghi theo ngày kiểm thử.

## 1. Mục tiêu cuối cùng

- [x] Có demo multi-agent CI/CD với Deploy, Test, Triage và Analyzer. CFA gửi cảnh báo và trả thống kê bằng `/failure_stats`. Xem [DEMO.md](DEMO.md).
- [x] Có cấu hình profile LLM `cloud`/`local`. Luồng demo đã nghiệm thu dùng Gemini API theo D16.
- [ ] Chốt profile dùng khi bảo vệ theo D10. Kiểm thử lại tool calling và toàn luồng Ollama khi có môi trường phù hợp.
- [x] Orchestrator Spring Boot điều phối các bước bằng state machine và ghi audit.
- [x] Có đủ bằng chứng cho ba nhánh demo: pass (audit `74`), `APP_BUG` (audit `57`) và `STALE_TEST` (audit `52`).
- [x] Production yêu cầu người duyệt qua Telegram. Nhánh heal chỉ sửa spec trong `ai-generated/` và push bản đã pass lên `ai/tests-*` để người duyệt PR. Đã nghiệm thu qua audit `74`, `78–80` và PR `#11`.
- [x] Fix Agent mặc định bật theo repo theo D17. `APP_BUG` và deploy fail đủ điều kiện đã mở PR `ai/fix-*` và qua kiểm định trước review (audit `60` và `73`). Giới hạn ba vòng đã được kiểm thử với fixture, vòng sửa lặp frontend đã chạy qua webhook thật.

## 2. Hiện trạng đã xác nhận

- [x] Đọc `AGENTS.md` và ghi nhận các quyết định D1–D15 cùng các rủi ro U1–U12.
- [x] Repo là Spring Boot, Java 21, Maven; package chính là `com.nbl.cfa`.
- [x] Đã có webhook GitHub tại `/webhooks/github` và xác thực chữ ký.
- [x] Đã có RabbitMQ với queue xử lý `workflow_run`.
- [x] Đã có `WorkflowRunWorker`, GitHub client/auth, log cleaner/preprocessor và lưu dữ liệu pipeline/failure.
- [x] Đã có classifier Ollama và các lớp chạy đánh giá (`EvalRunner`, `DbEvalRunner`).
- [x] Đã có Docker Compose cho PostgreSQL/pgvector và RabbitMQ.
- [x] Ghi nhận hướng phát triển tạm thời bằng `cloud`: dùng OpenRouter ở các lượt đầu, sau đó chuyển riêng Test Agent demo sang Gemini Free Tier.
- [x] Kiểm thử cloud inference: OpenRouter đã trả lời thành công với model `cohere/north-mini-code:free` qua OpenClaw TUI.
- [x] Ngày 2026-11-25: cấu hình riêng Test Agent dùng `google/gemini-3.5-flash-lite` Free Tier và xác minh gọi model, chạy Playwright, mở PR thật. Xem mốc kiểm thử bên dưới.
- [x] Đã có playbook Deploy/Test, pipeline webhook end-to-end, Telegram và bằng chứng ba nhánh demo. Xem phần nghiệm thu 2026-11-30 và 2026-12-02.
- [x] U2 hoàn tất: gọi agent `main` qua Gateway thành công với provider `openrouter-cloud`, model `cohere/north-mini-code:free`; trả `OK`, thời gian khoảng 9.9 giây, chi phí lượt thử `0`.
- [x] Kiểm tra local inference: `qwen3:4b` đã trả lời được, nhưng không tuân thủ yêu cầu trả lời chính xác và suy diễn nhầm OpenClaw thành OpenCL; cần đánh giá instruction-following/tool calling trước khi dựng agent.
- [x] Kiểm tra bản cài OpenClaw: ban đầu chưa có trong `PATH`, sau đó đã cài và xác nhận `OpenClaw 2026.11.5`.
- [x] Kiểm tra Node: đang là `v24.11.1`, thấp hơn mức OpenClaw yêu cầu `24.16.0+`.

## 3. Việc cần làm theo thứ tự

### P0 — Xác minh nền tảng trước khi viết phần phụ thuộc

- [x] Kiểm tra bản cài và lệnh `openclaw --help`: CLI hoạt động và có lệnh `agents`, `agent`, `gateway`.
- [x] Xác định và cài OpenClaw CLI `2026.11.5` qua npm.
- [x] Node local `26.13.1` đáp ứng `engines.node` của OpenClaw `2026.11.5` (`>=24.16.0 <25 || >=26.1.0`).
- [x] Xác minh U2 hoàn chỉnh: `openclaw agent --agent main` gọi thành công qua Gateway.
- [x] Xác minh cú pháp quản lý MCP của OpenClaw `2026.11.5`: có `mcp add`, `list`, `probe`, `reload`; các MCP server cần thiết đã được cấu hình và probe.
- [x] Tạo, đăng ký và probe MCP smoke test `smoke-test`; OpenClaw đã nhìn thấy 1 tool (`ping`).
- [x] Tool calling smoke test đạt: agent gọi `smoke-test__ping` và nhận `pong`; `bridgeCalls: 1`. `dispatch_action` xuất hiện như bridge nội bộ của OpenClaw, còn `exec` đã không được dùng.
- [x] Tạo skeleton `readonly-mcp` với `get_build_status` và `get_logs`, đọc PostgreSQL ở chế độ chỉ đọc; đã kiểm tra cú pháp Python.
- [x] Cài dependency, đăng ký và probe `readonly-mcp`; OpenClaw đã nhìn thấy 2 tool.
- [x] Tạo runtime/session mới và kiểm thử `readonly-mcp__get_build_status` thành công với `nblfrommars/ci-sandbox`, run `42751785320`; tool trả đúng trạng thái `failure`, branch, SHA và PR.
- [x] Kiểm thử `readonly-mcp__get_logs` thành công sau khi quota reset; tool trả JSON ngắn cho run `42751785320`.
- [x] Ghi phiên bản đã xác minh: OpenClaw `2026.11.5`, Playwright MCP `0.0.86` và Ollama `0.40.19`.
- [x] Chốt D6: Orchestrator mở rộng Spring Boot hiện có; không dùng Spring AI ở lớp Orchestrator vì Orchestrator không gọi LLM. MCP server tiếp tục viết bằng Python.
- [ ] Thử tool calling của `qwen3:4b` với một MCP server tối giản trước khi dựng đủ agent.
- [ ] Đặt cấu hình tài nguyên ban đầu: `num_ctx`, chạy tuần tự, `OLLAMA_MAX_LOADED_MODELS=1`, `OLLAMA_NUM_PARALLEL=1`.

### P1 — Chuẩn bị app mục tiêu và staging

- [x] Chốt `ci-sandbox` là app mục tiêu và staging chạy trên máy local.
- [x] Bổ sung/chốt `Dockerfile` cho app mục tiêu; `ci-sandbox/app/Dockerfile` đã build thành công trên GitHub Actions.
- [x] Tạo `deploy/staging.yml`, health check và cơ chế truyền image tag qua `CI_SANDBOX_IMAGE`; đã pull image SHA `eacecc2de832c71e546f94ee2af0050448590427` và start container staging thành công.
- [x] Luồng counter hiện có `data-testid="counter-button"` và spec Playwright đã chạy. Bổ sung selector cho màn hình API khi triển khai màn hình đó.
- [x] `build-image.yml` đã build/push GHCR theo SHA. GitHub App đã gửi `workflow_run` về CFA. Việc ghép hai workflow cùng SHA nằm trong checklist 2026-11-30.
- [x] Cấu hình staging chỉ `docker pull` image từ GHCR, không build lại local.

### P1 — Xây 3 MCP server với quyền tối thiểu

- [x] `readonly-mcp`: đã tạo/probe `get_build_status`, `get_logs`; đang dùng cho Triage Agent.
- [x] `deploy-mcp`: đã đăng ký/probe thành công với 3 tool; agent Deploy đã kiểm thử `health_check`, `deploy` và `rollback` thành công. Rollback từ image `78b631c65228985bda1d21bc96d457e2110fc7b5` về `eacecc2de832c71e546f94ee2af0050448590427`.
- [x] `testgen-mcp`: đã tạo, đăng ký và probe thành công 3 tool; `run_tests` cố định Playwright. `open_pr` dùng endpoint Spring và GitHub App installation token, đã xác minh mở PR thật trên repo demo với branch `ai/tests-*` và file `app/e2e/tests/ai-generated/*.ts`.
- [x] `write_test` resolve path và chỉ chấp nhận file `.ts` nằm trực tiếp trong `app/e2e/tests/ai-generated/`.
- [x] `run_tests` trả dữ liệu cấu trúc, cắt phần output và từng thông báo lỗi ở 800 ký tự.
- [x] Đăng ký `@playwright/mcp` 0.0.86 vào OpenClaw 2026.11.5. Chỉ cấp `browser_navigate`, `browser_snapshot`, `browser_click` và `browser_close` cho Test Agent. Browser headless dùng profile cô lập và cấu hình origin staging cổng 5173.
- [ ] Kiểm thử từng MCP server độc lập bằng MCP Inspector.

### P1 — Dựng agent và playbook

- [x] Cài/cấu hình OpenClaw với provider Ollama local và model khởi đầu `qwen3:4b`; inference local đã chạy được.
- [x] Cấu hình OpenRouter cho profile `cloud` với endpoint custom `openrouter-cloud`, model `cohere/north-mini-code:free` và alias `cloud`; inference thực tế đã thành công.
- [x] Dựng workspace riêng cho Deploy Agent, Test Agent, Triage Agent.
- [x] Cấp đúng MCP server cho từng agent; không cấp `deploy` cho Triage.
- [ ] Đối chiếu cấu hình quyền `sessions_send`/`sessions_spawn` của từng agent theo D8.
- [x] Playbook Deploy đã có và đã chạy `health_check`, deploy, rollback qua OpenClaw.
- [x] Playbook Test đã có. Sinh/chạy Playwright và heal locator đã được kiểm chứng qua các lượt riêng, với PR `#9` và `#11`.
- [x] Viết và kiểm thử riêng playbook Triage cho `APP_BUG` / `STALE_TEST` / `needs_human`.
- [x] Đã gọi riêng Deploy, Test, Triage, Analyzer và Fix để kiểm chứng nhiệm vụ trước khi nghiệm thu luồng tích hợp tương ứng.

### P1 — Orchestrator và pipeline

- [x] Có schema JSON task/result và adapter OpenClaw đọc phản hồi JSON.
- [x] Áp và kiểm thử hợp đồng dữ liệu cho luồng demo, gồm lỗi JSON, kết quả thiếu bằng chứng Playwright và lỗi CLI/verdict của Triage được ghi audit.
- [ ] Rà độ phủ validation ở các đường lỗi agent còn lại, gồm phân biệt lỗi quota/provider với lỗi deploy.
- [x] Triển khai adapter gọi agent OpenClaw sau khi U2 và D6 đã được chốt.
- [x] Điều phối chuỗi: CI event → deploy → test → triage → rollback/heal/approval.
- [x] Nhánh pass gửi yêu cầu duyệt production và ghi kết quả SSM (audit `74`).
- [x] Kiểm thử thật `APP_BUG` với Fix Agent tắt, rollback staging và gửi bằng chứng (audit `57`).
- [x] Kiểm thử thật `STALE_TEST`, heal locator, chạy lại Playwright và mở PR test từ bản đã pass (audit `52`, PR `#11`).
- [x] Giới hạn tối đa 3 vòng heal và có timeout khi chạy agent/Playwright.
- [ ] Đo và kiểm soát input token theo kế hoạch Gemini ở cuối tài liệu.
- [x] Ghi audit log cho run, state transition và event agent/tool trong PostgreSQL.

### P2 — Bảo mật, đánh giá và demo

- [ ] Chạy OpenClaw/Playwright trong container, không dùng root.
- [ ] Kiểm tra guardrail chống prompt injection bằng nội dung trang web giả lập.
- [ ] Chốt quyền GHCR read-only trên staging; rà soát secret và `.env`.
- [ ] Bổ sung 8–10 ca có nhãn; mở rộng dữ liệu cho taxonomy E2E mới.
- [ ] Đo độ chính xác Triage, tỷ lệ test pass lần đầu/sau heal, số vòng heal, thời gian và token.
- [ ] Quay video demo dự phòng ngay khi 3 nhánh chạy được.
- [ ] Hoàn thiện báo cáo theo cấu trúc trong mục 15 của `AGENTS.md`.

## 4. Thứ tự thực hiện đề xuất cho phiên tiếp theo

1. [x] Kiểm tra profile `cloud` OpenRouter hiện tại và inference dữ liệu demo.
2. [x] Xác minh U2 bằng profile đang dùng: gọi thành công agent `main` qua Gateway với `--agent main`.
3. [x] Thử tool calling với MCP smoke test; agent gọi được `smoke-test__ping`.
4. [x] Probe `readonly-mcp` và gọi thành công `readonly-mcp__get_build_status`.
5. [x] Retry `readonly-mcp__get_logs` sau khi quota OpenRouter reset; tool call thành công, trả JSON ngắn.
6. [x] Tạo cơ chế chuyển profile `cloud` ↔ `local` cho classifier/EvalRunner; đã compile Maven thành công.
7. [x] Kiểm tra repo `ci-sandbox` thực tế: đã xác nhận Vite/React, Playwright `@playwright/test` `1.64.1`, workflow `.github/workflows/playwright.yml`, UI counter mẫu, Dockerfile và workflow build/push GHCR.
8. [x] Chốt D6 và chọn cấu trúc thư mục cho MCP/agent/Orchestrator.
9. [x] Dựng staging + CI/GHCR và nhận webhook thật. Xem nhật ký 2026-11-25 cho điểm dừng của pipeline tích hợp.

### Trạng thái sau phiên — 2026-11-19

- Đã hoàn thành U2: gọi agent qua Gateway.
- Đã kiểm thử thành công MCP smoke test.
- Đã probe `readonly-mcp` và đọc được build status từ PostgreSQL.
- Đã retry thành công `readonly-mcp__get_logs` sau khi quota reset; `readonly-mcp` đã kiểm thử đủ 2 tool.
- Đã thêm lớp cấu hình LLM dùng chung cho classifier/EvalRunner: profile `local` dùng Ollama và profile `cloud` dùng endpoint OpenAI-compatible; Maven compile thành công.
- Đã kiểm tra repo `ci-sandbox` local: app Vite/React, Playwright chạy qua `app/playwright.config.ts`, workflow hiện chỉ chạy test.
- Đã sửa lỗi workflow trong repo mục tiêu: `cache-dependency-path` từ `app/package-lock.jsonn` thành `app/package-lock.json`; `git diff --check` không báo lỗi.
- Đã tạo `ci-sandbox/app/Dockerfile`, `app/nginx.conf` và workflow `build-image.yml`; GitHub Actions đã xác nhận job `build-and-push` thành công.
- Chưa thể chạy local Docker build vì Docker daemon hiện bị từ chối truy cập (`npipe:////./pipe/docker_engine`); cần khởi động/đăng nhập Docker Desktop.
- Đã tạo `deploy/staging.yml` và `deploy/staging.env.example`: staging chỉ kéo image GHCR theo `CI_SANDBOX_IMAGE`, không build local, có health check.
- Đã đăng nhập GHCR, pull đúng image SHA và start container `deploy-ci-sandbox-1` thành công bằng `deploy/staging.yml`.
- Đã kiểm tra container staging: `deploy-ci-sandbox-1` ở trạng thái `Up (healthy)`, map `localhost:5173 -> container:80`.
- Đã tạo skeleton `deploy-mcp` và kiểm tra syntax Python thành công; server chỉ cố định `deploy/staging.yml`, chỉ nhận image GHCR SHA của `ci-sandbox`, không có đường production.
- `deploy-mcp` đã được OpenClaw lưu và probe thành công: 3 tool (`deploy`, `health_check`, `rollback`).
- Đã tạo agent `deploy` với workspace riêng `~/.openclaw/workspace-deploy`, cùng model cloud hiện tại.
- Đã áp dụng allowlist riêng cho agent `deploy`; session mới chỉ thấy 3 tool `deploy-mcp__deploy`, `deploy-mcp__health_check`, `deploy-mcp__rollback`.
- Đã kiểm thử `deploy-mcp__health_check` qua agent thành công: staging `ci-sandbox` healthy, port `5173:80`, không dùng `exec`.
- Đã kiểm thử `deploy-mcp__deploy` qua agent Deploy; image được pull/deploy lên staging và health check trả `running (healthy)` tại port `5173`.
- Đã tạo commit thứ hai trong `ci-sandbox`: `1758c19` (`Add stable selector for counter test`), thêm `data-testid="counter-button"` để hỗ trợ Playwright.
- GitHub Actions đã build/push thành công image thứ hai cho commit `Add stable selector for counter test` (run `#2`).
- Đã kiểm thử `deploy` image SHA thứ hai `78b631c65228985bda1d21bc96d457e2110fc7b5`; tool trả staging success.
- Đã kiểm thử `rollback` qua agent Deploy; staging quay đúng về image SHA cũ `eacecc2de832c71e546f94ee2af0050448590427`.
- Đã tạo, syntax check, đăng ký và probe thành công `testgen-mcp` với 3 tool.
- Đã tạo agent `test`, áp dụng allowlist riêng cho `testgen-mcp` và reload MCP runtime thành công; chưa kiểm thử tool qua agent.
- `open_pr` chưa thực hiện ghi/đẩy GitHub, chỉ trả `needs_human` để giữ guardrail review.
- Bước tiếp theo: tạo Test Agent với workspace riêng và allowlist chỉ cho `testgen-mcp`/Playwright, rồi kiểm thử `write_test`/`run_tests` độc lập.
- Đã kiểm thử `testgen-mcp__write_test` qua agent Test; file được tạo đúng tại `app/e2e/tests/ai-generated/counter-smoke.spec.ts`, dùng `getByTestId('counter-button')`.
- `testgen-mcp__run_tests` lần đầu bị timeout; kiểm tra trực tiếp cho thấy Playwright vừa bị vướng artifact cũ vừa chỉ tìm trong `testDir: ./tests`.
- Đã sửa `run_tests` dùng artifact directory temp, reporter `line` và trả timeout có cấu trúc; syntax check thành công.
- Đã sửa `ci-sandbox/app/playwright.config.ts` để nhận `tests/**/*.spec.ts` và `e2e/tests/**/*.spec.ts`; chạy Playwright trực tiếp thành công: `1 passed (5.3s)`.
- Direct Playwright đã pass `1 passed (5.3s)` sau khi sửa config.
- Lần gọi `testgen-mcp__run_tests` qua agent chưa thực thi được vì OpenRouter trả `429 free-models-per-day`; MCP tool chưa nhận được lượt gọi hoàn tất.
- Bước tiếp theo: sau khi quota reset hoặc chuyển tạm agent Test sang profile local, chạy lại `run_tests`; chưa bật thao tác mở PR.

### Trạng thái tạm dừng — 2026-11-20

- Đã hoàn tất `deploy-mcp`: probe, `health_check`, `deploy` và `rollback`; rollback đúng từ image SHA thứ hai về image cũ.
- Đã tạo/probe `testgen-mcp`; `write_test` thành công và tạo `app/e2e/tests/ai-generated/counter-smoke.spec.ts` đúng allowlist.
- Đã sửa Playwright config để nhận cả test viết tay và test AI sinh trong `e2e/tests/**/*.spec.ts`.
- Chạy Playwright trực tiếp thành công: `1 passed (5.3s)`.
- Lần chạy `testgen-mcp__run_tests` qua OpenClaw chưa hoàn tất vì OpenRouter trả `429 free-models-per-day`; không tiếp tục retry trong phiên này.
- Lần retry tiếp theo qua agent Test bị OpenRouter trả `404 This model was not found` cho `cohere/north-mini-code:free`; không phải lỗi MCP/Playwright.
- **Điểm bắt đầu tiếp theo:** đổi model cloud sang model còn khả dụng hoặc chuyển riêng Test Agent sang Ollama local, reload MCP runtime, rồi chạy lại `testgen-mcp__run_tests`.
- Sau khi `run_tests` thành công: quyết định cơ chế `open_pr`, rồi mới dựng Triage Agent và Orchestrator.

## 5. Các điểm không được tự ý thay đổi

- Giữ phạm vi multi-agent, Playwright test generation, khả năng chạy local và demo.
- So sánh single-agent/multi-agent và RAG nằm ngoài phạm vi hiện tại.
- Chỉ cho Fix Agent ghi code app khi repo bật tính năng và file thuộc allowlist. Mọi bản sửa đi qua PR có người duyệt.
- Production chỉ được triển khai sau khi người duyệt xác nhận qua Telegram cho đúng repo, đích và image đã qua E2E. CFA thực thi lượt triển khai đã duyệt.
- Xác minh các điểm U1–U12 trên phiên bản cài thật trước khi dùng.

## 6. Quy ước cập nhật kế hoạch

- Đánh dấu `[x]` chỉ sau khi đã làm và kiểm thử được.
- Mỗi lần thay đổi guardrail, quyền hoặc luồng production phải ghi rõ trong `AGENTS.md` và báo cho em.
- Sau mỗi milestone, cập nhật phần “Hiện trạng đã xác nhận” và thêm bằng chứng kiểm thử ngắn.

## 7. Hai profile LLM và khả năng chuyển đổi

- [x] Dùng Gemini API cho môi trường phát triển theo D16. Việc chạy thử OpenRouter trước đây thuộc lịch sử tích hợp.
- [ ] Kiểm thử lại profile Ollama khi có môi trường phù hợp với yêu cầu D2. Lượt phát triển hiện tại dùng Gemini theo D16.
- [x] Cấu hình profile `cloud` với Gemini 3.5 Flash-Lite và cập nhật file mẫu. `LLM_PROFILE`, `LLM_BASE_URL`, `LLM_MODEL` và `LLM_TIMEOUT_SECONDS` điều khiển cấu hình Spring. Key Gemini lấy từ `GEMINI_API_KEY`.
- [x] Cho classifier và `EvalRunner` đọc cùng profile thay vì gọi riêng endpoint Ollama; compile Maven thành công với cấu hình mới.
- [ ] Xác định cơ chế OpenClaw nhận profile/model và có cần restart Gateway hay không (U1/U10).
- [x] Thử Gemini với log demo đã lọc và đầu ra JSON của Analyzer. Các mốc kết nối nằm ở mục Analyzer và mốc 2026-11-25.
- [x] Đã quan sát luồng chính khi Gemini gián đoạn (`429`/`503`). Audit `76` và `77` dừng trước yêu cầu duyệt, SSM nhận 0 lệnh. Attempt 5 hồi phục và đi tới Telegram.
- [ ] Phân biệt lỗi provider trong audit và kiểm tra cách chờ, chạy lại an toàn khi gặp `429`. Ưu tiên giảm input theo kế hoạch cuối tài liệu.
- [ ] Hỏi thầy và ghi quyết định về việc dùng cloud tạm thời cũng như chế độ dùng khi demo/bảo vệ (D10).
- [ ] Sau khi hai profile hoạt động, chạy eval Triage riêng cho `cloud` và `local`; không trộn số liệu.
- [x] Phần classifier/EvalRunner không hardcode provider hoặc model; provider/model được lấy từ `cfa.llm.*` và biến môi trường. Phần OpenClaw vẫn cần xác minh cơ chế nạp profile riêng (U1/U10).
- [x] Đặt Gemini theo agent của dự án trong OpenClaw. Giữ rỗng danh sách fallback.
- [x] Dùng `.env.local` cho key của CFA và profile xác thực Google của OpenClaw cho agent.
- [ ] Giữ nguyên contract JSON giữa Orchestrator và agent để đổi model không làm đổi pipeline.
- [ ] Kiểm thử lại tool calling, structured output, timeout và chất lượng phân loại sau mỗi lần đổi provider.
- Cấu hình phát triển dùng Gemini API theo D16, với danh sách provider fallback rỗng.

### Phương án chuyển đổi dự kiến

Profile `local`:

```text
ollama/qwen3:4b
```

Profile `cloud` tạm thời:

```text
openrouter/<model-id>
```

Khi chuyển đổi, các thành phần vẫn giữ nguyên: MCP server, Playwright, Orchestrator, schema JSON và guardrail. Chỉ thay profile/provider/model, credential và chạy lại bộ kiểm thử tool calling/evaluation.

> Lưu ý bảo mật: profile `cloud` được chọn theo registry khi chủ dự án chấp nhận dữ liệu rời máy. Với repo/log/secret nhạy cảm nên dùng `local`; không tự động chuyển `local` sang `cloud`.

## Cập nhật trạng thái — 2026-11-21

- [x] Đã sửa `ci-sandbox/app/playwright.config.ts`: `reuseExistingServer: true` để Playwright dùng lại staging đang chạy khi môi trường có `CI=1`.
- [x] Đã xác minh trực tiếp `testgen-mcp.run_tests` trong môi trường CI: test `counter-smoke.spec.ts` pass khoảng 2–3 giây.
- [x] Đã xác minh Deploy Agent vẫn gọi được `deploy-mcp__health_check` bằng model Particle.
- [x] Đã thử `testgen-mcp__run_tests` qua Test Agent/OpenClaw. Request mới không trả `429`, nhưng bị kẹt ở `dispatch_action` và timeout; chưa đủ bằng chứng để kết luận MCP hỏng.
- [ ] Tạm dừng retry Test Agent cloud cho đến khi quota/rate limit reset; không đổi thêm Playwright hoặc Docker trong thời gian chờ.
- [x] Đã dựng Triage Agent với workspace riêng `~/.openclaw/workspace-triage` và allowlist chỉ gồm `readonly-mcp__get_build_status`, `readonly-mcp__get_logs`.
- [x] Đã smoke test Triage Agent bằng `readonly-mcp__get_build_status`; bridge ghi nhận 1 tool call và trả đúng trạng thái run `42751785320`.
- [x] Đã smoke test `readonly-mcp__get_logs` qua Triage Agent; tool trả đúng lỗi `cache-dependency-path: app/package-lock.jsonn`, không dùng `exec` và không lộ tool ngoài allowlist.
- [x] Đã tạo và kiểm thử `playbooks/triage.md` với quy trình đọc build/log, verdict `APP_BUG` / `STALE_TEST` / `needs_human`, JSON contract và guardrail readonly.
- [x] Đã kiểm thử Triage trên run `42751785320`: hai readonly tool gọi thành công, nhưng phát hiện playbook cần siết contract (lỗi config CI phải là `needs_human`, `evidence` phải là array và không được thêm text ngoài JSON).
- [x] Đã retry kiểm thử phân loại với đầy đủ `repo_full_name`, `run_id`, `run_attempt`: Triage đọc build/log và trả đúng verdict `needs_human`, JSON schema hợp lệ, evidence là array.
- [x] Đã tạo JSON Schema độc lập ngôn ngữ cho Orchestrator tại `orchestrator/schemas/`: task, result, Triage output và examples; đã kiểm tra parse JSON thành công.
- [x] Đã chốt D6: Orchestrator mở rộng Spring Boot, không dùng Spring AI ở lớp điều phối; MCP server tiếp tục viết bằng Python.
- [x] Đã tạo adapter `OpenClawAgentClient` và `AgentTask`/`AgentInvocationResult`: gọi CLI OpenClaw theo agent ID, timeout cấu hình hóa, parse JSON và không nhận shell command tùy ý; Maven compile thành công với JDK 21.
- [x] Đã thêm và chạy `OpenClawAgentClientTest`: 4/4 test pass cho JSON output, agent ID không hợp lệ, CLI failure và timeout.
- [x] Đã dựng state machine Orchestrator thuần Java tại `com.nbl.cfa.orchestrator`, bao phủ nhánh pass, `APP_BUG` rollback, `STALE_TEST` heal và guard invalid transition; unit test state machine pass.
- [x] Đã thêm Flyway migration `V3__orchestrator_audit.sql` và `OrchestratorAuditStore` để lưu orchestrator run, state hiện tại và lịch sử transition/tool-agent event; Maven compile thành công.
- [x] Đã tạo `OrchestratorCoordinator`: map task → agent, gọi `OpenClawAgentClient`, chuyển state và ghi audit event; unit test adapter/state machine vẫn pass sau thay đổi.
- [x] Đã nối trigger `workflow_run` thành công vào Orchestrator qua `WorkflowRunOrchestratorTrigger`, giới hạn repo demo và bật bằng `CFA_ORCHESTRATOR_ENABLED=false` mặc định; chưa bật chạy thật trên webhook.
- [x] Đã thêm `WorkflowRunOrchestratorTriggerTest`: xác minh chỉ run thành công của repo demo với SHA 40 ký tự mới tạo task deploy; repo khác, conclusion khác hoặc SHA sai đều bị bỏ qua.
- [x] Hoàn thiện route hai nhánh E2E trong `OrchestratorCoordinator`: `APP_BUG` gọi Deploy Agent rollback và dừng ở `NEEDS_HUMAN`; `STALE_TEST` gọi Test Agent heal, ép `max_heal_rounds=3` và quay lại `TESTING`; vượt vòng heal bị từ chối.
- [x] Test hai nhánh Orchestrator cùng state machine/webhook/guardrail: 10/10 pass.
- [x] Đã reload MCP và chạy lại Test Agent cloud bằng session mới với model `openrouter-cloud/particle-ai/particle-1:free`; model nhận request và discovery được MCP, nhưng `dispatch_action` bị kẹt khiến tool execution timeout sau khoảng 298 giây, chưa có kết quả test.
- [ ] Điều tra tiếp lỗi `dispatch_action`/bridge khi Test Agent gọi `testgen-mcp__run_tests`; không retry ngay để tránh lặp request và tiêu quota.

### Nhật ký bàn giao cuối ngày — 2026-11-21

- [x] Hoàn tất kiểm thử Spring context với Testcontainers: dùng `pgvector/pgvector:pg16`, timezone JVM UTC; Flyway V1–V3 và RabbitMQ khởi động thành công.
- [x] Chạy nhóm test orchestration: 10/10 test pass, không failure/error.
- [x] Commit và push phần Orchestrator/test lên `origin/main`: `ca2f4de`.
- [x] Commit và push cập nhật kế hoạch: `4b877d5`.
- [x] Reload MCP và thử lại Test Agent cloud bằng session mới; model thực tế là `particle-ai/particle-1:free`.
- [x] Xác nhận model cloud nhận request và discovery được `testgen-mcp`, nhưng `dispatch_action` bị kẹt khi gọi `run_tests`, dẫn tới timeout khoảng 298 giây.
- [ ] Bước tiếp theo: debug `dispatch_action`/MCP bridge, kiểm tra tool call trực tiếp và chỉ retry Test Agent sau khi xác định nguyên nhân.
- [x] `open_pr`, playbook Triage và Orchestrator đã chạy trên repo demo, có PR `#9`, `#11` và các audit tích hợp.
- [ ] Cập nhật số liệu đánh giá theo checklist P2.
- [x] Điều tra bước đầu `testgen-mcp__run_tests`: Playwright trực tiếp và hàm `run_tests` chạy pass 1 test trong khoảng 2–5 giây; lỗi không nằm ở test hoặc MCP server.
- [x] Log OpenClaw ghi nhận gateway event loop bị stall khoảng 29 giây, `worker task timed out`; Test Agent cloud treo trong `dispatch_action`. Cần khôi phục/khởi động gateway khỏe mạnh hoặc chạy isolated dev gateway trước khi retry.
- [x] Sau khi gateway khỏe lại, log xác nhận nguyên nhân cloud là OpenRouter HTTP `429` với `particle-ai/particle-1:free`; không phải lỗi `testgen-mcp`/Playwright. Tạm dừng retry cloud và cần đổi model còn quota hoặc chuyển Test Agent sang profile local.
- [x] Đối chứng ngày 2026-11-22: Deploy Agent gọi `deploy-mcp__health_check` thành công và Triage Agent gọi `readonly-mcp__get_build_status` thành công với cùng model cloud; MCP bridge/OpenClaw hoạt động bình thường cho hai agent này.
- [x] Test Agent cô lập ngày 2026-11-22 đã nhận đúng catalog chỉ gồm `testgen-mcp` và đã gọi `testgen-mcp__run_tests`; lần chạy timeout ở `dispatch_action`/tool execution sau 84,7 giây, không phải `tool_unavailable` và không có mã `429` trong run này. Cần debug riêng vòng đời MCP subprocess hoặc tương tác Playwright khi chạy dưới OpenClaw.
- [x] Đã xác định và sửa timeout: Playwright subprocess kế thừa stdin của MCP stdio; đổi `npm.cmd` sang gọi trực tiếp `node node_modules/playwright/cli.js` và đặt `stdin=subprocess.DEVNULL`. Sau reload MCP, Test Agent pass cả chạy thư mục và chạy file cụ thể (`1 passed`, khoảng 1,8–2,5 giây); log chẩn đoán chuyển sang opt-in qua `TESTGEN_DEBUG_LOG`.
- [x] Đã sửa môi trường test context: đặt timezone JVM về UTC và dùng `pgvector/pgvector:pg16` cho Testcontainers; `CiFailureAnalyzerApplicationTests` pass, Flyway áp dụng đủ V1–V3 và Spring context khởi động thành công.
- [x] Đã chạy lại nhóm test orchestration sau thay đổi môi trường: tổng cộng 10 test pass, không failure/error.
- [x] Đã xác minh Test Agent qua OpenClaw sau khi cấu hình MCP env: `testgen-mcp__run_tests` chạy đúng file `counter-smoke.spec.ts`, trả `ok=true`, `status=passed`, `1 passed (5.3s)`.
- [x] Đã triển khai backend mở PR cho Test Agent: tạo branch từ base, ghi một file test AI-generated và mở PR; endpoint yêu cầu token nội bộ, không có merge/production.
- [x] Java compile và Python syntax check pass sau thay đổi `open_pr`; còn cần cấu hình token, restart Spring/MCP và chạy một lần với GitHub demo để xác minh API thật.
- [x] Thêm `TestPrControllerTest`: token thiếu và repo/branch/path ngoài allowlist đều bị từ chối; test guardrail chạy pass 2/2.
- [x] Đã rà soát và commit các thay đổi code/test/plan trong commit `ca2f4de`; các file patch/cấu hình cá nhân vẫn để ngoài commit.
- [x] Đã push commit `ca2f4de` lên remote `origin/main`.
- [x] Đã thêm `OrchestratorPipeline` và mock pipeline không dùng LLM: kiểm thử pass, `APP_BUG`, `STALE_TEST`; phát hiện và sửa lỗi coi `status=failed` là thành công; nhóm pipeline mock 13/13 test pass.
- [x] Đã nối `WorkflowRunOrchestratorTrigger` vào pipeline: webhook success tạo task deploy/test/triage/rollback/heal; nhóm test wiring và mock pipeline pass 13/13.
- [x] Đã viết playbook Deploy và Test với allowlist tool, JSON contract, quy trình validate/heal, giới hạn 3 vòng và guardrail không deploy/merge/sửa app; `git diff --check` pass.

## Checklist bàn giao và kiểm thử quota — 2026-11-22

### Đã làm, đã kiểm thử không cần quota

- [x] Orchestrator pipeline mock cho pass, `APP_BUG`, `STALE_TEST`.
- [x] Webhook success đã tạo task deploy/test/triage/rollback/heal.
- [x] Route rollback/heal, giới hạn 3 vòng và guardrail status agent.
- [x] Playbook Deploy/Test/Triage và JSON contract.
- [x] `open_pr` backend có GitHub App auth, internal token, repo/branch/path allowlist.
- [x] `.env.local.example`, `.gitignore` secret và `dev.local.ps1` cho Windows.
- [x] Unit/wiring/guardrail/mock test: 13/13 pass.
- [x] Telegram approval skeleton: client, approve/reject/timeout state machine, disabled by default, local unit tests (no quota, no live message).

### Cần quota hoặc môi trường thật để kiểm thử

- [x] Test Agent cloud chạy được bằng Gemini Free Tier và xác minh `open_pr` tạo [PR demo #9](https://github.com/nblfrommars/ci-sandbox/pull/9).
- [x] Xác minh các bước sinh test và heal ở hai luồng tương ứng: Test Agent sinh/chạy spec mới (PR `#9`) và CFA xác minh bản heal trước khi mở PR test (audit `52`, PR `#11`).
- [x] Chạy Deploy, Test và Triage thật qua webhook demo ở attempt 7. Triage trả `needs_human` và PostgreSQL lưu đúng trạng thái cuối.
- [ ] Đo pass lần đầu, heal, token, thời gian và verdict với model cloud/local.

### Còn làm được không cần quota

- [x] Telegram approval và timeout/reject mặc định đã có skeleton và test local; live test cần bot token/chat ID.
- [x] MCP Inspector 2.17.0 mở staging qua Playwright MCP và ghi snapshot trợ năng có nút `Count is 0`. OpenClaw probe thấy đúng 4 tool đã chọn.
- [x] Gọi Test Agent trực tiếp qua OpenClaw. Trace xác nhận `browser_navigate` và `browser_snapshot`, agent trả đúng tên nút `Count is 0` từ staging.
- [ ] Prompt-injection test, container non-root, GHCR read-only.
- [x] Có hướng dẫn chạy 11 kịch bản trong [DEMO.md](DEMO.md).
- [ ] Bổ sung dữ liệu đánh giá, quay video demo và hoàn thiện báo cáo.
- [ ] Sau khi agent thật ổn định, xóa mock không còn cần thiết và chạy lại test thật.
- [ ] Sau khi quota reset và Test/Deploy/Triage Agent thật chạy ổn định: rà soát, xóa hoặc chuyển các mock pipeline không còn cần thiết, rồi chạy lại bộ test thật và cập nhật số liệu.

## Trạng thái đã xác nhận — 2026-11-22

### Multi-repo registry — giai đoạn 1

- [x] Đã thêm `config/repos.yml` làm allowlist trung tâm; hiện chỉ bật `nblfrommars/ci-sandbox`.
- [x] `WorkflowRunOrchestratorTrigger` và `TestPrController` tra cấu hình theo `repo_full_name`, không còn dùng repo/image/URL/path cố định trong logic.
- [x] Registry validate repo, image GHCR, profile `local|cloud`, path và staging port; registry lỗi thì fail closed.
- [x] Profile `cloud` được phép cho demo; profile theo repo được ghi vào audit, không tự chuyển profile.
- [x] Bộ test registry + orchestration + guardrail pass 19/19.
- [ ] Giai đoạn 2: tham số hóa `deploy-mcp`, `testgen-mcp` và staging compose/state theo từng repo.
- [ ] Giai đoạn 3: kiểm chứng thêm repo chỉ bằng cấu hình; hiện chưa thêm repo thứ hai vào registry thật.

### Đã hoàn thành

- [x] Deploy Agent gọi được `health_check`, `deploy` và `rollback` qua `deploy-mcp`.
- [x] Triage Agent gọi được `get_build_status` và `get_logs` qua `readonly-mcp`.
- [x] Test Agent gọi được `run_tests` qua OpenClaw; test counter pass `1 passed`.
- [x] `write_test` có allowlist path; `run_tests` trả JSON gọn và có timeout.
- [x] Orchestrator state machine có nhánh pass, `APP_BUG`, `STALE_TEST` và kiểm tra giới hạn heal 3 vòng trong logic hiện có.
- [x] Route `APP_BUG` gọi rollback; route `STALE_TEST` gọi heal; unit test nhóm này pass 10/10.
- [x] Backend `open_pr` có token nội bộ, repo/branch/path allowlist và không có merge/production.
- [x] Có `dev.local.ps1` và `.env.local.example`; secret local được loại khỏi Git.

### Còn lại, theo thứ tự ưu tiên

- [x] Xác minh `open_pr` thật với Gemini trên repo demo; PR #9 đã merge sau khi CI pass.
- [x] Xác minh GitHub App giao `workflow_run` về CFA và worker lưu cả hai bản ghi sau merge.
- [x] Ghép pipeline webhook đầy đủ và nghiệm thu các nhánh deploy → test → triage → rollback/heal/approval (audit `52`, `57`, `74`).
- [x] Có playbook Deploy và Test. Đã nối `@playwright/mcp` và xác nhận browser snapshot qua trace của Test Agent.
- [x] Thêm Telegram approval skeleton, có approve/reject/timeout và tắt mặc định; chưa nối vào Orchestrator/live Telegram.
- [x] Cấu hình bot/chat, phân quyền reviewer và polling cho repo demo. Đã xác minh phê duyệt, từ chối, hết hạn và duyệt lặp với bot thật.
- [ ] Mở rộng cấu hình nhận Telegram riêng cho nhiều repo nếu triển khai giai đoạn multi-repo.

### Mốc kiểm thử thật — 2026-11-25

- [x] Gemini 3.5 Flash-Lite Free Tier trả `PONG` qua agent `test`. AI Studio hiển thị 15 request/phút, 250.000 token đầu vào/phút và 500 request/ngày cho project demo.
- [x] MCP `run_tests` chạy `counter-smoke.spec.ts` thành công trên Chromium: `1 passed (8.9s)`. Agent hoàn tất sau khoảng 29 giây.
- [x] MCP `open_pr` tạo [PR #9](https://github.com/nblfrommars/ci-sandbox/pull/9) chỉ thêm một file test. [CI của PR](https://github.com/nblfrommars/ci-sandbox/actions/runs/45483005403) pass. PR đã được review và merge vào `main` tại commit `7bfeca3`.
- [x] Sau merge, [Playwright Tests](https://github.com/nblfrommars/ci-sandbox/actions/runs/45483547182) và [Build and publish image](https://github.com/nblfrommars/ci-sandbox/actions/runs/45483547344) đều pass.
- [x] Chẩn đoán webhook: Spring health `UP` ở cổng 8080, PostgreSQL chưa có hai run sau merge. GitHub App đã gửi delivery Playwright `45483547182`, nhưng ngrok trả HTTP `404 ERR_NGROK_3200` vì endpoint offline; request chưa tới CFA.
- [x] Khôi phục tunnel demo và redeliver Playwright `45483547182`: ngrok thấy `POST /webhooks/github` trả HTTP 202 và CFA lưu `completed / success` trong PostgreSQL.
- [x] Redeliver `workflow_run.completed` của build-image `45483547344`: HTTP 202 và PostgreSQL có `completed / success`. Bảng `orchestrator_run` chưa có bản ghi cho hai lượt sau merge.
- [x] Giới hạn trigger Orchestrator vào workflow build image thành công từ sự kiện `push` trên nhánh đích đã cấu hình. Playwright vẫn được lưu với vai trò lượt CI. Trigger, pipeline mock và OpenClaw adapter pass 10/10 test.
- [x] Deploy Agent chuyển sang Gemini 3.5 Flash-Lite, trả `PONG` và gọi thành công `deploy-mcp__health_check`. Tool trả danh sách container rỗng ở lượt kiểm tra này; chưa xác minh deploy image sau merge.
- [x] Bật Orchestrator và gửi lại build-image `45483547344` lần 1. Audit xác nhận `RECEIVED → DEPLOYING → FAILED` qua `DEPLOY_FAILED`; log OpenClaw của lượt agent ghi Gemini HTTP 503 và staging chưa phục vụ cổng 5173.
- [x] Build-image `45483547344` attempt 2 xanh và webhook được lưu. Orchestrator dừng ở `DEPLOY_FAILED`; OpenClaw ghi nhận Gemini HTTP 429 (`rate_limit`) trong lượt deploy. Chưa có container staging ở cổng 5173.
- [x] Gọi Deploy Agent trực tiếp qua OpenClaw/Gemini: `deploy-mcp__deploy` chạy thành công với image `sha-7bfeca36d7a89a3e757c23c609768398fd54111c`. Docker xác nhận `deploy-ci-sandbox-1` healthy và staging cổng 5173 trả HTTP 200. Đây là lượt gọi trực tiếp, chưa đánh dấu pipeline webhook tự động là pass.
- [x] Sửa adapter Java/OpenClaw: truyền task UTF-8 qua stdin, tách stdout và stderr, đọc JSON của agent bên trong phản hồi Gateway. 11 test liên quan pass. Smoke CLI thật nhận đủ hai dòng và trả `PONG` với Gemini, không gọi tool.
- [x] Khởi động lại Spring với adapter mới. Build-image `45483547344` attempt 3 xanh, webhook tạo audit mới và Gateway gọi Deploy Agent. Gemini trả HTTP 503, audit ghi `DEPLOY_FAILED`; pipeline chưa tới Test Agent. Container staging khỏe từ lượt deploy trực tiếp trước.
#### Điểm tiếp tục

- [x] Giữ Gemini cho Deploy/Test và chạy lại build-image `45483547344` attempt 4. Build pass, webhook `completed` trả HTTP 202 và có bản ghi `pipeline_run`. Payload khớp bộ lọc build-image/push/main. JVM không có instance của trigger và không có audit Orchestrator cho attempt 4; chưa có lượt gọi Gemini trong pipeline.
- [x] Bật lại Orchestrator và redeliver attempt 4. Gemini gọi `deploy` và `health_check`; container chạy đúng image, ban đầu `starting` rồi thành `healthy`. Agent trả Markdown thay cho JSON nên adapter ghi `DEPLOY_FAILED` và chưa gọi Test Agent.
- [x] Giữ Gemini. Orchestrator yêu cầu Deploy Agent trả JSON theo hợp đồng, và deploy MCP chờ Docker Compose báo healthy (tối đa 60 giây) trước khi trả thành công. Deploy lại cùng image giữ nguyên mốc rollback đã lưu.
- [x] Nạp lại Spring Boot và Gateway, chạy build-image attempt 5. CI xanh, webhook tới CFA và audit ghi `DEPLOY_SUCCEEDED`; staging đúng image và trả HTTP 200. Orchestrator đã gọi Test Agent qua cùng Gemini 3.5 Flash-Lite.
- [x] Test Agent gọi MCP và Playwright trả `passed` với exit code 0, nhưng agent trả Markdown thay cho JSON nên audit ghi `TEST_FAILED`. Triage được gọi, provider OpenRouter trả HTTP 400 và audit còn ở `TRIAGING`.
- [x] Áp hợp đồng JSON cho Test Agent, kiểm thử đường pass thật tới `PROMOTE_PENDING` và kiểm thử tự động audit `NEEDS_HUMAN` khi Triage lỗi. Xem attempt 6 bên dưới.
- [x] Chuyển Triage Agent từ OpenRouter sang Gemini 3.5 Flash-Lite. Gọi riêng qua OpenClaw, trace xác nhận provider Google và `readonly-mcp__get_build_status` trả đúng kết luận `failure` của CI demo. OpenRouter từng trả HTTP 400 ở attempt 5.
- Kịch bản demo tạm ở attempt 5 đã được thay bằng các lượt nghiệm thu đầy đủ trong [DEMO.md](DEMO.md).
- [ ] Giữ Gemini cho bước Deploy Agent. Nếu còn lỗi tạm thời (`503`, hoặc `429` ngắn hạn), xem xét backoff có giới hạn. Kiểm tra tool đã deploy chưa trước mỗi lần thử lại để tránh gọi lặp.
- [x] Kiểm tra lại trên build-image attempt mới. Audit ghi `DEPLOY_SUCCEEDED`, `TEST_PASSED` và `PROMOTE_PENDING` từ webhook thật. Cơ chế không tạo lại cùng `task_id` được kiểm tra trong phần lọc webhook bên dưới.
- [x] Kiểm thử đường pass tới `PROMOTE_PENDING` ở attempt 6 và đường Triage tới `NEEDS_HUMAN` ở attempt 7 và 8 qua webhook thật. Xem nhật ký 2026-11-30 bên dưới.

### Mốc kiểm thử thật — 2026-11-30

- [x] [Build-image attempt 6](https://github.com/nblfrommars/ci-sandbox/actions/runs/45483547344/attempts/6) thành công. Webhook `completed` trả HTTP 202. PostgreSQL ghi `DEPLOY_SUCCEEDED → TEST_PASSED → PROMOTE_PENDING`.
- [x] Deploy Agent báo image `sha-7bfeca36d7a89a3e757c23c609768398fd54111c` healthy. Audit lưu phản hồi JSON của Test Agent với đúng `task_id`, `status=ok`, `passed=true` và `failures=[]` cho `e2e/tests/ai-generated`.
- [x] [Build-image attempt 7](https://github.com/nblfrommars/ci-sandbox/actions/runs/45483547344/attempts/7) thành công, webhook `completed` trả HTTP 202. Playwright fail có chủ đích trên staging. PostgreSQL ghi `TEST_FAILED` kèm bằng chứng và `TRIAGE_NEEDS_HUMAN` sau khi Triage Agent trả `needs_human`. Lượt này dùng Triage Agent thật.
- [x] [Build-image attempt 8](https://github.com/nblfrommars/ci-sandbox/actions/runs/45483547344/attempts/8) thành công, webhook `completed` trả HTTP 202. Test Agent chạy Playwright trên staging và trả lỗi assertion của test tạm. Task gửi cho Triage có đúng tên test, đường dẫn và đoạn lỗi. Lớp giả lập lỗi CLI dừng riêng task này với exit code 73. PostgreSQL xác nhận `TEST_FAILED → TRIAGING → TRIAGE_NEEDS_HUMAN → NEEDS_HUMAN` với status `cli_exit_73`.
- [x] Lượt sau đã xác minh Telegram và promote production trên EC2 (audit `74`).

### Đề xuất mở rộng ngoài scope 2026-11-30

- [ ] Xem xét policy auto-merge cho PR do Test Agent sinh trong một scope sau. PR test trong scope hiện tại do người duyệt và merge.
- [ ] Auto-merge chỉ được phép khi PR chỉ đổi `ai-generated/**/*.ts`, CI pass đủ `N` lần liên tiếp, không flaky, không có commit mới/conflict và policy check pass.
- [ ] Bổ sung quyền GitHub tối thiểu, service kiểm tra diff/checks và audit cho auto-merge; không cấp tool merge trực tiếp cho Test Agent.

## Cập nhật tài liệu — 2026-11-25

- [x] Giai đoạn 1 multi-repo registry đã hoàn thành và push trong commit `a9bba0e`.
- [x] `config/repos.yml` hiện chỉ bật `nblfrommars/ci-sandbox`; chưa cần repo thứ hai.
- [x] `cloud` được phép chọn theo repo để phục vụ demo trên máy yếu; `local` vẫn được giữ để chuyển khi cần bảo mật.
- [ ] Giai đoạn 2 còn lại: tham số hóa `deploy-mcp`, `testgen-mcp`, compose/state và kiểm thử path/image riêng theo repo.
- [ ] Không đánh dấu hoàn thành khả năng bật feature riêng lẻ cho đến khi state machine/pipeline hỗ trợ đầy đủ.

## Phạm vi đã chốt và tiêu chí nghiệm thu — 2026-11-30

Thiết kế nằm ở [AGENTS.md](AGENTS.md), mục 5 và 8. Các mục sau cần triển khai và kiểm thử trên repo demo.

### 1. Khép luồng webhook hiện tại tới duyệt production

- [x] Áp hợp đồng JSON cho bước Test và kiểm thử adapter OpenClaw. Orchestrator ghi `TEST_PASSED` khi kết quả đúng hợp đồng và chỉ gọi Triage khi có bằng chứng Playwright fail. Test lỗi hợp đồng và Triage lỗi CLI, timeout hoặc verdict sai được ghi audit và chuyển `NEEDS_HUMAN`. Bộ 31 test Java không cần Docker đã pass.
- [x] Xác minh phản hồi JSON qua Gateway thật. Build-image attempt 6 ghi `DEPLOY_SUCCEEDED` → `TEST_PASSED` → `PROMOTE_PENDING` với đúng image SHA.
- [x] Đối chiếu `NEEDS_HUMAN` trong PostgreSQL qua hai webhook thật. Attempt 7 nhận `needs_human` từ Triage Agent. Attempt 8 xác minh bằng chứng truyền sang Triage và việc lưu transition khi CLI lỗi có kiểm soát.
- [x] Nối cổng duyệt Telegram với `PROMOTE_PENDING`. CFA chỉ tạo yêu cầu cho repo demo khi Playwright pass và báo cáo deploy xác nhận đúng image SHA. Duyệt chuyển `PROMOTE_APPROVED`. Từ chối hoặc hết hạn chuyển `NEEDS_HUMAN`. Kiểm thử 35/35 pass, gồm PostgreSQL thật qua Testcontainers và Telegram giả lập cho quyền duyệt, phản hồi trùng và audit đúng image.
- [x] [Build-image attempt 9](https://github.com/nblfrommars/ci-sandbox/actions/runs/45483547344/attempts/9) chạy qua webhook thật tới `PROMOTE_PENDING`. Bot Telegram thật đã gửi yêu cầu gắn với image `sha-7bfeca36d7a89a3e757c23c609768398fd54111c` và CFA ghi nhận thời điểm gửi trong PostgreSQL.
- [x] Xác minh nút **Duyệt** qua bot Telegram thật trên attempt 9. Lúc 20:51 giờ Việt Nam, PostgreSQL ghi đúng một sự kiện `PROMOTION_APPROVED` và trạng thái `PROMOTE_APPROVED`, với reviewer đúng cấu hình, quyết định trong thời hạn và image SHA khớp yêu cầu.
- [x] Kiểm thử **Từ chối** qua bot Telegram thật. Audit `78` ghi `PROMOTION_REJECTED`, chuyển `NEEDS_HUMAN` và AWS SSM xác nhận 0 lệnh cho lượt này.
- [x] Kiểm thử hết hạn qua bot Telegram thật. Audit `79` ghi `PROMOTION_EXPIRED`, chuyển `NEEDS_HUMAN` và AWS SSM xác nhận 0 lệnh cho lượt này.
- [x] Triển khai production lên EC2 sau `PROMOTE_APPROVED` cho đúng đích và image. Audit `74` xác nhận luồng thành công. Các ca nghiệm thu còn lại nằm ở mục **Production trên AWS EC2**.

#### Cấu hình bot demo trên máy local

1. Tạo bot riêng cho CFA qua [@BotFather](https://t.me/BotFather), mở chat riêng với bot và gửi `/start`.
2. Trước khi bật polling của CFA, lấy `message.chat.id` và `message.from.id` của tin `/start`. Chạy đoạn PowerShell sau và nhập token tại prompt. [Telegram Bot API](https://core.telegram.org/bots/api#getupdates)

   ```powershell
   $secureToken = Read-Host 'token bot telegram' -AsSecureString
   $botToken = [Net.NetworkCredential]::new('', $secureToken).Password
   try {
       $updates = Invoke-RestMethod -Method Post -Uri ('https://api.telegram.org/bot' + $botToken + '/getUpdates') `
           -ContentType 'application/json' -Body '{"allowed_updates":["message"]}' -ErrorAction Stop
       $updates.result | ForEach-Object {
           if ($_.message.text -eq '/start') {
               [PSCustomObject]@{ chat_id = $_.message.chat.id; reviewer_id = $_.message.from.id }
           }
       }
   } catch { Write-Warning 'Không lấy được cập nhật Telegram. Kiểm tra token và gửi lại /start.' }
   finally { Remove-Variable botToken, secureToken }
   ```

3. Điền `TELEGRAM_BOT_TOKEN`, `TELEGRAM_CHAT_ID`, `TELEGRAM_REVIEWER_ID` trong `.env.local`. Bật `CFA_TELEGRAM_ENABLED=true` và giữ `CFA_ORCHESTRATOR_ENABLED=true`. Giữ `TELEGRAM_APPROVAL_TIMEOUT_MINUTES=30` hoặc đặt `1` để demo hết hạn.
4. Khởi động lại CFA bằng `dev.local.ps1` và chạy một build-image attempt mới. Dùng hai lượt riêng để thử **Duyệt** và **Từ chối**. Đối chiếu `PROMOTE_APPROVED` hoặc `NEEDS_HUMAN` và `payload.image` trong `orchestrator_event`. Để một yêu cầu hết hạn để kiểm tra `PROMOTION_EXPIRED`.

### 2. Lọc webhook và truyền dữ liệu theo SHA

- [x] Lưu `workflow_run` cùng đường dẫn và loại sự kiện trước khi lọc (migration V5). Deploy chỉ bắt đầu khi lượt `push` mới nhất của cả Playwright và build-image đều `completed/success` cho cùng repo, nhánh và `head_sha`. PostgreSQL chỉ tạo một lượt Orchestrator cho mỗi build-image run/attempt, kể cả khi nhận delivery trùng đồng thời. Bộ Maven pass 38/38, gồm kiểm thử đảo thứ tự, CI fail và khác repo/nhánh/SHA trên PostgreSQL thật.
- [x] Xác minh cổng ghép SHA bằng webhook GitHub thật sau khi nạp V5 vào CFA demo. [Build-image attempt 10](https://github.com/nblfrommars/ci-sandbox/actions/runs/45483547344/attempts/10) pass lúc 21:02 giờ Việt Nam và đã lưu PostgreSQL, với 0 lượt Orchestrator. Khi [Playwright attempt 2](https://github.com/nblfrommars/ci-sandbox/actions/runs/45483547182/attempts/2) pass lúc 21:04 cho cùng SHA `7bfeca3…`, CFA ghi `START_DEPLOY` cho build-image attempt 10 và đi tới `PROMOTE_PENDING`. Phát lại delivery build-image với body và chữ ký gốc trả HTTP 202. Worker đã xử lý lại bản ghi `pipeline_run`. PostgreSQL vẫn có đúng một lượt Orchestrator và một `START_DEPLOY`.
- [x] Thêm migration V6 để lưu khoảng `before` → `after` từ webhook `push` có chữ ký. CFA lưu kết quả CI trước khi lọc và kiểm tra lại nếu webhook `push` tới sau hai workflow. Bộ lọc dùng GitHub Compare cho toàn bộ khoảng push, bỏ qua `ai/tests-*` và thay đổi chỉ trong `ai-generated/`. Rename xét cả hai đường dẫn. Nếu thiếu khoảng SHA, có nhiều SHA gốc xung đột, hoặc Compare thiếu dữ liệu, CFA ghi lý do vào `orchestrator_gate_check` và dừng. Maven pass 44/44 với PostgreSQL thật, webhook ký bằng fixture và phản hồi Compare giả lập.
- [x] Bật **Push** trên GitHub App, giữ **Workflow run** và nạp migration V6. Push thật `0667288` trên nhánh tạm chỉ thêm một spec trong `ai-generated/`. [Playwright](https://github.com/nblfrommars/ci-sandbox/actions/runs/46437390370) và [build-image](https://github.com/nblfrommars/ci-sandbox/actions/runs/46437390215) đều pass. CFA lưu cả hai kết quả, ghi `GENERATED_TESTS_ONLY` và không tạo lượt Orchestrator.
- [x] Push thật `fb1ea1e` trên cùng nhánh tạm có thay đổi trong `app/src/App.tsx`. [Playwright](https://github.com/nblfrommars/ci-sandbox/actions/runs/46437706714) và [build-image](https://github.com/nblfrommars/ci-sandbox/actions/runs/46437706899) đều pass. CFA ghi đúng một `START_DEPLOY`, deploy image theo SHA, rồi ghi `TEST_PASSED` và `PROMOTE_PENDING`. Nhánh tạm đã xóa sau khi kiểm thử. Workflow tạm chỉ publish tag SHA.
- [x] Mở [PR test #10](https://github.com/nblfrommars/ci-sandbox/pull/10) qua endpoint nội bộ của CFA từ `ai/tests-v6-smoke-1130`, chỉ thêm một spec trong `ai-generated/`. [Playwright run 46438916322](https://github.com/nblfrommars/ci-sandbox/actions/runs/46438916322) pass, webhook `completed` trả HTTP 202 và PostgreSQL lưu `pull_request / success` cho PR #10. Số lượt Orchestrator và bản ghi kiểm tra deploy đều bằng 0. Đã đóng PR và xóa nhánh tạm.
- [x] Tái sử dụng GitHub Compare để truyền `head_sha`, `changed_files` và `diff_summary` vào task Test Agent. Tóm tắt chứa đường dẫn, trạng thái và số dòng thêm/xóa, ưu tiên file app và giới hạn ở 12 file. Lọc tên đường dẫn có dấu hiệu nhạy cảm. Nội dung patch không đi vào prompt. Test chỉ được gọi sau khi Deploy xác nhận đúng image SHA và `healthy`, nếu thiếu hoặc sai thì audit `staging_sha_unverified` và chuyển `NEEDS_HUMAN`. Maven pass 49/49, gồm kiểm thử dữ liệu tới stdin của OpenClaw giả lập.
- [x] Kiểm thử OpenClaw thật trên nhánh tạm với nút **Reset** ở commit `205417a`. [Playwright CI](https://github.com/nblfrommars/ci-sandbox/actions/runs/46442128658) và [build-image](https://github.com/nblfrommars/ci-sandbox/actions/runs/46442128946) đều pass. CFA chuyển đúng `head_sha`, `app/src/App.tsx`, `app/src/CounterResetButton.tsx` và tóm tắt `modified +2/-0`, `added +3/-0` cho Test Agent. Ca demo cung cấp thêm snapshot trợ năng lấy trực tiếp bằng Playwright vì Playwright MCP chưa đăng ký. Agent tự viết spec tăng bộ đếm lên `1`, bấm **Reset** và xác nhận về `0`. Audit ghi `TEST_PASSED → PROMOTE_PENDING`. Chạy lại nguyên spec trên image mới được `1 passed (3.4s)`. Đối chứng trên image cũ thiếu Reset ra `1 failed`. Đã xóa nhánh và spec tạm, khôi phục staging về `7bfeca3`, xác nhận các spec local có sẵn giữ nguyên.
- [x] Kiểm tra lại ca Reset với Playwright MCP trong [build-image run 46442128946, attempt 2](https://github.com/nblfrommars/ci-sandbox/actions/runs/46442128946/attempts/2). Trace cho thấy Test Agent gọi `browser_navigate`, `browser_snapshot`, `write_test` và `run_tests`. Spec do agent sinh dùng `page.goto('/')` với `baseURL` của Playwright, bấm **Reset** và xác nhận bộ đếm về `0`. Chạy lại spec độc lập được `1 passed (4.0s)`.
- [x] Xác minh audit của ca Reset với Playwright MCP. Attempt 2 ghi `TEST_NEEDS_HUMAN:invalid_reply` vì agent trả `output` kiểu boolean và đặt `passed` ngoài `output`. Sau khi sửa prompt và playbook để nêu rõ JSON contract, [attempt 3](https://github.com/nblfrommars/ci-sandbox/actions/runs/46442128946/attempts/3) nhận webhook HTTP 202, deploy đúng SHA `205417a` và Test Agent tự đọc snapshot, sinh spec rồi chạy Playwright. CFA ghi `TEST_PASSED → PROMOTE_PENDING` kèm đường dẫn spec và đã gửi yêu cầu duyệt thử nghiệm qua Telegram. Maven pass 49/49. Đã xóa đúng spec tạm, đưa staging về image `7bfeca3` và khôi phục CFA theo dõi nhánh `main`.
- [x] Truyền URL và health đã xác minh từ Deploy sang Test. CFA đối chiếu URL với registry và kiểm tra URL xác nhận trong phản hồi Test. Runner đặt URL này làm Playwright `baseURL` và tắt `webServer` khi chạy staging. Chạy hai test hiện có trên staging thật đều pass. Ca fail có chủ đích xác nhận runner dùng đúng URL, trả đoạn cuối output đã lọc và mã tham chiếu ảnh chụp cục bộ.
- [x] Thêm `existing_tests` từ checkout đã cấu hình và hướng dẫn Test Agent tái sử dụng spec phù hợp. CFA ghi bằng chứng lỗi đã lọc vào audit và chuyển SHA, tên test, `test_path`, output cuối và mã artifact nếu có sang Triage. Maven pass 52/52, gồm kiểm thử inventory, URL sai và nội dung bàn giao. Gọi Triage riêng qua OpenClaw với bằng chứng từ ca fail có chủ đích. Sau khi thêm ví dụ JSON, lượt thử lại trả `status: ok`, đúng `task_id` và phân loại assertion cố tình sai là `STALE_TEST`.
- [x] Gọi riêng Test Agent qua OpenClaw để xác minh tái sử dụng một spec. Trace xác nhận agent chọn `tests/counter.spec.ts` từ `existing_tests`, truyền đúng `relative_path` và `staging_url` vào `run_tests`, trả kết quả pass và không gọi `write_test`.
- [x] Kiểm tra luồng bàn giao mới qua webhook GitHub thật ở [build-image run 46442128946, attempt 4](https://github.com/nblfrommars/ci-sandbox/actions/runs/46442128946/attempts/4). Webhook `completed` trả HTTP 202. Audit PostgreSQL `48` ghi `DEPLOY_SUCCEEDED → TEST_FAILED → TRIAGE_STALE_TEST`. Test Agent nhận đúng URL, SHA `205417a`, trạng thái `healthy` và danh sách spec. Task Triage nhận cùng SHA, tên test, `test_path`, 800 ký tự log đã lọc và mã artifact `ci-failure-testgen-ss6mhija`. Đã kiểm tra ảnh chụp tồn tại và header giả lập đã bị lọc. Bộ điều khiển ca thử chặn gọi Heal Agent sau verdict, nên audit kết thúc bằng `HEAL_FAILED → NEEDS_HUMAN`. Đã xóa spec tạm, đưa staging về `7bfeca3` và khôi phục CFA theo dõi `main`.

### 3. Hoàn thiện STALE_TEST và APP_BUG mặc định

- [x] Triển khai vòng test → triage → heal → test tối đa 3 lần và lưu từng `heal_round`. Test Agent đề xuất sửa một giá trị locator. CFA giữ method, role, tùy chọn và assertion, rồi chạy bản ứng viên bằng Playwright với image SHA được đối chiếu trước và sau. Maven pass 58/58, gồm hết vòng, đổi verdict sang `APP_BUG` hoặc `needs_human` và từ chối đề xuất đổi role/tùy chọn.
- [x] CFA chỉ publish bản ứng viên đã pass. PR đi qua `ai/tests-heal-<github_run_id>` vào `TEST_PR_PENDING`. Kiểm thử HTTP giả lập xác nhận tạo PR, cập nhật cùng PR và từ chối nhánh có file ngoài spec. Cổng công cụ của Test Agent dành cho khảo sát, sinh và chạy test.
- [x] Kiểm tra qua webhook GitHub thật tới PR heal. Attempt 1 dừng `NEEDS_HUMAN` vì bằng chứng chưa phân biệt được test lỗi thời với nút bị mất. Sau khi fixture xác nhận nút **Reset** tồn tại, [attempt 2](https://github.com/nblfrommars/ci-sandbox/actions/runs/46458214555/attempts/2) ghi trong audit `52` các mốc `TEST_FAILED → TRIAGE_STALE_TEST → HEALED_TEST_PASSED → TEST_PR_OPENED`. Playwright pass ngay vòng heal 1 trên image `205417a`. [PR demo #11](https://github.com/nblfrommars/ci-sandbox/pull/11) chỉ chứa một spec. Đối chiếu file trên GitHub xác nhận locator đổi từ `Reset preview` thành `Reset` và assertion được giữ nguyên. Đã đóng PR demo và xóa hai nhánh tạm sau khi kiểm tra.
- [x] Dọn ca thử heal. Đã xóa spec tạm, khôi phục staging về image `7bfeca3` và đưa CFA về theo dõi `main`. Staging trả HTTP 200. CFA, PostgreSQL và RabbitMQ đều báo `UP`.
- [x] Xác minh Playwright CI của bản heal trên nhánh đích có bật `pull_request`. [PR kiểm thử #12](https://github.com/nblfrommars/ci-sandbox/pull/12) dùng đúng commit `600b520` do CFA tạo ở PR #11 và nhánh đích tạm `master` tại `205417a`. [Playwright run 46461790183](https://github.com/nblfrommars/ci-sandbox/actions/runs/46461790183) pass. Webhook `completed` trả HTTP 202 và PostgreSQL lưu `pull_request / completed / success` cho PR #12, với 0 lượt Orchestrator và 0 bản ghi kiểm tra deploy. Staging giữ image `7bfeca3`. Đã đóng PR kiểm thử và xóa hai nhánh tạm sau khi xác minh.
- [x] Triển khai rollback của `APP_BUG` mặc định với hai image SHA. CFA ghi kết quả và chỉ đánh dấu thành công nếu rollback xác nhận image trước đó và `healthy`. Cảnh báo Telegram lấy bằng chứng test đã lọc, mã artifact, link run và kết quả rollback từ audit. Migration V7 lưu hàng chờ cùng transition và hỗ trợ gửi lại khi bot lỗi. Maven pass 60/60, gồm rollback bị từ chối và cảnh báo Telegram giả lập có retry.
- [x] Kiểm thử `APP_BUG` mặc định qua [build-image run 46463340483, attempt 3](https://github.com/nblfrommars/ci-sandbox/actions/runs/46463340483/attempts/3). Fixture Reset mong đợi bộ đếm về `0` và quan sát `2` trong 15 lần đọc của assertion có chờ. Ca thử dùng runner Playwright trực tiếp trên staging và đưa kết quả thực vào CFA. Audit `55` ghi `TEST_FAILED → TRIAGE_APP_BUG → ROLLBACK_SUCCEEDED → NEEDS_HUMAN`. Docker xác nhận từ image lỗi `6c80257` về `7bfeca3`, trạng thái `healthy`. Bot xác nhận tin `11` có link run và bằng chứng lỗi. Đã xóa spec và nhánh demo, khôi phục CFA theo dõi `main`.
- [x] Đã push phần rollback `APP_BUG`, cảnh báo Telegram và bằng chứng kiểm thử lên `origin/main` của repo CFA tại [commit `d8922a7`](https://github.com/nblfrommars/ci-failure-analyzer/commit/d8922a75eef8c4ecd557a1494a831b20443ff2c9).
- [x] Kiểm tra quyền runtime của Test Agent trên OpenClaw 2026.11.5. Áp allowlist MCP, chặn shell ở tool policy, `exec.mode=deny` và host approvals của riêng agent `test`. Gateway từ chối shell, deploy và công cụ mở PR. Sau khi khởi động lại, phiên Test Agent mới chạy pass `tests/counter.spec.ts`, trace thấy browser snapshot và `testgen-mcp__run_tests`. Trace của ca timeout ở audit `53` và phiên kiểm tra mới cùng dùng `exec` với đối số `code` của Code Mode. Đối số lệnh shell `command` vắng mặt trong hai trace.
- [x] Chạy lại ca `APP_BUG` ngày 2026-12-01 từ webhook thật. [Build-image run 46665690990](https://github.com/nblfrommars/ci-sandbox/actions/runs/46665690990) và Playwright CI pass trên cùng SHA `6c80257`. Test Agent gọi `testgen-mcp__run_tests`, trả `failed` đúng hợp đồng JSON và chuyển bằng chứng `Count is 2` đến Triage. Trace Test Agent chỉ ghi kiểu `code` ở công cụ Code Mode. Audit `57` ghi `TEST_FAILED → TRIAGE_APP_BUG → ROLLBACK_SUCCEEDED → NEEDS_HUMAN`. Docker xác nhận staging về `7bfeca3` ở trạng thái `healthy`; Telegram xác nhận tin nhắn `12`. Đã dọn nhánh và spec tạm, khôi phục CFA theo dõi `main`.

### 4. Analyzer Agent, thống kê và thông báo Telegram

- [x] Chốt môi trường phát triển dùng Gemini API cho mọi lời gọi LLM của CFA, theo D16. Classifier và EvalRunner dùng Gemini 3.5 Flash-Lite. Sau khi khởi động lại CFA, EvalRunner phân loại đúng một ca npm E404 giả lập và health trả `UP`. Maven pass 60/60.
- [x] Cấu hình Deploy, Test, Triage và Analyzer trên OpenClaw dùng Gemini 3.5 Flash-Lite, với danh sách fallback rỗng cho cả model chính và model phụ. Lượt kiểm tra kết nối của Deploy và Test ghi `PONG` cùng model Google trong transcript. Hai CLI chờ phản hồi hết 95 giây trong lượt này.

- [x] Kiểm thử riêng Analyzer trên OpenClaw/Gemini qua MCP chỉ đọc. Log CI demo npm E404 trả `dependency/package_resolution`. Log deploy giả lập trong schema PostgreSQL cô lập trả `deploy/registry_auth`. Đã đối chiếu số dòng bằng chứng, xác minh thông tin xác thực giả lập được che và ca thiếu log trả `needs_human`.
- [x] Nối CI fail và deploy fail vào Analyzer. Migration V8 lưu bộ bằng chứng đã lọc, trạng thái, nhóm/mã nguyên nhân, thời điểm và số dòng tương ứng theo run/attempt hoặc sự kiện audit. Webhook CI demo `42748178129` attempt 1 được phát lại hai lần với chữ ký hợp lệ, nhận HTTP 202. CFA tải log thật qua GitHub API và Gemini trả `dependency/package_resolution` với một bản ghi và một lượt Analyzer. Kiểm thử deploy dùng webhook có chữ ký và lỗi Docker giả lập trong PostgreSQL Testcontainers, gồm lọc secret và từ chối số dòng ngoài bằng chứng.
- [x] Kiểm thử lỗi Docker có kiểm soát qua [build-image 46665690990, attempt 2](https://github.com/nblfrommars/ci-sandbox/actions/runs/46665690990/attempts/2). GitHub App gửi `workflow_run` và ngrok ghi HTTP 202. CFA ghi audit `59` với `DEPLOY_FAILED`, SHA `6c802575f` và log kết nối Docker. Gemini lưu analysis `3` với mã `deploy/docker_daemon`, bằng chứng dòng 1–2 và một lượt phân loại. Telegram xác nhận cảnh báo deploy `message_id=13`.
- [x] Tổng hợp tối đa 10 nhóm nguyên nhân theo repo và khoảng thời gian, từ kết quả Analyzer đã xác nhận. Mỗi workflow run chỉ tính một lượt cho cùng giai đoạn/mã nguyên nhân dù có nhiều attempt. Kiểm thử PostgreSQL bao phủ retry, repo khác và hai biên thời gian.
- [x] Thêm lệnh Telegram `/failure_stats [số ngày]` trong đúng chat và cho đúng reviewer đã cấu hình. Mặc định 7 ngày, chấp nhận 1–90 ngày. Báo cáo có số lượt, link GitHub Actions mẫu và audit ID nếu có. Maven pass 65/65.
- [x] Telegram xác nhận bản thống kê 7 ngày `message_id=14` gửi vào chat demo đã cấu hình. Bản kiểm thử dùng dữ liệu thật có nhóm lỗi CI `package_resolution` và deploy `docker_daemon`, số lượt, link GitHub Actions và audit ID. Bộ test xác minh lệnh chỉ phản hồi cho reviewer trong chat đã cấu hình và báo cáo dùng tin nhắn văn bản.
- [ ] Chốt lịch gửi thống kê định kỳ **[MỞ]**. Reviewer có thể lấy báo cáo ngay bằng `/failure_stats`.

### 5. Fix Agent tùy chọn theo repo

- [x] Thêm `features.fix_agent_enabled` mặc định `true` và `fix.allowed_files`. Repo có thể tắt bằng `false`. Kiểm tra nhánh dự kiến `ai/fix-<audit_id>`, allowlist từng file và từ chối secret, workflow CI, Dockerfile, cấu hình production và spec test.
- [x] Ghi quyết định đủ điều kiện sửa vào audit `APP_BUG` và deploy. Lỗi deploy ngoài phạm vi repo hoặc thiếu bằng chứng chuyển `NEEDS_HUMAN` sau Analyzer, với một cảnh báo Telegram từ sự kiện `DEPLOY_FAILED`. Maven pass 86/86 và CFA đã nạp cấu hình mới.
- [x] Nối Fix Agent Gemini với backend tạo draft PR. Agent đề xuất một đoạn thay thế trong file đã được duyệt. CFA kiểm tra SHA gốc, commit cha và toàn bộ diff trước khi tạo nhánh `ai/fix-<audit_id>`. Migration V9 lưu commit ứng viên, PR và audit `FIX_PR_PENDING`. Kiểm thử GitHub API giả lập và PostgreSQL xác nhận chặn base SHA cũ, symlink, diff ngoài phạm vi và nhánh có commit khác. Lượt thử lại dùng cùng commit và nhận lại PR đã tồn tại.
- [x] Fix Agent chạy qua OpenClaw/Gemini và adapter Java với lỗi Reset giả lập. Trace ghi model Google và 0 kết quả tool. GitHub App đọc được file thật `app/src/App.tsx` tại SHA `7bfeca3` của `main`. CFA đã chạy migration V9 và báo `UP`. Maven pass 93/93, gồm luồng `APP_BUG` và deploy dùng đúng các dòng Analyzer viện dẫn.
- [x] Xác minh [draft PR #13](https://github.com/nblfrommars/ci-sandbox/pull/13) trên nhánh demo `cfa-fix-smoke-1201`. GitHub App gửi hai webhook CI thành công, CFA deploy SHA lỗi `aa70fa8`. Fixture Playwright kiểm tra Reset trên staging và xác nhận bộ đếm về 2 thay vì 0. Audit `60` ghi `TRIAGE_APP_BUG → ROLLBACK_SUCCEEDED → FIX_PR_OPENED`, trạng thái `FIX_PR_PENDING`. PR có nhánh `ai/fix-60`, SHA ứng viên `4230a03` và diff chỉ sửa `app/src/App.tsx`. Phát lại webhook build gốc có chữ ký trả HTTP 202 và giữ đúng một PR.
- [x] Kiểm tra thủ công ứng viên của PR #13 sau [Build image](https://github.com/nblfrommars/ci-sandbox/actions/runs/46684088943) và [Playwright CI](https://github.com/nblfrommars/ci-sandbox/actions/runs/46684109225) cùng pass. Cả hai webhook hoàn tất đã lưu đúng repo, PR, nhánh và SHA. Webhook build đầu nhận HTTP 502 lúc CFA khởi động lại, GitHub App gửi lại thành công. Image `4230a03` đạt `healthy`, Playwright chạy lại Reset và xác nhận bộ đếm về 0. Đã khôi phục staging về `7bfeca3` và CFA theo dõi `main`. PR giữ trạng thái draft, audit giữ `FIX_PR_PENDING` để kiểm thử nối webhook tự động ở bước sau.
- [x] Chạy thử `APP_BUG` qua Fix Agent trên repo bật tính năng: draft PR #13 đã được tạo, CI Build image và Playwright cùng pass, CFA tự deploy SHA ứng viên, chạy lại `tests/counter.spec.ts` thành công, audit `60` sang `FIX_REVIEW_PENDING`, Telegram gửi xác nhận và staging được khôi phục về `7bfeca3`.
- [x] Đã kiểm thử nhánh deploy fail có bằng chứng thuộc allowlist bằng fixture và webhook thật (audit `73`, PR `#16`). Kiểm thử eligibility bao phủ GHCR auth, Docker daemon, rate limit và thiếu bằng chứng. Audit thật `59`, `62`, `72` ghi các ca lỗi ngoài phạm vi hoặc thiếu bằng chứng.
- [x] Nối webhook CI đã lưu với ứng viên `ai/fix-*` theo repo, run gốc, PR, nhánh và SHA. V10 lưu lượt xác minh theo audit và SHA, dùng kết quả Playwright PR cùng Build image từ push đúng nhánh. Kiểm thử PostgreSQL bao phủ webhook trùng, SHA cũ, sai PR và worker mới tiếp tục từ dữ liệu đã lưu.
- [x] Tự deploy SHA ứng viên đã xanh, chạy lại spec Playwright, rồi khôi phục image staging trước kiểm thử. Lượt thành công đưa audit sang `FIX_REVIEW_PENDING`. Lỗi đủ điều kiện dùng cùng draft PR và cập nhật nhánh theo fast-forward. Khi hết 3 vòng hoặc lỗi ngoài phạm vi, CFA giữ kết quả theo từng SHA, chuyển `NEEDS_HUMAN` và báo Telegram. Maven pass 96/96. Ca 3 vòng và chống ghi nhánh trùng dùng fixtures.
- [x] Chạy tự động với [draft PR #13](https://github.com/nblfrommars/ci-sandbox/pull/13). CFA lấy lại hai kết quả CI có sẵn cho SHA `4230a03`, chạy fixture Reset và đưa audit `60` sang `FIX_REVIEW_PENDING`. Giữ audit lần runner từ chối spec thường, sau đó sửa CLI và xếp lại cùng ứng viên ở vòng 1. Telegram xác nhận tin `17`, staging khôi phục về `7bfeca3`.
- [x] Push workflow trigger cho `main` và `ai/fix-*` tại commit `beb369b`; workflow build chạy thành công trên cả hai loại nhánh, và đã xóa nhánh smoke. Kiểm tra Orchestrator sau đó phát hiện metadata action gắn SHA rút gọn: audit `62` với build run `46695109943` chuyển `DEPLOY_FAILED → NEEDS_HUMAN` do `manifest unknown`, vì CFA pull tag SHA đầy đủ. PR #13 và nhánh `ai/fix-60` không bị thay đổi trong thử nghiệm nhánh.
- [x] Sửa tag thành `type=sha,format=long,prefix=sha-` và push tại commit `ae53345`. Build-image run `46696843993` và Playwright run `46696843891` cho SHA `ae533452b794b5c5ac4c4665f52c4c1c082c72f0` pass. CFA audit `63` xác nhận kéo đúng full-SHA image, deploy và health `healthy`; Test Agent pass và audit đang `PROMOTE_PENDING`. Staging hiện dùng image này làm baseline. `latest` chỉ bật trên nhánh mặc định.
- [x] Xác minh trigger `ai/fix-*` bằng nhánh tạm `ai/fix-workflow-smoke-20261201`: push commit `6c5060a` kích hoạt [Build and publish image run 46695510086](https://github.com/nblfrommars/ci-sandbox/actions/runs/46695510086) và kết thúc `success`. Ca này xác nhận trigger, chưa xác nhận tag full SHA; nhánh smoke đã được xóa.
- [x] Kiểm thử vòng cập nhật thật trên cùng [PR #13](https://github.com/nblfrommars/ci-sandbox/pull/13), với registry tạm khớp base `cfa-fix-smoke-1201`. Seed audit `60` ở vòng 2 bằng commit hồi quy `8b81026` (chỉ sửa `app/src/App.tsx`); Build image run `46698446954` và Playwright run `46698463126` pass. Spec Reset bổ sung chỉ nằm local và được khôi phục sau lượt test. CFA deploy ứng viên, E2E staging bắt lỗi `Count is 2` kèm bằng chứng `app/src/App.tsx:32`, Triage trả `APP_BUG`; Fix Agent fast-forward cùng PR lên SHA `74f6ed9` ở vòng 3. Build image run `46700621839` và Playwright run `46700634681` pass; E2E staging pass, audit `60` về `FIX_REVIEW_PENDING`. Staging khôi phục về baseline `ae53345`; CFA được trả về registry `main` và health `UP`.
- [x] PR #13 được review và merge tại commit `b59aa84` vào `cfa-fix-smoke-1201`. Đây là nhánh smoke, chưa phải `main`. Compare với `main` cho thấy nhánh smoke còn khác ở `.github/workflows/build-image.yml`, `.github/workflows/playwright.yml` và `app/src/App.tsx`; không coi lần merge này là phát hành thay đổi lên `main`.
- [x] Kiểm thử nhánh deploy fail bằng `WorkflowRunGateIntegrationTest` và `FixEligibilityTest`: Maven pass 19/19. Ca `missing_config` chỉ trích dẫn `app/src/App.tsx:4` đi qua eligibility, Fix Agent nhận đúng dòng bằng chứng và mở draft PR fixture; log thiếu bằng chứng và `registry_auth` bị từ chối. `FixEligibilityTest` xác nhận `docker_daemon`, `registry_auth`, `registry_pull`, `provider_rate_limit`, `network_error`, thiếu/đa nghĩa đường dẫn không đủ điều kiện dù có đường dẫn allowlist.
- [x] Xác minh webhook deploy fail thật audit `62`: Analyzer phân loại `registry_pull`, eligibility trả `deploy_cause_outside_repo_scope`, audit sang `NEEDS_HUMAN`; không mở Fix PR. CFA vẫn `UP`, staging giữ image baseline healthy.
- [x] Xác minh live deploy failure thuộc source code qua Fix Agent trên `ci-sandbox`: audit `70` (attempt 7) ghi log `app/backend/server.mjs:7`, Analyzer `healthcheck_failed`, mở PR #15; build-image và Playwright CI pass. Sau merge, audit `71` deploy merge SHA `76e5bf8` và Test Agent pass. Pre-merge FixValidation còn chưa xác minh; production deploy chờ cấu hình đích.

## Cập nhật 2026-12-02 — backend health check cho ci-sandbox

- [x] Tạo nhánh `feat/backend-healthcheck-demo` từ `origin/main` trong `ci-sandbox`; giữ nguyên file untracked `app/e2e/tests/ai-generated/counter-interactive.spec.ts` của chủ dự án.
- [x] Thêm Node backend `/api/health` vào image hiện có; Nginx proxy `/api/` tới backend và Docker/Compose health check kiểm tra endpoint backend thay vì trang tĩnh.
- [x] Thêm công tắc `BACKEND_STARTUP_FAILURE` để chủ động tạo lỗi startup tái lập được; log ghi đúng đường dẫn allowlist `app/backend/server.mjs:7` nhằm cung cấp bằng chứng nguồn cho eligibility.
- [x] Khi Compose deploy không healthy, `deploy-mcp` lấy thêm log container để Analyzer nhận stack/evidence thay vì chỉ thông báo chung “unhealthy”.
- [x] Thêm `app/backend/server.mjs` vào allowlist Fix Agent của `ci-sandbox`.
- [x] Build image cục bộ bằng Docker; kiểm tra `/api/health` trả `healthy`, backend startup lỗi tạo log source evidence và health check chuyển `unhealthy` bằng hai container cô lập. Chưa kiểm tra GitHub Actions hoặc webhook thật.
- [x] Xác minh code-path FixValidation trước review trong integration tests: CI ghép theo đúng PR/SHA, deploy image candidate, chạy Playwright trên staging fixture, restore baseline và chuyển audit sang `FIX_REVIEW_PENDING`; GitHub PR guard chỉ chấp nhận PR còn open/draft. Maven pass 6/6 (`FixValidationIntegrationTest`, `GitHubFixPullRequestTest`).
- [x] Chạy toàn bộ test CFA trên mã nguồn của `main` sau merge PR #2 (`3337387`). Lượt đầu có một lỗi trong fixture registry cũ vì còn sót dòng `.mjs` sau khi bỏ khối `fix`. Sau khi sửa fixture và thêm kiểm tra allowlist cho `app/backend/server.mjs`, `mvn test` pass 96/96.
- [x] Khởi động CFA với mã nguồn khớp `main` sau merge PR #3 (`e001602`). Actuator, PostgreSQL và RabbitMQ báo `UP`. OpenClaw Gateway kiểm tra kết nối thành công. Gửi `ping` có chữ ký qua ngrok đến `/webhooks/github` và nhận HTTP 200 `pong`.
- [x] Xác minh FixValidation trên webhook thật trước merge. Audit `73` nhận attempt 2 của build `46878897767`, dùng bằng chứng `app/backend/server.mjs` để mở [draft PR #16](https://github.com/nblfrommars/ci-sandbox/pull/16) với base là nhánh thử. Build `46880697696` và Playwright CI `46880709643` của ứng viên `1b5b868` pass. FixValidation deploy đúng image SHA, chạy `tests/counter.spec.ts` thành công, ghi `FIX_VALIDATED` → `FIX_REVIEW_PENDING` với `staging_restored=true`. Staging trở về SHA `76e5bf8` và healthy.
- [x] Chạy ca lỗi khởi động backend trên nhánh thử `cfa-backend-draft-smoke-1202` (`611baa3`). Build và Playwright CI pass. Audit `72` ghi `DEPLOY_FAILED` và Analyzer trả `healthcheck_failed`. Stack trace có `app/backend/server.mjs`, nhưng Analyzer chỉ trích lỗi proxy nên CFA ghi `NEEDS_HUMAN` với `missing_source_evidence`. Đã khôi phục staging về SHA `76e5bf8`.
- [x] Sau ca thử, khởi động lại CFA với registry mặc định theo dõi `main`. CFA báo `UP`, staging báo `healthy`, và GitHub xác nhận PR #16 còn draft với cả hai check thành công.
- [x] Sau merge PR #15, build-image `46725638265` và Playwright CI `46725638129` pass. Audit `71` deploy image merge SHA `76e5bf8` lên staging, Test Agent trả `TEST_PASSED`; staging healthy. Telegram approval `0e6e9242-69e0-42fa-8dca-df9a7f28062f` đã được duyệt, audit `PROMOTE_APPROVED`. Production deploy chưa triển khai vì registry hiện chỉ cấu hình `local-compose` cho staging.
- [x] Khởi động lại OpenClaw Gateway; log báo `ready` và attempt `68` xác nhận deploy-mcp mới đã thu thập stack backend. CLI `mcp probe` không chạy khi Gateway active vì chỉ hỗ trợ offline, không ảnh hưởng lượt Orchestrator.
- [x] Restart CFA Spring Boot in the background after adding `.mjs` support to Fix Agent allowlist validation; `/actuator/health` is `UP`, Orchestrator and Telegram are enabled. Registry loaded `app/backend/server.mjs`; staging was healthy at baseline SHA `d8b5272` after restart (current post-merge image is recorded under audit `71`).

## Production trên AWS EC2 — 2026-12-02

**[ĐÃ CHỐT]** Đích production cho demo `ci-sandbox` là một EC2 Linux x86_64 chạy Docker Compose. EC2 chỉ chạy app từ image GHCR. CFA, OpenClaw, PostgreSQL, RabbitMQ và staging tiếp tục chạy trên máy local. CFA gọi AWS Systems Manager Run Command sau khi người duyệt xác nhận qua Telegram.

- [x] **Chuẩn bị EC2.** Máy thực tế là `t3.small` ở Sydney (`ap-southeast-2`), chạy Ubuntu 24.04 `x86_64`. Đã kết nối qua Session Manager bằng profile `ci-sandbox-ec2-ssm`. Docker Compose `v5.8.1` và pull image GHCR cho commit `76e5bf8` thành công. SSM Agent `3.3.4793.0` đáp ứng yêu cầu truyền tham số qua biến môi trường. Chưa chạy container production.
- [x] **Chuẩn bị deploy và rollback.** Compose production và script cố định đã cài trên EC2. Script xác minh image GHCR, kiểm tra `/api/health`, lưu image khỏe và xử lý các tình huống rollback. Deploy thật thành công ở audit `74`, rollback đã kiểm chứng trên đích thử ở audit `75` và `80`.
  - Repo `ci-sandbox` giữ `deploy/production/compose.yml` và bind ứng dụng vào `127.0.0.1:5174`. CFA giữ `deploy/production/promote.sh` và `deploy/production/ssm-deploy.yml`. Document chỉ nhận commit SHA và digest đã xác minh từ staging, rồi gọi script cố định. Cài bản file đã review vào `/opt/ci-sandbox-production/` và đăng ký document `CfaDeployCiSandboxProduction` tại `ap-southeast-2` trước khi nối CFA.
  - Đã chép `compose.yml` và `promote.sh` vào `/opt/ci-sandbox-production/` qua Session Manager. `bash -n` trên EC2 báo thành công. Document `CfaDeployCiSandboxProduction` `Active` ở Sydney.
- [x] **Nối CFA vào SSM cho repo demo.** Worker dùng region, instance ID và SSM document đã cấu hình. Quyền gọi giới hạn theo document và instance. Quyết định phân quyền đã ghi tại mục 4.2 của [AGENTS.md](AGENTS.md).
  - Đã chuẩn bị mẫu IAM `deploy/production/iam-caller-policy.json` cho bên gọi CFA. `SendCommand` chỉ trỏ document và instance đã định, `GetCommandInvocation` chỉ đọc kết quả trong region Sydney. Cần cấu hình danh tính AWS riêng cho CFA với thông tin xác thực tạm thời trên máy local.
  - Đã xác minh profile `cfa-source` trên Windows bằng STS và đối chiếu role `cfa-production-deployer` với policy `CiSandboxProductionSsm`. Lượt audit `74` xác minh profile `cfa-production` gửi `SendCommand` thành công qua đúng document.
- [x] **Nối cổng duyệt production.** Telegram ghi rõ repo, đích và image đã qua E2E. CFA xử lý một lần cho đúng yêu cầu đã duyệt. Audit `74` dùng yêu cầu mới cho lần deploy EC2 đầu tiên. Các ca từ chối, hết hạn và duyệt lặp nằm ở audit `78–80`.
  - Đã thêm V11 và worker SSM trong CFA. Docker staging cung cấp container ID, image ID và digest trước và sau Playwright. CFA lưu bằng chứng vào cột riêng, chụp đích vào yêu cầu Telegram và kiểm tra lại khi nhận duyệt. Worker ghim version document `1`, lưu command ID trước khi theo dõi kết quả và báo Telegram khi deploy thành công hoặc cần người xử lý. Khi không xác nhận được lệnh đã gửi hay đã chạy xong, audit giữ trạng thái cần đối chiếu và chặn lượt mới để tránh deploy trùng.
  - `CFA_PRODUCTION_ENABLED` mặc định `false`. Khi nghiệm thu, đặt `CFA_PRODUCTION_INSTANCE_ID` và xác nhận process CFA đọc được profile `cfa-production`. Có thể đặt `CFA_PRODUCTION_AWS_EXECUTABLE` bằng đường dẫn AWS CLI nếu Windows chưa cập nhật PATH. Cần xác minh wiring và migration trước khi bật cờ.
  - `mvn test-compile` thành công với JDK 21. Migration V11 và lệnh SSM đã được kiểm chứng trên CFA local ở các mục nghiệm thu bên dưới.
- [x] **Kiểm tra V11 và cổng duyệt trong môi trường cô lập.** Flyway áp V11 trên PostgreSQL Testcontainers. 9 test Telegram và production pass với AWS CLI giả lập. Đã kiểm tra đích và digest trong yêu cầu duyệt, lượt cũ/từ chối/hết hạn không gửi lệnh, một lượt hợp lệ gửi đúng một lần, tiếp tục đọc kết quả bằng command ID, xử lý rollback được báo và dừng khi chưa xác nhận được lệnh. Digest đọc từ Docker staging khớp digest EC2 đã kéo cho commit `76e5bf8`.
  - Chạy lại toàn bộ `mvn test`, pass 100/100.
- [x] **Áp V11 lên CFA local.** Khởi động lại CFA với `CFA_PRODUCTION_ENABLED=false`. PostgreSQL ghi Flyway `11` thành công. CFA, PostgreSQL và RabbitMQ đều `UP`, staging `/api/health` trả `healthy`, bảng duyệt chưa có command ID SSM.
- [x] **Bật worker production cho lượt demo.** Đã xác minh profile `cfa-production`, SSM document version `1` ở Sydney và V11 trên CFA local. Khởi động CFA với cờ `CFA_PRODUCTION_ENABLED=true` cho tiến trình hiện tại, đích EC2 `i-02692bc293d192cc8`. CFA `UP` và log xác nhận `ProductionWorker` hoạt động. Đã yêu cầu rerun build `46725638265` của `main` (`76e5bf8`) để tạo yêu cầu duyệt mới.
- [x] **Nghiệm thu trên EC2.** Xác minh duyệt xong mới gọi SSM, image thực chạy khớp image đã duyệt, health check pass và audit ghi đủ SHA, instance, command ID và kết quả. Đã kiểm tra thêm ca từ chối, hết hạn, duyệt lặp và một ca lỗi health có kiểm soát để xác nhận rollback về image khỏe trước đó.
  - [x] Lần deploy thật đầu tiên thành công. Build `46725638265` attempt 2 chạy staging/E2E cho SHA `76e5bf8`. Audit `74` gửi yêu cầu Telegram mới ràng buộc EC2, document version `1` và digest `sha256:f19123fdd6e57868d85954859be3e1a5bcb7847215643601b6e36411dd6b7121`. PostgreSQL ghi `PROMOTION_APPROVED` trước `PRODUCTION_COMMAND_SUBMITTED` và lưu command ID. SSM trả `Success`, exit `0` và đúng SHA/digest đã duyệt. Audit `PRODUCTION_DEPLOYED` với status `healthy` và Telegram đã báo kết quả. Staging vẫn `healthy`.
  - [x] Kiểm chứng script rollback trên EC2 bằng Compose project `ci-sandbox-rollback-smoke-1202`, cổng loopback `5175` và file `last-healthy-image` riêng. Ca thử buộc health check thất bại chỉ với ứng viên `d8b5272` (`sha256:25b337a…`). Script trả exit `7` và `deploy_failed_rolled_back`, khôi phục đúng digest baseline `sha256:f19123f…`, endpoint thử trả `healthy`. SSM command `c0abd10e-9f2f-4140-a232-5a56ab10017d` ghi nhận đã dọn container thử, snapshot và health production giữ nguyên. Lượt đầu dừng trước khi tạo project vì shell mặc định không hỗ trợ `pipefail`, nên lượt xác minh chỉ định Bash.
  - [x] Xác minh thông báo Telegram và audit rollback qua toàn bộ luồng CFA trên đích thử có lượt duyệt riêng.
    - Đã tạo project `ci-sandbox-rollback-cfa` tại `127.0.0.1:5175` trên EC2 và kiểm tra baseline `sha256:f19123f…` healthy. Document thử `CfaVerifyCiSandboxRollback` version `1` đã Active. Profile `cfa-rollback-smoke` assume role riêng với quyền cho document thử. CFA đã chạy với đích thử và 6 test tích hợp pass, gồm ca worker thử không lấy yêu cầu duyệt production. Đã rerun build `46896813741` cho SHA `cb8d5c6` để tạo yêu cầu duyệt rollback mới.
    - Build `46896813741` attempt 2 và Playwright staging đã pass. Audit `75` gửi Telegram cho đích thử `CfaVerifyCiSandboxRollback`, SHA `cb8d5c6`, digest `sha256:2799024…`. Sau khi reviewer duyệt, CFA gửi SSM và ghi `PRODUCTION_FAILED` với `deploy_failed_rolled_back`, sau đó chuyển `NEEDS_HUMAN` và gửi Telegram lúc 21:13 ngày 2026-12-02 (giờ Việt Nam).
    - Kiểm tra trực tiếp trên EC2 xác nhận project thử đã trở về digest `sha256:f19123f…` và `/api/health` trả `healthy`. Đã dọn container và network của project thử. ID container, digest và health của production giữ nguyên. CFA đã `UP` với document production và staging `healthy`.
  - [x] Xác minh nút **Từ chối** qua bot Telegram thật. Build `46896813741` attempt 5 qua deploy staging và Playwright. Telegram gửi yêu cầu cho audit `78` với document thử `CfaVerifyCiSandboxRollback`. Sau khi reviewer bấm **Từ chối**, PostgreSQL ghi `REJECTED`, một sự kiện `PROMOTION_REJECTED`, trạng thái `NEEDS_HUMAN`, 0 sự kiện `PRODUCTION_COMMAND_SUBMITTED` và không có command ID. AWS SSM xác nhận 0 lệnh mang mã audit `78`.
    - Hai lần thử trước (attempts 3 và 4, audit `76` và `77`) dừng ở `DEPLOY_NEEDS_HUMAN` trước khi tạo yêu cầu duyệt. Staging vẫn báo `healthy`, còn log OpenClaw ghi nhận Gemini trả `503` và `429` trong lúc thử.
    - PostgreSQL ghi 0 yêu cầu duyệt và 0 sự kiện `PRODUCTION_COMMAND_SUBMITTED` cho hai audit. Lịch sử AWS SSM của document thử xác nhận 0 lệnh mang mã audit `76` hoặc `77`.
    - Kiểm tra lại trước attempt 5: API Gemini trả HTTP `200`. Phiên `health-probe-8f2147190a` chạy Deploy Agent qua OpenClaw với Gemini 3.5 Flash-Lite, trace ghi công cụ `deploy-mcp__health_check`, JSON trả `health=healthy`. Log của lượt kiểm tra không ghi `429` hoặc `503`.
  - [x] Xác minh yêu cầu duyệt Telegram tự hết hạn trên đích thử. Build `46896813741` attempt 6 qua deploy staging và Playwright. Bot gửi yêu cầu cho audit `79` lúc 21:56:40 ngày 2026-12-02 (giờ Việt Nam). Với cấu hình 1 phút tính từ lúc tạo yêu cầu, thời hạn còn 56 giây kể từ lúc bot gửi. PostgreSQL ghi `EXPIRED`, một sự kiện `PROMOTION_EXPIRED`, trạng thái `NEEDS_HUMAN` và 0 sự kiện `PRODUCTION_COMMAND_SUBMITTED`. AWS SSM xác nhận 0 lệnh mang mã audit `79`.
  - [x] Xác minh **Duyệt** lặp qua Telegram thật trên đích thử. Build `46896813741` attempt 7 qua staging và Playwright. Sau khi bot gửi yêu cầu audit `80`, log CFA ghi 4 lượt gọi truy vấn xử lý quyết định Telegram trong khoảng 22:04:38–22:04:59 (giờ Việt Nam). PostgreSQL ghi đúng một `PROMOTION_APPROVED` và một `PRODUCTION_COMMAND_SUBMITTED`. AWS SSM xác nhận đúng một lệnh cho audit `80`, ID `10dd00ad-9fe7-4718-a420-a39260510044` khớp PostgreSQL.
    - Ảnh chụp lần bấm lặp xác nhận Telegram hiển thị “Yêu cầu đã hết hạn, đã xử lý hoặc không tồn tại.” Audit ghi yêu cầu đã được duyệt ở lần bấm đầu.
    - Document thử trả `deploy_failed_rolled_back` và exit `7` theo kịch bản lỗi health có kiểm soát. Đã dọn Compose project thử, kiểm tra production vẫn `healthy` với cùng container và khôi phục CFA về document production, health `UP`.

- [x] **Nghiệm thu luồng Work items trên `ci-sandbox` ngày 2026-12-04.** React gọi `/api/work-items` từ backend Node. Playwright kiểm tra ca API trả dữ liệu và ca HTTP 404 có nút thử lại.
  - **Staging, audit `81`:** [Playwright CI](https://github.com/nblfrommars/ci-sandbox/actions/runs/47155468333) và [build image](https://github.com/nblfrommars/ci-sandbox/actions/runs/47155468570) cùng pass trên SHA `69865ff`. Webhook thật đưa CFA qua `DEPLOY_SUCCEEDED` và `TEST_PASSED` với `tests/work-items.spec.ts`. Yêu cầu duyệt hết hiệu lực khi đóng lượt smoke. Khi triển khai lại image này lên staging, `/api/health` trả `healthy`, `/api/work-items` trả 3 mục và Playwright pass 2/2.
  - **Production, audit `82`:** SHA `81909a2` trên `ci-sandbox/main` qua [Playwright CI](https://github.com/nblfrommars/ci-sandbox/actions/runs/47158385478) và [build image](https://github.com/nblfrommars/ci-sandbox/actions/runs/47158385463). CFA `f435172` ghi `DEPLOY_SUCCEEDED`, `TEST_PASSED` và `PROMOTION_APPROVED` lúc 00:10:10 giờ Việt Nam. Sau khi reviewer duyệt, AWS SSM trả `Success`, exit `0`, với SHA và digest khớp image đã kiểm chứng trên staging. CFA ghi `PRODUCTION_DEPLOYED` lúc 00:10:27 và Telegram xác nhận tin `51`.

- [ ] **Giảm input token gửi Gemini.** Thực hiện sau khi nghiệm thu luồng gọi API mới của `ci-sandbox`. Rút gọn `diff_summary` của Test Agent, giữ `head_sha`, danh sách file đổi và các đoạn diff liên quan. Giới hạn log gửi Triage và Analyzer vào các dòng quanh lỗi, giữ mã lỗi và bằng chứng dùng để phân loại. So sánh lượng input token trước và sau trên cùng ca thử khi có số liệu usage, đồng thời kiểm tra Playwright và kết quả phân loại.
