package com.insurbank.payment.application.port.in;

import com.insurbank.payment.application.command.ExecuteDisbursementCommand;

/** Chi tiền bồi thường đã được Policy duyệt vào tài khoản khách, mỗi claim đúng một lần. */
public interface ExecuteDisbursementUseCase {

    DisbursementResult execute(ExecuteDisbursementCommand command);
}
