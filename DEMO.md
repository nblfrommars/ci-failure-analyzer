# Kịch bản demo CFA

## 1. Mục tiêu và thứ tự trình bày

CFA nhận webhook GitHub, lưu kết quả CI vào PostgreSQL và điều phối các agent trên OpenClaw. Deploy Agent kiểm tra staging, Test Agent dùng Playwright, Triage phân loại lỗi E2E, Analyzer đọc bằng chứng lỗi CI/deploy, Fix Agent đề xuất bản sửa trong phạm vi cho phép. Các công cụ được cấp qua Model Context Protocol (MCP). Người duyệt PR sửa code và duyệt riêng việc triển khai qua Telegram.

Bản đã nghiệm thu dùng Gemini 3.5 Flash-Lite qua API ở profile `cloud`. Môi trường suy luận dùng khi bảo vệ cần xác nhận với thầy theo D10 trong [AGENTS.md](AGENTS.md). Trong buổi demo, đọc tên profile đang chạy và nêu rõ môi trường thực tế.

| Ca | Phần cần cho thầy thấy | Bằng chứng đã có |
| --- | --- | --- |
| 1 | CI xanh → staging → Playwright → duyệt Telegram → EC2 | Audit `74`, AWS SSM `Success` |
| 2 | Test Agent khảo sát UI, sinh spec mới và chạy Playwright | PR ai-generated `#9` |
| 3 | `STALE_TEST` → sửa locator → chạy lại → PR test | Audit `52`, PR `#11` |
| 4 | `APP_BUG` → rollback staging khi Fix Agent tắt | Audit `57`, Telegram báo lỗi |
| 5 | Fix Agent tạo draft PR, xác nhận CI và E2E trước review | Audit `60` cho frontend, audit `73` và PR `#16` cho backend |
| 6 | Analyzer phân loại lỗi CI/deploy, Telegram báo và thống kê | Run `42751785320`, audit `59` |
| 7 | Người duyệt từ chối, SSM nhận 0 lệnh | Audit `78` |
| 8 | Yêu cầu hết hạn, SSM nhận 0 lệnh | Audit `79` |
| 9 | Duyệt lặp, SSM chỉ nhận một lệnh | Audit `80`, phản hồi Telegram ở lần bấm lặp |
| 10 | Health check ở đích thử thất bại, rollback về digest trước | Audit `75`, kết quả Run Command |
| 11 | Gate bỏ qua nhánh test và thay đổi chỉ có spec AI | GitHub, PostgreSQL và kiểm thử gate |

Kịch bản gợi ý nếu có khoảng 15 phút trên lớp: chạy ca 1 hoặc ca 7 ngay đầu giờ, trình bày kiến trúc và diff của ca 2–5 trong lúc Actions chạy, rồi quay lại xem Telegram và SSM. Dùng audit, PR và ảnh đã lưu cho các ca còn lại. Chạy thử trước giờ trình bày để biết thời gian queue của Actions, OpenClaw và SSM.

## 2. Chuẩn bị trước buổi demo

### 2.1. CFA, GitHub và staging

1. Mở repo CFA tại `C:\Hoc\ci-failure-analyzer` và repo app demo tại `C:\Hoc\ci-sandbox`. Kiểm tra `git status --short` ở cả hai. Giữ lại thay đổi cá nhân và dùng nhánh riêng cho fixture lỗi.
2. Bật Docker Desktop. Mở Gateway OpenClaw và tunnel ngrok đã cấu hình. Kiểm tra GitHub App đang cài cho `nblfrommars/ci-sandbox`, có delivery `push` và `workflow_run` tới `/webhooks/github`. Trong GitHub App, kiểm tra delivery gần nhất được CFA chấp nhận.
3. Kiểm tra [.env.local.example](.env.local.example) để đối chiếu tên biến. Dùng `.env.local` hiện có cho GitHub App, Gemini, Telegram và token nội bộ Test Agent. Giữ terminal cấu hình và giá trị token ngoài màn hình trình chiếu. Xác nhận `CFA_ORCHESTRATOR_ENABLED=true`, `CFA_TELEGRAM_ENABLED=true` và registry đọc được [config/repos.yml](config/repos.yml).
4. Chọn PowerShell hoặc Git Bash để chạy CFA. Nếu CFA đã chạy và `health` là `UP`, dùng tiến trình đó với đúng cấu hình của ca. Khi cần đổi cấu hình, dừng CFA từ terminal đang chạy bằng `Ctrl+C`, rồi chạy lại script trong terminal phù hợp. Chỉ chạy một CFA dùng bot demo trong cùng thời điểm.

Trong PowerShell, chạy:

```powershell
Set-Location C:\Hoc\ci-failure-analyzer
.\dev.local.ps1
```

Nếu Docker Compose của CFA đã chạy, dùng `.\dev.local.ps1 -SkipDocker` để khởi động lại riêng CFA.

Trong Git Bash, bật Docker Desktop rồi chạy:

```bash
cd /c/Hoc/ci-failure-analyzer
bash ./dev.local.sh
```

