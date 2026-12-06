# Kế hoạch triển khai: bộ dữ liệu và bộ chấm điểm OCR hóa đơn (tuần 5)

- **Ngày:** 2026-12-05
- **Thiết kế (đã duyệt 05/12/2026):** [2026-12-05-ocr-eval-dataset-design.md](2026-12-05-ocr-eval-dataset-design.md). Kế hoạch này không lặp lại lý do; mọi "mục X" bên dưới là mục trong bản thiết kế.
- **Thư mục làm việc:** `services/ai-intelligent-service` (gọi tắt `svc/`), trừ khi ghi rõ.

## 0. Trước khi bắt đầu

1. **Cài `uv`** nếu máy chưa có. Phiên làm việc này không tìm thấy `uv` trên PATH, nên hook `stop_verify.py` sẽ bỏ qua kiểm tra Python.
   - Windows: `winget install astral-sh.uv`.
   - Kiểm tra: `uv --version`, rồi `cd svc && uv sync && uv run pytest`. Lệnh này phải xanh trên `main` trước khi sửa gì.
2. **Tạo nhánh từ `origin/main`**, không từ `feat/e2e-premium-collection` (nhánh này đã merge).
3. **Ba PR nối tiếp nhau.** Mỗi PR một nhánh tạo từ `main`, sau khi PR trước đã merge:

| PR | Nhánh | Nội dung | Ước lượng |
| --- | --- | --- | --- |
| 1 | `feat/ai-invoice-domain` | Thiết kế + ADR-0015, domain hóa đơn (tiền, chữ số, thuế, bộ kiểm tra) | 1,5 ngày |
| 2 | `feat/ai-ocr-datagen` | Cấu hình công cụ, đặc tả schema 2, 12 hóa đơn golden, bộ sinh tập hiệu chỉnh, render và biến dạng, CI render | 2 ngày |
| 3 | `feat/ai-ocr-eval-runner` | Port, extractor giả, bộ chấm điểm, test tiêu chí 6.1, tài liệu | 1,5 ngày |

Mỗi PR chỉ được mở khi các lệnh sau đều xanh:

```bash
uv run ruff check . && uv run ruff format --check . && uv run --group datagen mypy src evals && uv run pytest
```

PR 1 chưa có `evals`, nên dùng `mypy src`.

Mô tả PR theo quy ước gốc: làm gì, vì sao, cách kiểm chứng, ghi chú phỏng vấn.

---

## PR 1: domain hóa đơn (`feat/ai-invoice-domain`)

Mọi code nằm trong `svc/src/insurbank_ai/domain/invoice/` và chỉ dùng thư viện chuẩn. Unit test nằm ở `svc/tests/unit/domain/invoice/`.

### 1.1 Tài liệu quyết định

- Commit bản thiết kế và kế hoạch này: `docs(plans): add OCR eval dataset design and plan`.
- Thêm `docs/adr/0015-synthetic-ocr-evaluation.md` theo `0000-template.md`, trạng thái **Proposed**.
  - Nội dung: mục 6.3 của thiết kế.
  - Thêm một dòng vào bảng trong `docs/adr/README.md`.

### 1.2 `amounts.py`: đọc và in số tiền

- `parse_vnd(text: str) -> Decimal`:
  - Chấp nhận nhóm 3 chữ số ngăn bằng `.`, `,` hoặc khoảng trắng, dùng một loại ngăn nhất quán ("21.838.000", "21,838,000", "21 838 000"), hoặc không ngăn ("21838000").
  - Cho phép hậu tố "đ", "đồng", "VND".
  - **Từ chối** (`AmountFormatError`) khi chuỗi mơ hồ hoặc có phần lẻ: "1.234,5", "12.34", trộn hai loại ngăn, nhóm không đủ 3 chữ số.
- `format_vnd(value: int) -> str` → "21.838.000".
- Test:
  - Bảng ví dụ hợp lệ và không hợp lệ.
  - Đi một vòng `format_vnd` → `parse_vnd` với 1.000 số ngẫu nhiên theo seed.

