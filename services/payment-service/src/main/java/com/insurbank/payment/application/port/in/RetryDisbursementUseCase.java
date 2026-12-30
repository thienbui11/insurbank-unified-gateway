package com.insurbank.payment.application.port.in;

import com.insurbank.payment.application.command.RetryDisbursementCommand;

/** Chi lại một lệnh chi bồi thường đã thất bại, theo yêu cầu của người duyệt (ADR-0023). */
public interface RetryDisbursementUseCase {

    RetryDisbursementResult retry(RetryDisbursementCommand command);
}