Script đọc `.env.local`, khởi động Docker Compose và chạy Spring Boot bằng JDK 21. Khi CFA đã lên, mở [Actuator health](http://127.0.0.1:8080/actuator/health) để kiểm tra. Dừng Spring Boot bằng `Ctrl+C` trong Git Bash.

Để kiểm tra CFA, Gateway và staging từ một terminal PowerShell thứ hai, chạy:

```powershell
docker compose ps
openclaw gateway status
Invoke-RestMethod http://127.0.0.1:8080/actuator/health
Invoke-RestMethod http://127.0.0.1:5173/api/health
docker ps --format 'table {{.Names}}\t{{.Image}}\t{{.Status}}'
```

CFA kỳ vọng `UP`. Staging kỳ vọng `healthy` khi container baseline đã chạy. Ghi lại full commit SHA, tag GHCR và trạng thái staging trước khi chạy ca lỗi. Mở sẵn tab Actions, Telegram, staging và SSM Command history.

### 2.2. Chọn đích EC2 và thời hạn

| Buổi chạy | Document | AWS profile của CFA | Thời hạn |
| --- | --- | --- | --- |
| Ca 1, triển khai EC2 | `CfaDeployCiSandboxProduction` v1 | `cfa-production` | Giá trị thường dùng, đã nghiệm thu với 30 phút |
| Ca 7, 9, 10 trên đích thử | `CfaVerifyCiSandboxRollback` v1 | `cfa-rollback-smoke` | 30 phút |
| Ca 8 trên đích thử | `CfaVerifyCiSandboxRollback` v1 | `cfa-rollback-smoke` | 1 phút |
| Ca fixture staging 2–6 và 11 | `CFA_PRODUCTION_ENABLED=false` | — | Theo môi trường |

Hai document dùng cùng EC2 ở `ap-southeast-2`. Production bind `127.0.0.1:5174`. Project thử `ci-sandbox-rollback-cfa` bind `127.0.0.1:5175` và có file `last-healthy-image` riêng. Ca 9 và 10 cần baseline đang chạy ở project thử. Kiểm tra đúng document và digest trên tin Telegram trước khi bấm.

Dùng một cửa sổ PowerShell mới để cấu hình process CFA cho ca sắp chạy. Ví dụ cho đích thử, với quyền AWS đã thiết lập:

```powershell
Set-Location C:\Hoc\ci-failure-analyzer
$env:CFA_PRODUCTION_ENABLED = 'true'
$env:CFA_PRODUCTION_INSTANCE_ID = Read-Host 'EC2 instance ID'
$env:CFA_PRODUCTION_DOCUMENT = 'CfaVerifyCiSandboxRollback'
$env:CFA_PRODUCTION_DOCUMENT_VERSION = '1'
$env:CFA_PRODUCTION_AWS_PROFILE = 'cfa-rollback-smoke'
$env:CFA_PRODUCTION_AWS_EXECUTABLE = (Get-Command aws.exe).Source

aws sts get-caller-identity --profile cfa-rollback-smoke --query Arn --output text
aws ssm describe-document --name $env:CFA_PRODUCTION_DOCUMENT --document-version 1 --region ap-southeast-2 --profile cfa-source --query Document.Status --output text
```

Document phải trả `Active`. Cho ca 1, đổi cặp document/profile trong bảng và dùng `aws sts get-caller-identity --profile cfa-production`. Riêng ca 8, thêm dòng dưới đây trong cửa sổ dùng để khởi động CFA. Java system property ghi đè giá trị `TELEGRAM_APPROVAL_TIMEOUT_MINUTES` mà `dev.local.ps1` đọc từ `.env.local`.

```powershell
$env:JAVA_TOOL_OPTIONS = ($env:JAVA_TOOL_OPTIONS + ' -Dcfa.telegram.approval-timeout-minutes=1').Trim()
```

Sau khi đặt biến, chạy `.\dev.local.ps1 -SkipDocker` và kiểm tra `/actuator/health` lại. Sau ca 8, đóng cửa sổ cấu hình riêng và khởi động CFA trong cửa sổ mới với cấu hình thường dùng.

### 2.3. Mở production từ máy Windows qua SSM

Cài AWS CLI và Session Manager Plugin, rồi đăng nhập bằng AWS profile có quyền mở phiên trên EC2 production. Tunnel chuyển tiếp cổng `15174` trên máy local tới cổng `5174` trên EC2. [Tài liệu AWS về chuyển tiếp cổng](https://docs.aws.amazon.com/systems-manager/latest/userguide/session-manager-working-with-sessions-start.html#sessions-start-port-forwarding)

```powershell
$env:Path = "$env:ProgramFiles\Amazon\SessionManagerPlugin\bin;$env:Path"
$instanceId = Read-Host 'EC2 production instance ID'
$awsProfile = Read-Host 'AWS CLI profile'

aws ssm start-session `
  --target $instanceId `
  --document-name AWS-StartPortForwardingSession `
  --parameters 'portNumber=5174,localPortNumber=15174' `
  --region ap-southeast-2 `
  --profile $awsProfile
```

Khi terminal báo `Port 15174 opened`, mở [giao diện production](http://127.0.0.1:15174/), [backend health](http://127.0.0.1:15174/api/health) hoặc [Work items API](http://127.0.0.1:15174/api/work-items). Giữ PowerShell mở trong lúc xem và bấm `Ctrl+C` để đóng tunnel. Nếu phiên đăng nhập AWS hết hạn, đăng nhập lại profile rồi chạy lại lệnh.

### 2.4. Tạo lượt mới và tìm audit

- Trong **Actions → Build and publish image**, mở một run còn chạy lại được, thuộc nhánh CFA đang theo dõi, có thay đổi app và có **Playwright Tests** xanh trên **cùng SHA**. Chọn **Re-run all jobs**. GitHub dùng lại SHA và ref gốc, tăng số attempt. Dùng một attempt riêng cho mỗi ca Telegram. [Hướng dẫn chạy lại workflow của GitHub](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/re-run-workflows-and-jobs)
- Run `46896813741` cho SHA `cb8d5c6947905d41710068cbe571049d96c7b113` đã dùng cho đích thử. Nếu GitHub đã hết thời hạn rerun, chọn run tương đương mới hơn cho các ca 1, 7, 8. Riêng fixture rollback trong ca 9 và 10 được cấu hình theo SHA ứng viên của lượt thử. Chuẩn bị lại fixture có kiểm soát hoặc dùng bằng chứng đã nghiệm thu khi SHA đó không còn chạy lại được.
- Webhook có thể đến khác thứ tự. Nếu thiếu audit, kiểm tra hai workflow cùng SHA, delivery `push` có khoảng thay đổi, nhánh base trong registry, rồi xem GitHub App **Recent deliveries**. Khi tạo nhánh fixture mới, push baseline lên nhánh trước; sau đó push một commit riêng để CFA có `before/after` thật. Push tạo nhánh lần đầu có thể bị gate báo `PUSH_RANGE_UNVERIFIABLE`.

Truy vấn đọc audit từ PowerShell. Nhập đúng run ID và attempt của ca hiện tại:

```powershell
$runId = [long](Read-Host 'GitHub run ID')
$attempt = [int](Read-Host 'GitHub attempt')
docker exec cfa-postgres psql -U cfa -d cfa -c "SELECT id, task_id, state, updated_at FROM orchestrator_run WHERE github_run_id=$runId AND run_attempt=$attempt ORDER BY id DESC;"

$audit = [long](Read-Host 'CFA audit ID')
docker exec cfa-postgres psql -U cfa -d cfa -c "SELECT event, to_state, status, created_at FROM orchestrator_event WHERE orchestrator_run_id=$audit ORDER BY id;"
docker exec cfa-postgres psql -U cfa -d cfa -c "SELECT decision, notified_at, expires_at, production_binding->>'document' AS document, production_status, production_command_id FROM telegram_approval WHERE run_id=$audit;"
```

Đối chiếu số lệnh AWS theo audit và document tương ứng. Script đếm các lệnh CFA thực sự gửi, tách khỏi lệnh chuẩn bị hoặc dọn fixture:

```powershell
$instanceId = Read-Host 'EC2 instance ID'
$document = Read-Host 'SSM document cua ca nay'
$history = aws ssm list-commands --instance-id $instanceId --filters "key=DocumentName,value=$document" --profile cfa-source --region ap-southeast-2 --output json --no-cli-pager
if ($LASTEXITCODE -ne 0) { throw 'Khong doc duoc lich su SSM' }
$commands = @(($history | Out-String | ConvertFrom-Json).Commands | Where-Object {
    $_.Comment -eq "CFA audit $audit"
})
$commands.Count
$commands | Select-Object CommandId, Status, Comment
```

Nếu có command ID, mở **Systems Manager → Run Command → Command history**, chọn command rồi xem target output. So khớp command ID với PostgreSQL. [AWS CLI list-commands](https://docs.aws.amazon.com/cli/latest/reference/ssm/list-commands.html)

## 3. Ca 1 — Từ GitHub đến production

1. Dùng cấu hình production trong mục 2.2. Chọn một run app tốt trên `main` đã có hai workflow xanh cùng SHA. Mở trang Actions, cho thầy xem tag GHCR dạng `sha-<full SHA>` rồi rerun build.
2. Khi audit xuất hiện, mở dòng thời gian `START_DEPLOY → DEPLOY_SUCCEEDED → TEST_PASSED`. Mở staging và `/api/health`. Chỉ ra SHA trong Actions và image đang chạy trong Docker.
3. Đến `PROMOTE_PENDING`, mở yêu cầu Telegram. Đối chiếu repo, SHA/image, digest và document `CfaDeployCiSandboxProduction`. Chạy truy vấn SSM ngay lúc này để thấy số lệnh bằng `0`.
4. Bấm **Duyệt** một lần. Chờ audit `PROMOTION_APPROVED → START_PRODUCTION → PRODUCTION_COMMAND_SUBMITTED → PRODUCTION_DEPLOYED`. Telegram báo kết quả triển khai.
5. Mở kết quả SSM, kiểm tra `Success`, exit `0`, commit và digest khớp tin duyệt. Nếu đã mở Session Manager, chạy `curl -fsS http://127.0.0.1:5174/api/health` trên EC2 để xác nhận backend healthy.

**Đối chứng:** audit `74`, [build run 46725638265, attempt 2](https://github.com/nblfrommars/ci-sandbox/actions/runs/46725638265/attempts/2). Khi trình bày, phân biệt Playwright CI ở GitHub và Playwright E2E của CFA chạy trên staging.

### Ca 1 với Demo notes và MongoDB Atlas

Trong `ci-sandbox`, màn hình **Demo notes** dùng `GET /api/demo-notes` để tải ghi chú và `POST /api/demo-notes` để thêm ghi chú. Backend lưu vào collection `demo_notes` nếu có `MONGODB_URI`. CI và các môi trường chưa cấu hình URI dùng bộ nhớ tạm trong tiến trình Node.js. Khi URI đã cấu hình nhưng kết nối lỗi, API ghi chú trả HTTP `503`. Work items và health check vẫn dùng các endpoint riêng.

Trong Atlas, tạo database user có quyền `readWrite` trên database cần dùng. Lấy URI ở **Connect → Drivers → Node.js**. Thêm IP public đi ra Internet của máy chạy staging và của EC2 vào **IP Access List** nếu cả hai dùng Atlas. [Hướng dẫn kết nối Atlas](https://www.mongodb.com/docs/atlas/driver-connection/)

Với staging, tạo `deploy/.env.mongodb.local` trong repo CFA. Điền URI thật và lưu file trên máy đã cài Docker:

```dotenv
MONGODB_URI=mongodb+srv://<db-user>:<db-password>@<cluster-host>/?retryWrites=true&w=majority
MONGODB_DATABASE=ci_sandbox_staging
```

Với EC2, đồng bộ cấu hình từ `ci-sandbox/deploy/production/compose.yml` vào `/opt/ci-sandbox-production/compose.yml` đang được SSM dùng. Sau đó tạo `/opt/ci-sandbox-production/.env.mongodb.local` với URI của database user dành cho production và `MONGODB_DATABASE=ci_sandbox_production`. Hạn chế quyền đọc file bằng `chmod 600`. Compose sẽ nạp file khi worker deploy image đã duyệt. [Cách Compose nạp biến vào container](https://docs.docker.com/compose/how-tos/environment-variables/set-environment-variables/)

Commit các file code của tính năng Demo notes ở `ci-sandbox`, rồi push vào `main`. Sau khi Playwright CI và build image cùng pass, CFA deploy staging và gọi Test Agent. Để chứng minh sinh test, kiểm tra trace có `write_test` rồi `run_tests` trên chính file mới. Ca E2E phù hợp là nhập một ghi chú mẫu, bấm **Add note**, thấy ghi chú trong danh sách và vẫn thấy sau khi tải lại trang. Khi audit báo pass và ghi đúng đường dẫn spec mới, duyệt yêu cầu Telegram cho SHA đang demo rồi kiểm tra kết quả trên EC2. Giữ URI và spec local ngoài commit code trong ca này.

## 4. Ca 2 — Test Agent sinh test Playwright

Ca này trình bày trực tiếp năng lực sinh test. Dùng staging healthy và một hành vi hiện có nhưng chưa được các spec trong checkout bao phủ, hoặc chuẩn bị một thay đổi giao diện hợp lệ trên nhánh demo trước buổi trình bày.

1. Mở vài spec hiện có ở `app/tests/` và `app/e2e/tests/ai-generated/`. Chọn một hành vi cụ thể để so sánh trước và sau. Ví dụ, kiểm tra nhiều lần bấm liên tiếp nếu repository chưa có test tương đương.
2. Gọi Test Agent bằng một phiên OpenClaw riêng. Mô tả đúng hành vi cần kiểm tra, URL staging và vùng ghi file được phép. Ví dụ từ PowerShell:

```powershell
$session = 'agent:test:demo-generate-' + (Get-Date -Format 'yyyyMMdd-HHmmss')
$task = 'Survey http://127.0.0.1:5173 with Playwright MCP. Inspect existing test coverage for repeated counter clicks. If this scenario is not covered, generate one new spec at e2e/tests/ai-generated/demo-repeated-clicks.spec.ts using testgen-mcp, then run that spec against staging. Reuse an existing test if it already covers the scenario. Report the actual path, tools called, and Playwright result.'
openclaw agent --agent test --session-key $session --message $task --json --timeout 180
openclaw sessions tail --agent test --session-key $session --tail 40
```

3. Mở spec agent vừa ghi ở checkout `ci-sandbox/app`. Cho thầy xem selector lấy từ snapshot, assertion dựa trên hành vi, trace ghi tool viết spec và runner trả kết quả pass. Nếu agent tái sử dụng spec đã có, chọn hành vi khác để chứng minh sinh test mới.
4. So file mới với Git diff. Việc mở PR do CFA thực hiện trong luồng được phép. Dùng PR `#9` để trình bày đường đi từ spec do AI sinh đến review và CI. Dọn đúng file `demo-repeated-clicks.spec.ts` nếu nó được sinh chỉ cho buổi demo.

**Đối chứng:** [PR #9](https://github.com/nblfrommars/ci-sandbox/pull/9). Lượt trên là gọi Test Agent trực tiếp, có thể trình chiếu cùng nhưng trình bày riêng với lượt webhook của ca 1.

## 5. Ca 3–5 — Chuẩn bị nhánh fixture staging

Làm trước buổi demo nếu muốn chạy trực tiếp. Dùng một nhánh có tên riêng trong `ci-sandbox`, thêm tên nhánh vào trigger `push` của cả [Playwright và Build image](https://github.com/nblfrommars/ci-sandbox/tree/main/.github/workflows), và vào trigger `pull_request` của Playwright để ứng viên Fix Agent có CI. Giữ sẵn trigger `ai/fix-*` trong build image. Giữ production worker tắt cho các ca này.

- Sao chép [config/repos.yml](config/repos.yml) thành registry dành riêng cho buổi thử trong `config/`. Giữ nguyên checkout, staging URL, các tool và allowlist hiện có. Đổi `test.base_branch` sang nhánh fixture. Đặt `CFA_REPOS_FILE` trỏ tới bản sao khi khởi động CFA. Nếu `.env.local` đã đặt biến này, dùng giá trị của bản sao cho phiên thử rồi khôi phục sau đó.
- Push baseline lên nhánh fixture. Push thêm một commit app nhỏ và lành mạnh để tạo đủ `before/after`. Đợi hai workflow xanh và staging chạy baseline trước khi đưa lỗi vào. Chạy từng ca một vì các agent dùng chung staging.
- Với ca cần test chỉ thất bại ở staging, đặt spec thử **chỉ trong checkout cục bộ** ở `app/e2e/tests/ai-generated/`, để Test Agent thấy trong `existing_tests`. Spec có tên hành vi và assertion rõ ràng. Tập dượt trước để xác nhận Test Agent chọn đúng spec và trace ghi đúng SHA. GitHub CI vẫn chạy các spec đã commit.

Ví dụ fixture dùng chung cho ca 3 và 4. Trên nhánh thử, thêm `<button type="button" onClick={() => setCount(0)}>Reset</button>` cạnh nút đếm. Lưu spec dưới đây thành `app/e2e/tests/ai-generated/demo-reset.spec.ts` trong checkout cục bộ. Với ca 3, đặt tên locator thành `Reset preview` để tạo lỗi selector. Với ca 4, dùng nguyên spec bên dưới và đổi riêng handler của ứng viên thành `setCount(2)`.

```typescript
import { test, expect } from '@playwright/test';

test('Reset đưa bộ đếm về 0', async ({ page }) => {
  await page.goto('/');
  const counter = page.getByTestId('counter-button');
  await counter.click();
  await expect(counter).toHaveText('Count is 1');
  await page.getByRole('button', { name: 'Reset', exact: true }).click();
  await expect(counter).toHaveText('Count is 0');
});
```

### Ca 3 — STALE_TEST và PR sửa locator

1. Trên baseline fixture, thêm nút `Reset` có hành vi đưa bộ đếm về `0`. Kiểm tra nút thực sự tồn tại bằng UI hoặc browser snapshot.
2. Chuẩn bị spec cục bộ nhấn nút tăng bộ đếm, tìm nút bằng `getByRole('button', { name: 'Reset preview' })`, bấm rồi kiểm tra `Count is 0`. Push một thay đổi app hợp lệ trên nhánh fixture để kích hoạt lượt mới.
3. Mở kết quả Playwright thất bại ở locator và snapshot có nút `Reset`. Đợi audit `TEST_FAILED → TRIAGE_STALE_TEST → HEALED_TEST_PASSED → TEST_PR_OPENED`.
4. Mở PR do CFA tạo trên `ai/tests-heal-*`. Trong **Files changed**, chỉ ra locator đổi thành `Reset`, assertion `Count is 0` vẫn giữ nguyên và lượt test heal pass trên cùng SHA. Trạng thái cuối `TEST_PR_PENDING` chờ người review.

**Đối chứng:** audit `52`, [attempt 2](https://github.com/nblfrommars/ci-sandbox/actions/runs/46458214555/attempts/2), [PR #11](https://github.com/nblfrommars/ci-sandbox/pull/11). `heal_round` giới hạn ba lần.

### Ca 4 — APP_BUG và rollback staging khi Fix Agent tắt

1. Trong registry fixture đặt `features.fix_agent_enabled: false` rồi khởi động lại CFA. Xác nhận staging có baseline healthy và ghi SHA trước lỗi.
2. Giữ nút `Reset` với locator đúng. Sửa handler chỉ trên nhánh fixture để thao tác Reset đưa bộ đếm về `2` thay vì `0`. Giữ spec cục bộ kiểm tra `Count is 0`. Commit đúng file app và push để CI build ứng viên.
3. Ghi lại evidence Playwright là nút vẫn bấm được nhưng giá trị quan sát là `Count is 2`. Mở audit `TEST_FAILED → TRIAGE_APP_BUG → ROLLBACK_SUCCEEDED`, trạng thái cuối `NEEDS_HUMAN`.
4. Kiểm tra Docker staging đã quay lại image baseline và endpoint health trả `healthy`. Mở Telegram để cho thấy lỗi, bằng chứng, link run và kết quả rollback.

**Đối chứng:** audit `57`, [build run 46665690990](https://github.com/nblfrommars/ci-sandbox/actions/runs/46665690990).

### Ca 5 — Fix Agent mở draft PR và kiểm định trước review

1. Bật `features.fix_agent_enabled: true` trong registry fixture. Kiểm tra `fix.allowed_files` có đúng file của ca. Chọn một trong hai lỗi:
   - **Frontend:** dùng lỗi Reset ở ca 4 trong `app/src/App.tsx`, nhưng bật Fix Agent. Evidence phải chỉ ra hành vi sai và file được phép sửa.
   - **Backend:** trong nhánh fixture đổi `const startupFailure = false` thành `true` ở `app/backend/server.mjs`. Sau khi CI build image, staging sẽ không healthy. Log chứa đường dẫn nguồn `app/backend/server.mjs`. Mở cả bằng chứng Analyzer lẫn quyết định đủ điều kiện Fix Agent. Nếu Analyzer chỉ trích lỗi proxy hoặc thiếu dòng nguồn, trạng thái đúng là `NEEDS_HUMAN`. Dùng audit `73` làm đối chứng cho lượt đủ bằng chứng.
2. Mở draft PR từ nhánh `ai/fix-<audit_id>`. Xem base branch, file thay đổi và full SHA ứng viên. Hai workflow phải xanh trên đúng SHA ứng viên.
3. Trong audit, đối chiếu `FIX_PR_OPENED → FIX_VALIDATED` và trạng thái `FIX_REVIEW_PENDING`. Cho thấy CFA chạy E2E trên image ứng viên, rồi phục hồi staging sau khi kiểm định. Mở Telegram xác nhận nếu có trong lượt chạy.
4. Giữ PR ở draft khi trình bày. Người review quyết định nội dung và merge khi phù hợp. Một lượt merge là một thay đổi mới và đi qua quy trình duyệt production riêng khi đủ điều kiện.

**Đối chứng:** frontend audit `60` và [PR #13](https://github.com/nblfrommars/ci-sandbox/pull/13); backend audit `73`, [draft PR #16](https://github.com/nblfrommars/ci-sandbox/pull/16), [build của ứng viên backend](https://github.com/nblfrommars/ci-sandbox/actions/runs/46880697696). Test và Fix đều có giới hạn ba vòng theo nhánh xử lý tương ứng.

## 6. Ca 6 — Analyzer và thống kê Telegram

1. Mở [CI fail run 42751785320](https://github.com/nblfrommars/ci-sandbox/actions/runs/42751785320) và cho thấy npm E404. Với demo live, chạy lại một CI fail còn rerun được hoặc dùng nhánh fixture có dependency demo sai. Giữ lỗi trên nhánh thử. Đợi CFA lưu workflow fail và Analyzer phân loại.
2. Đối chiếu `stage=ci`, nhóm `dependency`, mã `package_resolution` và số dòng bằng chứng. Cho thấy một ca deploy ngoài phạm vi sửa, như `deploy/docker_daemon` ở audit `59`, trên log đã lưu. Không cần dừng Docker trong buổi demo.
3. Trong Telegram, dùng tài khoản reviewer và gửi `/failure_stats 7` trong đúng chat. Nếu dữ liệu cũ hơn, chọn `/failure_stats 30` hoặc tối đa 90 ngày. Trình bày nhóm lỗi, số lượt và link run mẫu. Nếu cửa sổ không còn dữ liệu, mở kết quả lịch sử hoặc tạo một lỗi CI mới trước buổi trình bày.

```powershell
docker exec cfa-postgres psql -U cfa -d cfa -c "SELECT a.id, p.github_run_id, p.run_attempt, a.stage, a.status, a.error_type, a.cause_code, a.evidence_lines FROM failure_analysis a JOIN pipeline_run p ON p.id=a.pipeline_run_id ORDER BY a.id DESC LIMIT 10;"
```

**Điểm trình bày:** Analyzer đọc log đã lọc để phân loại lỗi CI/deploy. Triage dùng bằng chứng Playwright để phân biệt lỗi app với test lỗi thời. Dùng [PLAN.md](PLAN.md) để tra run và trạng thái của từng lớp.

## 7. Ca 7–10 — Cổng Telegram và AWS SSM

Mỗi ca dùng một audit mới. Đối chiếu document `CfaVerifyCiSandboxRollback` trong tin Telegram và trong PostgreSQL. Ca 7–8 chỉ cần yêu cầu duyệt để chứng minh worker không gửi lệnh. Ca 9–10 dùng baseline khỏe của **project thử** và ứng viên đã cấu hình để health check thất bại có kiểm soát.

### Ca 7 — Từ chối

1. Dùng thời hạn thường và rerun một build xanh theo mục 2.4. Đợi `PROMOTE_PENDING` và tin Telegram.
2. Bấm **Từ chối** ở đúng tin. Bot báo đã ghi nhận từ chối.
3. Kiểm tra `decision=REJECTED`, đúng một `PROMOTION_REJECTED`, trạng thái `NEEDS_HUMAN`. `production_command_id` trống và số lệnh SSM cho audit là **0**.

**Đối chứng:** audit `78`, [attempt 5](https://github.com/nblfrommars/ci-sandbox/actions/runs/46896813741/attempts/5).

### Ca 8 — Hết hạn

1. Khởi động CFA với thời hạn 1 phút theo mục 2.2 và rerun build. Mở tin Telegram khi nhận, chỉ cho thầy thấy mốc hết hạn rồi để tin tự hết hạn.
2. Sau thời hạn, đợi chu kỳ poll của CFA và truy vấn audit. Bộ đếm bắt đầu khi CFA tạo yêu cầu nên thời gian còn lại từ lúc nhận tin có thể ngắn hơn một phút.
3. Kiểm tra `decision=EXPIRED`, đúng một `PROMOTION_EXPIRED`, trạng thái `NEEDS_HUMAN`, command ID trống, **0** lệnh SSM.
4. Khởi động lại CFA với thời hạn ban đầu trước khi thử duyệt lặp.

**Đối chứng:** audit `79`, [attempt 6](https://github.com/nblfrommars/ci-sandbox/actions/runs/46896813741/attempts/6). Tin gửi lúc 21:56:40, hết hạn lúc 21:57:36 giờ Việt Nam.

### Ca 9 — Duyệt lặp

1. Khi baseline project thử healthy và ứng viên đã được chọn, rerun build với thời hạn thường.
2. Bấm **Duyệt** lần đầu, đợi bot báo “Đã ghi nhận duyệt image.” Bấm **Duyệt** lần nữa trên **cùng tin nhắn**, trước thời hạn, rồi chụp phản hồi “Yêu cầu đã hết hạn, đã xử lý hoặc không tồn tại.”
3. Cho thấy `decision=APPROVED`, đúng một `PROMOTION_APPROVED` và một `PRODUCTION_COMMAND_SUBMITTED`. Lọc SSM theo audit và kiểm tra có **1** lệnh với ID khớp PostgreSQL.
4. Fixture đã nghiệm thu trả lỗi health rồi rollback. Dùng số lệnh và sự kiện audit để đánh giá ca duyệt lặp, và dùng kết quả rollback để xác minh ca 10.

**Đối chứng:** audit `80`, [attempt 7](https://github.com/nblfrommars/ci-sandbox/actions/runs/46896813741/attempts/7), command ID `10dd00ad-9fe7-4718-a420-a39260510044`.

### Ca 10 — Rollback EC2 khi health check thất bại

1. Trước buổi demo, vào EC2 qua Session Manager. Đối chiếu document `CfaVerifyCiSandboxRollback` v1 gọi script trong `/opt/ci-sandbox-rollback-cfa`. Kiểm tra Compose project `ci-sandbox-rollback-cfa` dùng cổng `5175` và state file riêng. Xác nhận script thử chỉ buộc health check lỗi cho SHA ứng viên demo, có thể phục hồi image baseline và production `5174` đang healthy.
2. Dùng profile `cfa-rollback-smoke` và document thử để khởi tạo baseline trước buổi trình bày. Chạy khối PowerShell bên dưới, mở command ID trong SSM và chờ `Success`. Ghi digest baseline và kết quả `curl -fsS http://127.0.0.1:5175/api/health` trên EC2.
3. Qua CFA, chạy lại build cho ứng viên demo `cb8d5c6947905d41710068cbe571049d96c7b113`. Staging/Playwright phải pass trước khi Telegram gửi yêu cầu. Duyệt đúng tin mang document thử.
4. Trong SSM, mở output. Kỳ vọng command `Failed` với exit `7` và `deploy_failed_rolled_back`. Trong CFA, kiểm tra `PRODUCTION_FAILED → NEEDS_HUMAN` và thông báo Telegram. Trên EC2, kiểm tra endpoint `5175` trả `healthy` và image đã về đúng digest baseline. Kiểm tra production `5174` vẫn healthy.

**Đối chứng:** audit `75`, [attempt 2](https://github.com/nblfrommars/ci-sandbox/actions/runs/46896813741/attempts/2), hoặc audit `80` nếu trình bày cả duyệt lặp. Kết luận dựa trên digest và health sau rollback.

Lệnh chuẩn bị baseline trên đích thử, dùng ngoài lượt duyệt để khởi tạo fixture trước demo:

```powershell
$instanceId = Read-Host 'EC2 instance ID'
$baseline = 'CommitSha=76e5bf80cec39744fdc27d0bc5be2f291372f8a0,ImageDigest=sha256:f19123fdd6e57868d85954859be3e1a5bcb7847215643601b6e36411dd6b7121'
aws ssm send-command --instance-ids $instanceId --document-name CfaVerifyCiSandboxRollback `
    --document-version 1 --parameters $baseline --comment 'CFA demo fixture baseline' `
    --profile cfa-rollback-smoke --region ap-southeast-2 --query Command.CommandId --output text
```

## 8. Ca 11 — Gate chống kích hoạt lặp

- **Chỉ đổi spec AI:** trên nhánh fixture có đủ trigger, push một commit chỉ thay đổi file dưới `app/e2e/tests/ai-generated/`. Chờ workflow và webhook lưu xong. Kiểm tra gate `GENERATED_TESTS_ONLY` và số audit Orchestrator mới bằng `0`. Chọn spec pass để tách gate này khỏi trường hợp CI fail.
- **Nhánh AI test:** dùng PR test mở từ `ai/tests-*` hoặc các đối chứng [PR #11](https://github.com/nblfrommars/ci-sandbox/pull/11) và [PR kiểm tra CI #12](https://github.com/nblfrommars/ci-sandbox/pull/12). Cho thấy GitHub CI có thể chạy trên PR và CFA lưu kết quả mà staging vẫn dùng image trước đó. Với PR #12, [Playwright run 46461790183](https://github.com/nblfrommars/ci-sandbox/actions/runs/46461790183) đã được lưu, có 0 lượt Orchestrator.
- **Webhook gửi lại:** dùng **Redeliver** trên delivery đã xử lý và cùng attempt. Đối chiếu cùng run/attempt trong PostgreSQL. Lượt chạy lại có attempt mới dùng cho demo Telegram, còn delivery gửi lại giữ nguyên attempt.

Tìm dữ liệu gate và workflow từ DB:

```powershell
docker exec cfa-postgres psql -U cfa -d cfa -c "SELECT github_run_id, run_attempt, workflow_event, workflow_path, head_branch, head_sha, conclusion FROM pipeline_run WHERE github_run_id=$runId ORDER BY run_attempt DESC;"
docker exec cfa-postgres psql -U cfa -d cfa -c "SELECT g.reason FROM orchestrator_gate_check g JOIN pipeline_run p ON p.id=g.pipeline_run_id WHERE p.github_run_id=$runId AND p.run_attempt=$attempt;"
docker exec cfa-postgres psql -U cfa -d cfa -c "SELECT count(*) FROM orchestrator_run WHERE github_run_id=$runId AND run_attempt=$attempt;"
```

## 9. Ứng phó lúc trình bày và dọn môi trường

| Tình huống | Kiểm tra ngay |
| --- | --- |
| Actions xanh, audit chưa xuất hiện | Cùng SHA, nhánh base, đủ hai workflow, delivery `push` và `workflow_run`, gate đã ghi lý do |
| Deploy dừng ở `DEPLOY_FAILED` | Docker staging, health backend và log OpenClaw. Nếu có `429` hoặc `503`, dùng audit đã nghiệm thu cho phần đang trình bày, rồi chạy lại staging khi Gemini ổn định |
| Chưa thấy tin Telegram | Audit `PROMOTE_PENDING`, cờ Telegram, đúng chat/reviewer và cột `notified_at` |
| Không thấy SSM sau khi bấm duyệt | Kiểm tra `decision`, digest, document đã ràng buộc, AWS profile và command ID trong audit |
| SSM chưa trả kết quả | Mở command ID đã ghi và đợi kết quả; tránh tạo request duyệt mới cho ca đang dở |
| Một ca fixture cho verdict khác dự kiến | Mở test output/snapshot và bằng chứng thật, giải thích trạng thái thực tế. Dùng audit/PR đã lưu để trình bày ca chuẩn |

Có thể chạy kiểm thử tích hợp cục bộ để minh họa contract nếu hạ tầng ngoài không sẵn sàng. Cần Docker/Testcontainers và Java 21 cho lần chạy này.

```powershell
.\mvnw.cmd "-Dtest=WorkflowRunGateIntegrationTest,OrchestratorPipelineMockTest,FixValidationIntegrationTest,TelegramApprovalIntegrationTest,ProductionPromotionIntegrationTest" test
```

Sau demo, để các yêu cầu thử đang chờ kết thúc, rồi kiểm tra audit và SSM trước khi chuyển đích. Dọn đúng spec và nhánh fixture đã tạo. Đóng PR demo mới chỉ dùng để thử. Khôi phục registry về `main` và thời hạn Telegram thường dùng. Trên EC2, dọn riêng Compose project `ci-sandbox-rollback-cfa` theo file ở `/opt/ci-sandbox-rollback-cfa/compose.yml` sau khi command thử đã kết thúc. Kiểm tra CFA `UP`, staging healthy và production healthy trước khi đóng terminal.
