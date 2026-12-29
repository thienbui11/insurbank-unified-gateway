# ADR-0022: Người nộp không quyết định hồ sơ của chính mình, và người duyệt không tự khai claim

- **Trạng thái:** Accepted
- **Ngày:** 2026-12-29
- **Người quyết định:** Thien

## Bối cảnh

Nộp hồ sơ và duyệt chi là hai scope khác nhau (`claims:submit`, `claims:approve`), nhưng không có gì cấm một người giữ cả hai: tài khoản demo `reviewer` là như vậy. Rà soát ngày 29/12 chạy thử qua HTTP và thấy một người chi được tiền một mình, theo hai lối:

- **`POST /v1/claims/{claimId}/review`** không so người duyệt với người nộp. Người nộp có thêm quyền duyệt tự duyệt hồ sơ của mình: `200`, tiền được chi.
- **`POST /v1/claims/{claimId}/approval`** nhận cả người duyệt. Ở đây bên gọi tự khai số tiền, Fraud Score và hóa đơn, không qua AI: `201`, tiền được chi. Gateway mở `/api/policy/v1/**` nên trình duyệt gọi được. Tuần 9 đây là cách duy nhất để người duyệt chi hồ sơ; từ tuần 10 đã có `/review`, và trong repo chỉ còn test dùng lối này với quyền người duyệt.

Ngân hàng gọi nguyên tắc cần giữ là "bốn mắt" (maker-checker): người lập lệnh và người duyệt lệnh là hai người.

## Quyết định

1. **Luật xét theo từng hồ sơ, không theo vai trò.** `sub` của người gọi `/review` trùng `submitted_by` thì trả `403 CLAIM_SELF_REVIEW`, không ghi gì. Áp cho cả duyệt lẫn từ chối: người nộp không được khép lại hồ sơ mà người khác chưa xem.
2. **`/approval` chỉ dành cho tài khoản dịch vụ** (`claims:approve:auto`, Fraud Score dưới 30). Người duyệt chỉ quyết định hồ sơ đã có người khác nộp, qua `/review`.
3. **Database giữ cùng luật, cho cả hai lối (V8).** Use case trả lời rõ ràng và `ClaimSubmission.approve/reject` ném lỗi nếu bị gọi sai, nhưng pod bản cũ còn chạy lúc triển khai hay sau khi quay lui thì chưa biết luật. `ck_claim_submission_four_eyes` chặn người nộp tự duyệt; `ck_claim_manual_from_submission` chặn claim ghi tên người duyệt mà không đi từ một hồ sơ đã nộp.
4. **Ràng buộc là `NOT VALID`.** Hồ sơ đã chi sai trước V8 là bằng chứng kiểm toán: không sửa, và không làm hỏng lần triển khai. PostgreSQL vẫn kiểm một dòng cũ khi dòng đó bị `UPDATE`; hiện không code nào sửa hồ sơ đã quyết định, lần bổ sung dữ liệu sau này phải bỏ qua chúng.

## Hệ quả

- Tích cực: muốn chi một hồ sơ cần người duyệt thì phải có hai tài khoản, ở mọi pod (cũ lẫn mới), kể cả gọi thẳng vào Policy. Một người có đủ cả hai vai trò vẫn không tự duyệt được.
- Tiêu cực / chi phí:
  - `POST .../approval` bỏ quyền `claims:approve` (phá vỡ hợp đồng; trong repo chỉ có test bị ảnh hưởng).
  - Chỉ nhận ra **tài khoản**, không nhận ra con người: một người giữ hai tài khoản vẫn qua được. Đó là việc của khâu cấp tài khoản.
  - Ai giữ `claims:approve:auto` vẫn được tin về số tiền và Fraud Score họ khai, nên không được cấp scope này cho người. Realm của repo không khai báo scope đó (`KeycloakRealmTest` kiểm).
  - Hồ sơ sạch (Fraud Score dưới 30, hóa đơn khớp sổ) vẫn tự duyệt mà không có người thứ hai: đó là quyết định của ADR-0010 và 0017, không đổi ở đây.
  - Lúc triển khai cuốn chiếu, tự duyệt qua pod bản cũ, theo lối nào, cũng nhận lỗi 5xx thay vì 403: transaction quay lui, không chi.
  - Người nộp nhầm không tự hủy được hồ sơ, phải nhờ người duyệt từ chối.
- Việc phải làm kèm theo: sau khi triển khai, tìm hồ sơ cũ đã chi theo từng lối:

  ```sql
  SELECT claim_id FROM policy.claim_submission WHERE reviewed_by = submitted_by;
  SELECT claim_id, approved_by FROM policy.claim
  WHERE approved_by <> 'system:auto' AND client_id <> 'policy:claim-submission';
  ```

## Phương án đã cân nhắc

| Phương án | Vì sao không chọn |
| --- | --- |
| Tách vai trò trên Keycloak, không ai có cả hai | Chỉ đúng tới lần gán vai trò sai kế tiếp; trưởng nhóm vừa nộp vừa duyệt hồ sơ người khác là chuyện bình thường |
| Ẩn nút Duyệt trên trang web | Không chặn được người gọi thẳng API |
| Chỉ chặn ở `/review` | Còn nguyên lối `/approval`, lối này còn bỏ qua cả AI |
| Bỏ hẳn `/approval` | Tài khoản dịch vụ và test end-to-end vẫn cần đường duyệt máy với máy |

## Câu trả lời phỏng vấn (1-2 câu)

> Quyền theo vai trò trả lời "người này được duyệt hồ sơ không", còn bốn mắt hỏi "người này được duyệt hồ sơ **này** không", nên phải so với người nộp ngay trong transaction duyệt. Database giữ cùng luật đó để pod bản cũ hay một câu SQL sai cũng không vượt qua được.