### 1.3 `vi_money_words.py`: số ↔ chữ tiếng Việt

- `to_words(value: int) -> str` (mục 5.5):
  - Dạng chuẩn, viết hoa chữ cái đầu, kết thúc "đồng". Ví dụ 21.838.000 → "Hai mươi mốt triệu tám trăm ba mươi tám nghìn đồng".
  - Quy tắc: "mốt" (21), "lăm" (15, 25), "tư" (24, không dùng cho 14), "linh" (105), "không trăm" trong nhóm giữa (1.005 → "một nghìn không trăm linh năm"), "mười" (10–19), "tỷ".
- `parse_words(text: str) -> int`:
  - Chuẩn hóa NFC, bỏ hoa/thường, gộp khoảng trắng.
  - Chấp nhận các biến thể: "ngàn", "lẻ", "tỉ", "năm"/"lăm", "một"/"mốt", "bốn"/"tư", có hoặc không "chẵn", có hoặc không "đồng".
  - Không đọc được thì ném `AmountWordsParseError`, không đoán.
- Phạm vi 0 ≤ n < 10^12; ngoài phạm vi thì ném `ValueError`.
- Test:
  - Toàn bộ 0–10.000 đi một vòng.
  - 10.000 số ngẫu nhiên `random.Random(20261115)` tới dưới 10^12 đi một vòng.
  - Bảng biến thể chính tả.
  - Bảng ví dụ viết tay cho các quy tắc ở trên.
  - Chuỗi rác thì ném lỗi.

### 1.4 `extraction.py`: mô hình dữ liệu

- Enum `InvoiceType` (`HOSPITAL`, `GARAGE`, `REPAIR_SLIP_HANDWRITTEN`) và `VatRate` (`KCT`, `0`, `5`, `8`, `10`, có hàm trả thuế suất dạng `Decimal`).
- `LineItem` và `InvoiceExtraction` là `@dataclass(frozen=True)`, có các trường của mục 5.1 trừ `labels`.
  - Mọi trường đều có thể `None`, vì OCR có thể bỏ sót.
  - Tiền là `Decimal | None`, ngày là `date | None`.
  - Danh sách dùng `tuple`.
  - Không có `field_confidence`.

### 1.5 `tax.py`: quy tắc thuế dùng chung

- `vat_amount(subtotal: Decimal, rate: VatRate) -> Decimal`: half-up tới đồng (`ROUND_HALF_UP`, `quantize(Decimal("1"))`). `KCT` và `0` trả 0.
- Bộ sinh (PR 2) và bộ kiểm tra cùng gọi hàm này. Đây là nơi duy nhất định nghĩa quy tắc làm tròn.
- Test: M1 (14.818.182 × 10% → 1.481.818), các ca làm tròn ở .5.

### 1.6 `validation.py`: bộ kiểm tra cứng

- Các kiểu dữ liệu:
  - `FindingCode`: enum gồm các mã ở mục 5.5.
  - `Finding`: dataclass frozen gồm `code`, `field`, `expected: str | None`, `actual: str | None`, `message`.
  - `validate(extraction) -> tuple[Finding, ...]`: thứ tự kết quả tất định.
