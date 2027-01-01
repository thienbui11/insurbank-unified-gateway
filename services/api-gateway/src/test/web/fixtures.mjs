/*
 * Hồ sơ mẫu của trang web.
 * real: phản hồi nguyên văn của Policy, AI Service (qua Policy) và Payment trong lượt demo 28/12/2026 trên dữ liệu giả lập;
 *       chỉ bỏ buyer_citizen_id, khóa mà AI Service từ PR 65 cũng không trả ra nữa.
 * derived: trạng thái khó tạo lại, đổi ít trường nhất từ một hồ sơ thật và ghi rõ vì sao.
 */
import { readFileSync } from 'node:fs';

const read = (name) => JSON.parse(readFileSync(new URL(`./fixtures/${name}.json`, import.meta.url), 'utf8'));
const vnd = (amount) => ({ amount: `${amount}.00`, currency: 'VND' });

export const real = { e3: read('e3'), h4: read('h4'), h5: read('h5'), m4: read('m4') };

let next = 0;
/** Bản sao có mã hồ sơ riêng để máy chủ xem trước phục vụ được từng trạng thái. */
function from(name, why, change) {
  const copy = structuredClone(real[name]);
  const claimId = 'CLM-2026-' + (0xa0 + next++).toString(16).toUpperCase().padStart(12, '0');
  copy.claim.claimId = claimId;
  if (copy.claim.decision) copy.claim.decision.claimId = claimId;
  if (copy.payout) copy.payout.claimId = claimId;
  change(copy);
  return { ...copy, from: name, why };
}

/** Lùi về lúc chờ người duyệt: chưa có người quyết định, chưa có dòng tiền, chưa có lệnh chi. */
function awaiting(x) {
  Object.assign(x.claim, { status: 'AWAITING_REVIEW', rejectionReason: null, reviewedBy: null, decidedAt: null, decision: null });
  x.payout = null;
}

/** Lùi về trước khi thẩm định xong. */
function unassessed(x, status) {
  awaiting(x);
  Object.assign(x.claim, { status, assessment: null, behaviorStatus: null, attempts: 0, nextAttemptAt: '2026-12-28T03:18:00Z' });
}

/** OCR chưa xong: job chưa có kết quả. */
function reading(x) {
  unassessed(x, 'OCR_PENDING');
  x.claim.invoice = null;
  Object.assign(x.ocr, { status: 'PROCESSING', completedAt: null, result: null, extractor: null });
}

/** Đổi cả ba nơi ghi số tiền thẩm định: hồ sơ, báo cáo và danh sách điều chỉnh. */
function assessed(x, { claimed, covered, approved }, adjustments) {
  const { assessment } = x.claim;
  Object.assign(assessment, { claimedAmount: vnd(claimed), coveredAmount: vnd(covered), approvedAmount: vnd(approved) });
  Object.assign(assessment.report, {
    claimedAmount: String(claimed), coveredAmount: String(covered), approvedAmount: String(approved), adjustments,
  });
  x.ocr.result.extraction.total_amount = String(claimed);
}

function decided(x, proposed, approved) {
  Object.assign(x.claim.decision, { proposedAmount: vnd(proposed), approvedAmount: vnd(approved) });
  if (x.payout) x.payout.amount = vnd(approved);
}

