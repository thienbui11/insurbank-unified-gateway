package com.insurbank.policy.application.port.in;

import com.insurbank.policy.application.command.ReviewClaimCommand;

/** Người duyệt duyệt chi hoặc từ chối hồ sơ đang chờ. */
public interface ReviewClaimUseCase {

    ReviewClaimResult review(ReviewClaimCommand command);
}