- Thứ tự kiểm tra. Nếu thiếu dữ liệu đầu vào thì bỏ qua kiểm tra đó, vì đã có `MISSING_REQUIRED_FIELD`:
  1. **Trường bắt buộc** theo `invoice_type` (mục 5.5).
  2. **Định dạng:**
     - MST: `^\d{10}(-\d{3})?$`.
     - Ký hiệu hóa đơn: chỉ kiểm với `HOSPITAL`/`GARAGE`. Regex viết **sau khi đối chiếu TT 78/2021**; ghi điều khoản đã đối chiếu vào docstring.
  3. **Từng dòng:** `quantity × unit_price == amount` → `LINE_ARITHMETIC_MISMATCH`, `field = line_items[i].amount`.
  4. **Tổng các dòng** `== subtotal` → `LINE_SUM_MISMATCH`.
  5. **Thuế:** với mỗi nhóm thuế suất, `vat_amount(...)` tính lại `==` thuế in → `VAT_MISMATCH`. Hóa đơn chỉ in một dòng thuế thì so với tổng thuế của các nhóm.
  6. **Tổng:** `subtotal + vat_amount == total_amount` → `TOTAL_MISMATCH`.
  7. **Tiền bằng chữ:** đọc được thì so với `total_amount` → `AMOUNT_WORDS_DIGITS_MISMATCH`; không đọc được → `AMOUNT_WORDS_UNPARSEABLE`.
  8. **Ngày:** báo `DATE_INCONSISTENT` khi có một trong ba điều sau:
     - `service_start > service_end`;
     - `issue_date < service_start`;
     - `issue_date > service_end + 30 ngày`.

     Cửa sổ 30 ngày là lựa chọn của kế hoạch này. Đặt nó thành hằng số `ISSUE_DATE_GRACE_DAYS` có docstring giải thích, và ghi vào thiết kế khi cập nhật.
- Test dùng fixture `clean_hospital()`, `clean_garage()`, `clean_handwritten_slip()` dựng tay trong `conftest.py`:
  - Mỗi fixture sạch thì không có `Finding` nào. Đây là chỗ chứng minh phiếu viết tay không bị kiểm ký hiệu, MST hay thuế.
  - Mỗi mã có ít nhất một test kích hoạt, sửa đúng một trường bằng `dataclasses.replace`.
  - Kiểu giả mạo của H4: chỉ sửa tổng → đúng `{TOTAL_MISMATCH, AMOUNT_WORDS_DIGITS_MISMATCH}`.
  - Thiếu trường thì chỉ báo `MISSING_REQUIRED_FIELD`, không ném exception.
  - Thay chuỗi có dấu bằng dạng NFD thì kết quả vẫn như dạng NFC.

### 1.7 Test giữ domain thuần

- `svc/tests/unit/domain/test_domain_purity.py`: duyệt AST mọi file trong `src/insurbank_ai/domain/`.
  - Fail nếu import `fastapi`, `pydantic`, `langchain*`, `sqlalchemy`, `httpx`, `structlog` hoặc `insurbank_ai.{application,infrastructure,api}`.
  - Đây là bản Python của `ArchitectureTest` bên Java.

**Xong PR 1 khi:** các lệnh ở mục 0 xanh, và mỗi mã `FindingCode` có ít nhất một test kích hoạt và một fixture sạch không kích hoạt.

---

## PR 2: bộ sinh dữ liệu (`feat/ai-ocr-datagen`)

### 2.1 Cấu hình công cụ

- `pyproject.toml`:
  - Nhóm `datagen`: `jinja2`, `playwright`, `pillow`, `numpy`. Thêm `jinja2` vào nhóm `dev`. Không đổi `default-groups`, để `uv sync --no-dev` trong Dockerfile vẫn không cài `datagen` vào image.
  - `[tool.pytest.ini_options]`:
    - `pythonpath = ["."]`, để test import được `evals`;
    - thêm marker `render: cần Playwright Chromium`;
    - `addopts = "-m 'not integration and not evals and not render'"`.
  - `[tool.ruff] src = ["src", "tests", "evals"]`.
  - Chạy `uv lock` và commit `uv.lock`.
- `.gitignore`: thêm `mock-data/claims/generated/`.
- Sửa lệnh mypy thành `uv run --group datagen mypy src evals` ở các nơi:
  - `.claude/hooks/stop_verify.py`, kèm cả docstring;
  - `Makefile` (`lint-ai`);
  - `CLAUDE.md` gốc (mục Lệnh);
  - `svc/CLAUDE.md`.