export const derived = {
  e3Reading: from('e3', 'AI chưa đọc xong ảnh', reading),
  e3ReadButPending: from('e3', 'AI đọc xong nhưng Policy chỉ đổi trạng thái khi thẩm định xong', (x) => unassessed(x, 'OCR_PENDING')),
  e3Assessing: from('e3', 'thẩm định đang thử lại', (x) => unassessed(x, 'ASSESSING')),
  e3Retried: from('e3', 'một lần dịch vụ không trả lời trong lúc thẩm định', (x) => {
    unassessed(x, 'ASSESSING');
    x.claim.attempts = 1;
  }),
  e3Awaiting: from('e3', 'chờ người duyệt, trước quyết định thật', awaiting),
  h4Awaiting: from('h4', 'chờ người duyệt, trước khi bị từ chối thật', awaiting),
  h5Awaiting: from('h5', 'chờ người duyệt, AI giữ số tiền', awaiting),
  e3Duplicate: from('e3', 'hóa đơn đã được duyệt chi ở hồ sơ khác', (x) => {
    awaiting(x);
    x.claim.invoice.duplicateOfClaimId = real.e3.claim.claimId;
  }),
  e3Blurred: from('e3', 'ảnh mờ: không có số tiền, điểm và điều khoản như ca E1', (x) => {
    awaiting(x);
    const { assessment } = x.claim;
    Object.assign(assessment, { claimedAmount: null, coveredAmount: null, approvedAmount: null, fraudScore: null, citedClauses: [] });
    Object.assign(assessment.report, {
      claimedAmount: null, coveredAmount: null, approvedAmount: null, fraud: null, citedClauses: [], adjustments: [], lines: [],
      reasons: [{ code: 'OCR_UNREADABLE', clauseId: 'SK-6.1', detail: 'Không đọc chắc được số tiền trên ảnh' }],
      customerAction: 'REQUEST_RESUBMIT_IMAGE',
    });
    x.claim.invoice.check = 'MISSING';
    Object.assign(x.ocr.result.extraction, { total_amount: null, line_items: [], amount_in_words: null, free_text_notes: null });
  }),
  e3AuditUnavailable: from('e3', 'LLM thẩm định quá trần thời gian: biết tổng hóa đơn, chưa tính được phần bảo hiểm', (x) => {
    awaiting(x);
    const { assessment } = x.claim;
    Object.assign(assessment, { coveredAmount: null, approvedAmount: null, citedClauses: [] });
    Object.assign(assessment.report, {
      coveredAmount: null, approvedAmount: null, citedClauses: [], adjustments: [], lines: [],
      reasons: [{ code: 'AUDIT_UNAVAILABLE', clauseId: null, detail: 'LLM quá 90 giây' }],
    });
    assessment.report.audit.status = 'UNAVAILABLE';
  }),
  e3Paying: from('e3', 'đã duyệt, lệnh chi chưa tạo', (x) => { x.payout = null; }),
  e3Unknown: from('e3', 'mất phản hồi của ngân hàng', (x) => {
    Object.assign(x.payout, { status: 'UNKNOWN', bankReference: null, completedAt: null });
  }),
  e3PayoutFailed: from('e3', 'tài khoản nhận bị khóa', (x) => {
    Object.assign(x.payout, { status: 'FAILED', bankReference: null, failureCode: 'ACCOUNT_BLOCKED' });
  }),
  e3NeverReceived: from('e3', 'lệnh chi không tới được ngân hàng trước khi hết hạn', (x) => {
    Object.assign(x.payout, { status: 'FAILED', bankReference: null, failureCode: 'BANK_NOT_RECEIVED' });
  }),
  e3PayoutUnavailable: from('e3', 'Payment không trả lời khi hỏi lệnh chi', (x) => {
    x.payout = { error: 'Hệ thống chưa trả lời được, thử lại sau (503)' };
  }),
  e3AutoApproved: from('e3', 'điểm 0 nên hệ thống tự duyệt', (x) => {
    Object.assign(x.claim, { reviewedBy: 'system:auto' });
    x.claim.decision.approvedBy = 'system:auto';
    x.claim.assessment.decision = x.claim.assessment.report.decision = 'APPROVE';
    x.claim.assessment.fraudScore = 0;
    x.claim.assessment.report.fraud = { score: 0, routing: 'AUTO', signals: [] };
    x.ocr.result.extraction.free_text_notes = null;
  }),
  e3ReviewerLower: from('e3', 'người duyệt chốt 900.000', (x) => decided(x, 900000, 900000)),
  e3ReviewerHigher: from('e3', 'người duyệt chốt 1.100.000, vẫn trong phần được bảo hiểm', (x) => decided(x, 1100000, 1100000)),
  e3LimitCut: from('e3', 'người duyệt chốt 900.000, hạn mức năm chỉ còn 700.000', (x) => {
    decided(x, 900000, 700000);
    x.claim.decision.remainingLimit = vnd(0);
  }),
  e3LimitExhausted: from('e3', 'hồ sơ khác vừa dùng hết hạn mức', (x) => {
    Object.assign(x.claim, { status: 'REJECTED', rejectionReason: 'LIMIT_EXHAUSTED' });
    decided(x, 960000, 0);
    Object.assign(x.claim.decision, { status: 'REJECTED', decision: 'REJECT', rejectionReason: 'LIMIT_EXHAUSTED', remainingLimit: vnd(0) });
    x.payout = null;
  }),
  e3ReviewerRejected: from('e3', 'người duyệt từ chối', (x) => {
    Object.assign(x.claim, { status: 'REJECTED', rejectionReason: 'REVIEWER_REJECTED', decision: null });
    x.payout = null;
  }),
  m4AnnualLimit: from('m4', 'AI từ chối vì hạn mức năm đã hết, như hồ sơ thua trong ca E2', (x) => {
    Object.assign(x.claim, { benefit: 'INPATIENT', invoiceType: 'HOSPITAL' });
    Object.assign(x.claim.assessment.report, {
      reasons: [{ code: 'BENEFIT', clauseId: 'SK-4.1', detail: 'Quyền lợi áp dụng' }],
      adjustments: [{ code: 'ANNUAL_LIMIT', clauseId: 'SK-4.1', detail: 'Hạn mức nội trú năm 100.000.000, đã dùng 100.000.000, còn 0' }],
    });
  }),
  h5ReviewerLower: from('h5', 'AI giữ số tiền, người duyệt chốt 50.000.000', (x) => decided(x, 50000000, 50000000)),
  e3LineExcluded: from('e3', 'số tiền của ca H2: có dòng thực phẩm chức năng ngoài phạm vi', (x) => {
    awaiting(x);
    assessed(x, { claimed: 1950000, covered: 1100000, approved: 880000 }, [
      { code: 'LINE_EXCLUDED', clauseId: 'SK-5.1', detail: 'Dòng 4 "Thực phẩm chức năng" 850.000 thuộc loại trừ SK-5.1' },
      { code: 'COPAY', clauseId: 'SK-4.3', detail: 'Đồng chi trả 20%: khách tự trả 220.000' },
    ]);
  }),
  m4Deductible: from('m4', 'số tiền của ca M1: chỉ khấu trừ 500.000', (x) => {
    awaiting(x);
    assessed(x, { claimed: 16300000, covered: 16300000, approved: 15800000 }, x.claim.assessment.report.adjustments);
    x.claim.assessment.decision = x.claim.assessment.report.decision = 'APPROVE';
    x.claim.assessment.report.reasons = [{ code: 'BENEFIT', clauseId: 'XE-2.1', detail: 'Quyền lợi áp dụng' }];
  }),
  e3Failed: from('e3', 'AI đọc ảnh thất bại', (x) => {
    reading(x);
    Object.assign(x.claim, { status: 'FAILED', failureCode: 'OCR_EXTRACTION_UNPARSEABLE', nextAttemptAt: null });
    Object.assign(x.ocr, { status: 'FAILED', failureReason: 'EXTRACTION_UNPARSEABLE' });
  }),
  e3NoRules: from('e3', 'hợp đồng thuộc sản phẩm chưa có bản quy tắc bồi thường', (x) => {
    unassessed(x, 'OCR_PENDING');
    Object.assign(x.claim, { status: 'FAILED', failureCode: 'PRODUCT_RULES_UNKNOWN', nextAttemptAt: null });
  }),
  e3Purged: from('e3', 'kết quả đọc ảnh đã bị dọn, Policy trả 410', (x) => {
    awaiting(x);
    x.ocr = { status: 410, code: 'OCR_RESULT_PURGED', title: 'Kết quả OCR đã bị dọn' };
  }),
  e3NewCodes: from('e3', 'AI Service bản mới trả mã trang chưa biết', (x) => {
    awaiting(x);
    const { report } = x.claim.assessment;
    report.fraud.signals = [{ code: 'NEW_SIGNAL', weight: 30, evidence: 'Bằng chứng của tín hiệu mới' }];
    report.adjustments = [{ code: 'NEW_CAP', clauseId: 'SK-9.9', detail: 'Trần mới: giảm 240.000' }];
  }),
};

export const all = { ...real, ...derived };

/** Một dòng của GET /v1/claims?status=AWAITING_REVIEW, rút gọn từ GET /v1/claims/{id} như ReviewQueueResponse của Policy. */
export function queueItem({ claimId, status, benefit, eventDate, submittedBy, createdAt, behaviorStatus, invoice, assessment }) {
  const { decision, claimedAmount, coveredAmount, approvedAmount, fraudScore, citedClauses, report } = assessment;
  return structuredClone({
    claimId, status, benefit, eventDate, submittedBy, createdAt, behaviorStatus,
    invoice: invoice && { check: invoice.check, duplicateOfClaimId: invoice.duplicateOfClaimId },
    assessment: {
      decision, claimedAmount, coveredAmount, approvedAmount, fraudScore, citedClauses,
      signals: (report.fraud?.signals ?? []).map((signal) => signal.code),
    },
  });
}
