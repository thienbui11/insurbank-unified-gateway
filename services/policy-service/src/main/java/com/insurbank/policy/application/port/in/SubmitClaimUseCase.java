package com.insurbank.policy.application.port.in;

import com.insurbank.policy.application.command.SubmitClaimCommand;

/** Nhận hồ sơ bồi thường kèm ảnh: kiểm hợp đồng, gửi OCR, lưu hồ sơ chờ job thẩm định. */
public interface SubmitClaimUseCase {

    SubmitClaimResult submit(SubmitClaimCommand command);
}