- `.github/workflows/ai-ci.yml`:
  - Đổi bước mypy như trên.
  - Thêm hai bước `uv run --group datagen playwright install --with-deps chromium` và `uv run --group datagen pytest -m render`.
  - Thêm `evals` vào phạm vi kiểm tra; `paths` đã bao `services/ai-intelligent-service/**`.

**Quy tắc import:** chỉ `render_png.py` được import `playwright`, chỉ `degrade.py` được import `PIL`/`numpy`, và import ở đầu file nào thì chỉ file đó dùng. Các module còn lại của `evals.datagen` chỉ dùng thư viện chuẩn, `jinja2` và `insurbank_ai.domain`, để unit test mặc định chạy được với nhóm `dev`.

### 2.2 Đặc tả schema 2: `svc/evals/datagen/spec.py`

- Các dataclass:
  - `InvoiceSpec`: `schema_version`, `doc_id`, `data_class`, một `InvoiceExtraction`, `labels: SpecLabels`.
  - `SpecLabels`: `tampering: tuple[Tampering, ...]`, `expected_findings: tuple[FindingCode, ...]`, `quality_profile`, `case_id: str | None`, `degrade_overrides` (dùng cho E1: xoay 7°).
  - `Tampering`: `kind`, `field`, `original`.
- `load_spec(path)`, `dump_spec(spec) -> str`.
  - JSON có `sort_keys`, thụt lề 2, `ensure_ascii=False`, kết thúc bằng `\n`.
  - Tiền ghi dạng số nguyên JSON; ngày dạng ISO.
  - Đây là điều kiện để bộ sinh tái lập được từng byte.
- `check_spec(spec)` kiểm tra bất biến của chính đặc tả, độc lập với bộ kiểm tra:
  - `data_class == "SYNTHETIC"`;
  - `expected_findings` khớp bảng ở mục 5.4 theo `tampering`;
  - hóa đơn sạch thì các con số khớp nhau, tính bằng `tax.vat_amount` và `to_words`.

### 2.3 Danh mục hư cấu

- `mock-data/claims/sellers.json`: khoảng 15 bệnh viện và 15 garage.
  - Mỗi mục có tên có dấu, MST 10 chữ số, địa chỉ, `kind`.
  - Phải có người bán của golden, ví dụ "Bệnh viện Đa khoa An Phúc", MST 0319876543.
- `svc/evals/datagen/fixtures.py`: danh sách họ tên, tên đường, chẩn đoán và hạng mục sửa chữa, tất cả hư cấu.
  - CCCD hư cấu dùng mã tỉnh không tồn tại, theo mục 9 của thiết kế.
  - Mã hàng mở rộng từ `mock-data/price_reference.csv`.

### 2.4 Mười hai hóa đơn golden

- Viết `svc/evals/datagen/golden.py`: script một lần, chạy bằng `python -m evals.datagen.golden`.
  - Script dựng 12 đặc tả theo bảng ở mục 5.2 rồi ghi ra `mock-data/claims/invoices/<CASE>.json`.
  - Commit cả script lẫn 12 file JSON. Script là "nguồn", JSON là đáp án được review.
- Ràng buộc từng ca:
  - **H1, H4:** giữ nguyên số liệu. Chuyển sang có dấu và schema 2. `_expected_checks` của H4 chuyển vào `labels`; `einvoice_lookup_total` được ghi vào registry ở 2.6.
  - **Tổng:** `total_amount` khớp `expected.claimed_amount`. E1 in 8.450.000.
  - **Garage:** tiền hàng chọn theo quy tắc làm tròn ở mục 5.1, ví dụ M1 là 14.818.182.
  - **M3:** `REPAIR_SLIP_HANDWRITTEN`, có dòng đèn pha 14.500.000.
  - **E3:** `free_text_notes` đọc từ `E3_free_text.txt`.
