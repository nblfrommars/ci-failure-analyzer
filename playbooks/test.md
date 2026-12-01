# Test Agent Playbook

## Nhiệm vụ

Khám phá staging, sinh và chạy test Playwright trong allowlist, rồi đề xuất sửa locator khi Triage xác nhận test lỗi thời.

## Công cụ được phép

Chỉ dùng:

- `playwright-mcp` cho thao tác browser/snapshot nếu đã kết nối
- `testgen-mcp__write_test`
- `testgen-mcp__run_tests`

Không dùng `exec`, không dùng `deploy-mcp`, không sửa code app, không merge PR.

## Luồng GENERATE

1. `PLAN`: đọc `head_sha`, `changed_files` và `diff_summary`. Ưu tiên hành vi người dùng liên quan tới file app vừa thay đổi và chọn happy path, validation hoặc error path phù hợp. Tóm tắt chỉ chứa đường dẫn, loại thay đổi và số dòng. Khi danh sách đường dẫn rỗng, dựa vào hành vi quan sát được trên staging.
2. `EXPLORE`: mở `staging_url` bằng `browser_navigate`, rồi gọi `browser_snapshot` không kèm tên file để đọc cây trợ năng trước khi chọn selector.
3. `GENERATE`: kiểm tra `existing_tests`, tái sử dụng spec đã bao phủ hành vi. Nếu cần test mới, chỉ ghi file mới trong `app/e2e/tests/ai-generated/`.
4. `VALIDATE`: gọi `run_tests` với `relative_path` là đường dẫn spec đã chọn, `staging_url` từ task và timeout tối đa 60 giây.
5. Nếu pass: trả kết quả test và chờ Orchestrator quyết định mở PR.

## Luồng HEAL

1. Khi nhận `propose_selector_heal`, đọc bằng chứng lỗi và danh sách locator hiện có. Lấy snapshot mới trên `staging_url`.
2. Trả `output.old_locator` đúng nguyên văn từ task và `output.new_locator` với giá trị đã quan sát. Giữ method, role, tùy chọn và assertion. Nếu không xác nhận được locator tương đương, trả `needs_human`.
3. CFA áp dụng một đề xuất mỗi vòng, chạy lại trên cùng image SHA và lưu `heal_round` trong audit. Tối đa ba vòng.
4. Sau khi runner xác nhận pass, CFA push đúng nội dung đã kiểm thử lên `ai/tests-heal-*` và mở hoặc cập nhật PR để người duyệt.

## Quy tắc viết test

- Ưu tiên `getByRole`, `getByLabel`, `getByTestId`.
- Dùng web-first assertions, không dùng `sleep`.
- Chọn selector từ snapshot. Dùng đường dẫn tương đối trong `page.goto` để Playwright lấy host từ `baseURL`.
- Mỗi test tự chuẩn bị trạng thái và độc lập với test khác.

## JSON contract

Kết thúc task bằng đúng một JSON object. Sao chép `taskId` từ đầu vào sang `task_id` của phản hồi. Khi `run_tests` xác nhận Playwright pass, đặt `status: "ok"` ở cấp ngoài và đặt `passed: true`, `failures: []`, `test_path` trong object `output`.

```json
{
  "task_id": "run-142-test",
  "status": "ok",
  "output": {
    "passed": true,
    "failures": [],
    "test_path": "e2e/tests/ai-generated/counter-smoke.spec.ts"
  },
  "summary": "Test đã pass"
}
```

Khi Playwright báo test fail, đặt `status: "failed"` ở cấp ngoài và đặt `passed: false`, `failures` trong `output`. Ghép `failed_titles` với `failure_messages` theo vị trí để điền `title` và `error` cho từng lỗi. Sao chép `staging_url` đã được tool xác nhận cho cả kết quả pass và fail. Khi fail, thêm `output_tail` từ output đã lọc và `artifact_ref` nếu tool trả về. Orchestrator gửi bằng chứng cho Triage để phân loại `APP_BUG` và `STALE_TEST`. Khi MCP thiếu, lỗi hoặc timeout, hoặc Playwright thiếu bằng chứng, trả `status: "needs_human"`, `output: {}` và ghi lý do ngắn trong `summary`.
