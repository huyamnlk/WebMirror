# Đặc tả REST API & Server-Sent Events (`api.md`)

Server mặc định lắng nghe tại `http://127.0.0.1:8000`. Mọi lỗi trả về JSON dạng `{"detail": "<thông báo tiếng Việt>"}`.

---

## 1. Danh sách Endpoint REST

| Phương thức | Đường dẫn | Mô tả | Mã trạng thái |
|---|---|---|---|
| `GET` | `/api/health` | Kiểm tra trạng thái server (`{"status":"ok","version":"2.0.0"}`) | `200` |
| `GET` | `/api/jobs` | Lấy danh sách toàn bộ tác vụ (sắp xếp mới nhất trước) | `200` |
| `POST` | `/api/jobs` | Tạo và khởi chạy tác vụ thu thập mới | `200`, `400` |
| `GET` | `/api/jobs/{job_id}` | Xem chi tiết tác vụ kèm `manifest`, `verify_report`, `latest_progress`, `recent_logs` | `200`, `404` |
| `POST` | `/api/jobs/{job_id}/stop` | Yêu cầu dừng an toàn tác vụ đang chạy và lưu checkpoint SQLite | `200`, `404` |
| `POST` | `/api/jobs/{job_id}/resume` | Tiếp tục tác vụ từ checkpoint SQLite | `200`, `404`, `409` |
| `POST` | `/api/jobs/{job_id}/retry-failed` | Thử lại các mục lỗi/bỏ qua (hỗ trợ bổ sung `allowed_asset_hosts`) và viết lại liên kết | `200`, `404`, `409` |
| `POST` | `/api/jobs/{job_id}/verify` | Chạy kiểm chứng offline 2 lớp (Tĩnh + Playwright Java) | `200`, `400`, `404`, `409` |
| `POST` | `/api/jobs/{job_id}/open-mirror` | Bật `MirrorHttpServer` cô lập origin tại `127.0.0.1:<ephemeral_port>` | `200`, `404` |
| `GET` | `/api/jobs/{job_id}/export-zip` | Đóng gói và tải về tệp `.zip` sạch của bản sao | `200`, `404` |
| `GET` | `/api/jobs/{job_id}/report?format=json\|md` | Tải báo cáo kiểm chứng/thu thập dạng JSON hoặc Markdown | `200`, `400`, `404` |
| `GET` | `/api/jobs/{job_id}/events` | Luồng Server-Sent Events (`text/event-stream`) cập nhật tiến độ thời gian thực | `200`, `404` |
| `DELETE` | `/api/jobs/{job_id}` | Xóa tận gốc 1 tác vụ (dừng mirror server, xóa SQLite, `var/mirrors/<name>` và `.zip`) | `200`, `404`, `409` |
| `DELETE` | `/api/jobs` | Xóa sạch toàn bộ các tác vụ không đang chạy và dọn thư mục `var/mirrors`, `var/exports` | `200` |
| `POST` | `/api/jobs/delete-batch` | Xóa tận gốc chọn lọc theo `{"job_ids":[...],"delete_all":false}` hoặc xóa sạch khi `delete_all=true` | `200` |

---

## 2. Quy tắc Validation trên API (`POST /api/jobs`)

```json
{
  "url": "http://127.0.0.1:9000",
  "mirror_name": "demo_site",
  "max_depth": 2,
  "concurrency": 4,
  "timeout": 15.0,
  "retries": 3,
  "delay": 0.2,
  "max_pages": 100,
  "max_size_bytes": 10485760,
  "allowed_asset_hosts": ["cdn.example.net"],
  "respect_robots": true
}
```
- `max_depth`: `0..5`
- `concurrency`: `1..16` (lưu ý: CLI/core cho phép `1..32`, API giới hạn tối đa `16` để bảo vệ server)
- `timeout`: `(0.5, 120.0]` giây
- `retries`: `0..10`
- `delay`: `0.0..30.0` giây
- `max_pages`: `1..1000`
- `max_size_bytes`: `1024..104857600` (1 KiB .. 100 MiB)

---

## 3. Giao thức Server-Sent Events (`GET /api/jobs/{job_id}/events`)

- Header phản hồi: `Content-Type: text/event-stream; charset=utf-8`, `Cache-Control: no-cache`, `Connection: keep-alive`.
- Ngay khi kết nối: server gửi tối đa **40 sự kiện gần nhất** từ backlog, tiếp theo là `: connected\n\n`.
- Định dạng mỗi sự kiện:
  ```text
  data: {"type":"item","phase":"crawl_html","discovered":12,"processed":4,"pending":8,"in_flight":2,"html_downloaded":3,"assets_downloaded":1,"duplicates_skipped":5,"failed_count":0,"skipped_count":0,"total_bytes":8420,"message":"[HTML OK cấp 1] ...","timestamp":1732350000.123}

  ```
  *(kết thúc bằng dòng trống `\n\n`)*.
- Mỗi 10 giây không có sự kiện mới, server gửi heartbeat `: keepalive\n\n`.
- Hàng đợi mỗi subscriber giới hạn 256 phần tử (`ArrayBlockingQueue`), ghi không chặn (`offer`) để client chậm không bao giờ làm nghẽn crawler.