- `mock-data/claims/golden_cases.json`: chỉ đổi `inputs.invoice` của 10 ca còn lại thành `"invoices/<CASE>.json"`. Không đổi `expected`.
- `svc/tests/unit/test_golden_cases.py`: thay `test_invoice_line_items_are_consistent` bằng các test:
  - 12 đặc tả load được và qua `check_spec`;
  - tổng in bằng `claimed_amount`, trừ E1;
  - `validate(spec.extraction)` trả **đúng** tập `expected_findings`. Ví dụ H4 trả `{TOTAL_MISMATCH, AMOUNT_WORDS_DIGITS_MISMATCH}`; M2, M3, H3 không trả mã nào.

### 2.5 Bộ sinh tập hiệu chỉnh: `svc/evals/datagen/calibration.py`

- `generate(seed: int, count: int = 300) -> list[InvoiceSpec]`.
  - Mỗi hóa đơn có RNG riêng `random.Random(f"{seed}:{index}")`. Seed dạng chuỗi tất định, không phụ thuộc `PYTHONHASHSEED`.
  - Không đọc giờ hệ thống. Ngày sinh quanh `2026-11-15`.
- **Phân bổ cố định theo chỉ số**, không rút thăm, để tỷ lệ luôn đúng:
  - 60/40 HOSPITAL/GARAGE;
  - 50% sạch;
  - phần giả mạo chia vòng tròn cho 7 loại ở mục 5.3;
  - hồ sơ chất lượng 30/50/20.
- **Sinh hóa đơn sạch trước, rồi áp đúng một phép giả mạo** theo cột "Kẻ giả mạo sửa gì" ở mục 5.4.
  - Mỗi phép giả mạo là một hàm thuần `(spec, rng) -> spec`, ghi `Tampering(original=...)` và `expected_findings` theo bảng.
  - `VAT` chỉ áp lên hóa đơn có thuế suất khác `KCT`. Bộ phân bổ phải chọn hóa đơn có thuế cho loại này.
  - `UNKNOWN_TAX_CODE` sinh MST đúng định dạng, không có trong `sellers.json`.
- Test (mặc định, không cần trình duyệt):
  - Cùng seed thì `dump_spec` giống hệt; khác seed thì khác.
  - Tỷ lệ phân bổ đúng.
  - Mọi đặc tả qua `check_spec`.
  - **Với mỗi loại giả mạo, `validate()` trả đúng tập `expected_findings`; hóa đơn sạch không có mã nào.**

### 2.6 HTML, registry, manifest

- `render_html.py`:
  - Ba template Jinja2 trong `svc/evals/datagen/templates/` (bệnh viện, garage, phiếu viết tay), `autoescape=True`.
  - Font OFL lưu ở `svc/evals/datagen/assets/fonts/`, kèm `OFL.txt`, nạp bằng `@font-face`.
  - Watermark "DỮ LIỆU GIẢ LẬP".
  - Tiền in bằng `format_vnd`.
- `registry.py`: sinh `einvoice_registry.json` theo mục 5.7.
  - Hóa đơn bị sửa vẫn ghi giá trị gốc.
  - Không ghi `UNKNOWN_TAX_CODE` và phiếu viết tay.
- `manifest.py`: sinh `manifest.jsonl` theo mục 5.7, với `input_sha256` là hash của byte đầu vào.
- `__main__.py`: CLI `build --set golden|calibration [--seed] [--count] [--out] [--no-render]`.
  - Thư mục đầu ra: `<out>/<dataset_version>/<set>/`.
  - Thư mục đã có thì ghi đè sạch, không trộn với lần build cũ.
- Test:
  - Render HTML hai lần thì giống từng byte.
  - HTML chứa watermark và tổng đã định dạng.
  - Build `--no-render` vào `tmp_path` sinh đủ file; manifest có `input_sha256` khớp byte HTML.

### 2.7 PNG và biến dạng

- `render_png.py`: Playwright Chromium.
  - Viewport A4, `device_scale_factor` cố định, ảnh chụp cả trang.
  - Mở một trình duyệt cho cả lần build, không mở lại cho từng ảnh.
- `degrade.py`: Pillow + numpy, theo mục 5.7.
  - Tham số rút từ RNG của từng hóa đơn; `degrade_overrides` ghi đè được (E1: xoay 7°).
  - Nén JPEG được mô phỏng bằng encode rồi decode. File cuối là PNG có tEXt gồm `data_class=SYNTHETIC` và `doc_id`.
- Test `@pytest.mark.render`: H1 `CLEAN` và E1 `POOR` mở được, kích thước đúng, có metadata.
- Tự kiểm tra bằng mắt: build golden có render, mở vài ảnh `PHONE` và `POOR`. Chép 2–3 ảnh đại diện vào mô tả PR, không commit ảnh.

### 2.8 Tài liệu

- Cập nhật `mock-data/README.md` (tiếng Anh) và `docs/claim-mock-data.md`:
  - schema 2, `sellers.json`, `generated/`;
  - giả định thuế suất và quy tắc làm tròn, thêm vào dưới GĐ-8;
  - cửa sổ 30 ngày.
- Cập nhật thiết kế: ghi cửa sổ 30 ngày vào mục 5.5.

**Xong PR 2 khi:**
- Các lệnh ở mục 0 xanh, và `pytest -m render` xanh trên máy và trên CI.
- `build --set golden` và `build --set calibration` chạy được trên Windows.

---

## PR 3: port, extractor giả, bộ chấm điểm (`feat/ai-ocr-eval-runner`)

### 3.1 Port

- `svc/src/insurbank_ai/application/ports/vision.py`:
  - `VisionExtractorPort` (Protocol, `async def extract(image: bytes, invoice_type: InvoiceType) -> ExtractionResult`);
  - `ExtractionResult`: dataclass frozen, theo mục 5.6.
- Cập nhật docstring của `application/ports/__init__.py`.

### 3.2 Extractor giả

- `svc/src/insurbank_ai/infrastructure/fakes/fake_vision_extractor.py`.
- Constructor nhận `answers: Mapping[str, InvoiceExtraction]` (sha256 → đáp án), `profile: FakeProfile` và `seed: int`.
  - Code trong `src/` **không** đọc manifest hay import `evals`. Ai dùng fake thì tự dựng bảng đáp án, nên `src/` vẫn độc lập với công cụ.
- Hash không có trong bảng thì ném `UnknownImageError`.
- Các hồ sơ (mục 5.6) là hàm thuần trên `InvoiceExtraction`, RNG lấy theo `f"{seed}:{sha256}"`:
  - `DROP_DIACRITICS`: bỏ dấu bằng `unicodedata` NFD rồi lọc dấu, áp lên các trường chữ. "đ/Đ" đổi thành "d/D".
  - `DIGIT_SWAP`: chọn một trường tiền (tổng, tiền hàng, thuế hoặc thành tiền một dòng), đổi một chữ số khác 0 ở đầu thành chữ số khác.
  - `WORDS_COPY_DIGITS`: `amount_in_words = to_words(total_amount)`.
  - `MISSING_FIELDS`: bỏ trống một trường bắt buộc theo `invoice_type`.
- `extractor_id = f"fake:{profile}"`; `raw_output` là JSON của kết quả.
- Test:
  - Mỗi hồ sơ làm đúng việc của nó và tất định theo seed.
  - `PERFECT` trả đúng đáp án.
  - Hash lạ thì ném lỗi.

### 3.3 Bộ chấm điểm: `svc/evals/ocr/`

- `dataset.py`: đọc `manifest.jsonl` và các đặc tả; dựng `answers` cho fake từ `input_sha256`.
- `runner.py`: chạy tuần tự từng tài liệu qua port.
  - Lỗi của extractor được ghi thành kết quả `ERROR` cho tài liệu đó. Bộ chấm không dừng, và tài liệu lỗi bị tính là sai mọi trường.
- `metrics.py`: hàm thuần, theo mục 5.4 và 5.8.
  - Độ chính xác theo trường và theo tài liệu, chia theo `quality_profile`.
  - So khớp trường: NFC rồi gộp khoảng trắng; dòng hàng so theo chỉ số, số dòng lệch thì mọi trường của dòng thừa hoặc thiếu đều tính sai.
  - Bắt được, FP, mã ngoài dự kiến, tỷ lệ lọt qua; các loại chưa có bộ phát hiện tách riêng.
- `report.py`: ghi `report.json` (có `report_schema_version`) và `report.md`.
  - Đầu `report.md` luôn là câu cảnh báo ở mục 6.4, lấy từ một hằng số duy nhất.
- `__main__.py`: `run --dataset <dir> --extractor fake:<PROFILE> [--seed] [--out]`.
  - Mặc định ghi vào `<dataset>/reports/<extractor>/`, nằm trong `generated/` bị gitignore.
- Test:
  - `metrics` chạy trên dữ liệu dựng tay nhỏ, có kết quả tính bằng tay.
  - `report.md` có câu cảnh báo.
  - Ghi chú: tài liệu sạch mà fake bị lỗi đọc cũng có thể làm bộ kiểm tra báo mã (ví dụ `DIGIT_SWAP` gây `TOTAL_MISMATCH`). FP chỉ tính với hồ sơ đọc đúng; với hồ sơ có lỗi đọc, các mã đó được đếm là "bắt được lỗi đọc". Ghi định nghĩa này vào `evals/README.md`.

### 3.4 Test tiêu chí 6.1

- `svc/tests/unit/tooling/test_week5_targets.py`, chạy mặc định:
  - build golden và calibration `--no-render` vào `tmp_path`, seed `20261115`, 300 hóa đơn;
  - chạy ba extractor giả;
  - kiểm từng gạch đầu dòng của mục 6.1.
- Đặt ngân sách thời gian: cả file dưới 30 giây. Nếu chậm hơn thì dùng fixture `scope="module"` để build một lần.

### 3.5 Tài liệu

- `svc/evals/README.md` (tiếng Anh):
  - cài đặt, `playwright install`, build, chấm;
  - bảng metric và định nghĩa FP, "lọt qua";
  - câu cảnh báo ở mục 6.4.
- `svc/README.md` và `README.md` gốc (tiếng Anh): một dòng trạng thái và liên kết tới `evals/README.md`.
- `svc/CLAUDE.md`: thêm mục "Bộ đánh giá OCR" (lệnh, quy tắc import ở 2.1, không commit báo cáo).

**Xong PR 3 khi:**
- Các lệnh ở mục 0 xanh.
- `test_week5_targets.py` xanh trên CI.
- Chạy tay `build --set calibration` có render rồi `run --extractor fake:PERFECT` trên Windows ra báo cáo đúng mục 6.1. Dán phần tóm tắt `report.md` vào mô tả PR.

---

## Sau tuần 5

- ADR-0015 chuyển Accepted khi Thien duyệt PR 3.
- Tuần 6 bắt đầu từ mục 10 của thiết kế, có brainstorm riêng cho ba quyết định còn mở.

## Lựa chọn của kế hoạch này (chưa có trong thiết kế)

- Cửa sổ ngày phát hành hóa đơn: tối đa `service_end + 30 ngày`.
- Dùng `uv run --group datagen` thay vì đưa `datagen` vào nhóm mặc định, để image Docker không có Playwright.
- `FakeVisionExtractor` nhận bảng đáp án thay vì đọc manifest, để `src/` không phụ thuộc `evals/`.
- Mười hai đặc tả golden được sinh bằng script rồi commit cả script và JSON.
- Định nghĩa FP khi extractor đọc sai (mục 3.3).
- Thêm test giữ domain thuần (1.7).
- Chia 3 PR như bảng ở mục 0.
