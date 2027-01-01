/*
 * Diễn giải một hồ sơ bồi thường cho người đọc. Không đụng DOM, nên test chạy thẳng bằng Node.
 * Trang không tính lại luật bảo hiểm: mọi khoản dưới đây chỉ là hiệu của các số mà API đã trả về.
 */

/** Số sợi của dải tiền; mỗi sợi là 1/40 tổng hóa đơn. */
export const STRANDS = 40;

/** Điều chỉnh làm giảm phần được bảo hiểm (coverage.py của AI Service). */
const SCOPE = {
  LINE_EXCLUDED: 'Dòng ngoài phạm vi bảo hiểm',
  BED_CAP: 'Vượt mức tiền giường',
  SURGERY_CAP: 'Vượt mức phẫu thuật',
  OUTPATIENT_CAP: 'Vượt mức một lần khám',
  ANNUAL_LIMIT: 'Vượt hạn mức năm',
  TOTAL_CAP: 'Vượt tổng tiền in trên hóa đơn',
};
/** Điều chỉnh tính sau khi đã có phần được bảo hiểm. */
const SHARE = { COPAY: 'Khách tự trả', DEDUCTIBLE: 'Khấu trừ' };

const OUT_OF_SCOPE = 'Không thuộc phạm vi bảo hiểm';

/** "1200000.00" → 120000000n, đơn vị 1/100 đồng. Không phải số thập phân thường thì null: thà nói chưa có còn hơn đoán. */
export function cents(value) {
  const match = /^(\d+)(?:\.(\d{1,2}))?$/.exec(value ?? '');
  return match && BigInt(match[1]) * 100n + BigInt((match[2] ?? '').padEnd(2, '0'));
}

export function vnd(value) {
  if (value === null) return 'chưa tính được';
  const whole = String(value / 100n).replace(/\B(?=(\d{3})+$)/g, '.');
  const rest = value % 100n;
  return `${whole}${rest ? ',' + String(rest).padStart(2, '0') : ''}\u00a0₫`;
}

/** Gộp các điều chỉnh cùng giải thích một khoản, vì API không nói mỗi điều chỉnh chiếm bao nhiêu trong khoản đó. */
function explain(adjustments, names, fallback) {
  if (!adjustments.length) return { label: fallback, clause: null, detail: null };
  const join = (values, by) => [...new Set(values.filter(Boolean))].join(by) || null;
  return {
    label: join(adjustments.map((a) => names[a.code] ?? a.code), ', '),
    clause: join(adjustments.map((a) => a.clauseId), ', '),
    detail: join(adjustments.map((a) => a.detail), '. '),
  };
}

/** Vì sao AI đề xuất từ chối: loại trừ trước, rồi tới điều chỉnh đã đưa phần được bảo hiểm về 0. */
function rejection(report, scoped) {
  const excluded = (report?.reasons ?? []).find((reason) => reason.code.startsWith('EXCLUDED_'));
  if (excluded) return { label: OUT_OF_SCOPE, clause: excluded.clauseId, detail: excluded.detail };
  return explain(scoped, SCOPE, OUT_OF_SCOPE);
}

/** Phần tiền không được chi mà cũng không phải khoản trừ: nó dừng lại trước mốc Chốt tiền. */
function heldLabel(claim) {
  if (claim.decision) return null;
  if (claim.rejectionReason === 'REVIEWER_REJECTED') return 'Người duyệt từ chối';
  if (claim.invoice?.duplicateOfClaimId) return 'Hóa đơn đã được duyệt chi ở hồ sơ khác';
  if (claim.assessment.decision === 'SIU_REFERRAL') return 'Giữ lại vì nghi ngờ gian lận';
  return null;
}

/**
 * Tiền đi từ tổng hóa đơn tới người nhận.
 * Mốc: 1 đọc ảnh, 2 thẩm định, 3 chốt tiền. Luôn đúng: tổng các khoản + held + left = printed.
 *
 * @returns null khi API chưa cho biết tổng hóa đơn hoặc phần được bảo hiểm
 */
export function moneyPath(claim) {
  const { assessment, decision } = claim;
  const printed = cents(assessment?.claimedAmount?.amount);
  const covered = cents(assessment?.coveredAmount?.amount);
  if (printed === null || covered === null) return null;

  const { report } = assessment;
  const adjustments = report?.adjustments ?? [];
  const known = (names) => adjustments.filter((a) => a.code in names);
  const unknown = adjustments.filter((a) => !(a.code in SCOPE) && !(a.code in SHARE));
  const cuts = [];
  const cut = (node, amount, why) => { if (amount !== 0n) cuts.push({ node, amount, ...why }); };

  if (assessment.decision === 'REJECT') {
    cut(2, printed, rejection(report, known(SCOPE)));
    return { printed, cuts, held: 0n, heldLabel: null, left: 0n };
  }

  const mismatch = report?.fraud?.signals?.find((signal) => signal.code === 'SUM_MISMATCH');
  const scoped = known(SCOPE);
  if (mismatch && !scoped.length) {
    cut(1, printed - covered, { label: 'Phần không khớp các dòng', clause: null, detail: mismatch.evidence });
  } else {
    const why = explain(scoped.length ? scoped : unknown, SCOPE, OUT_OF_SCOPE);
    cut(2, printed - covered, mismatch ? { ...why, label: `Phần không khớp các dòng, ${why.label}` } : why);
  }

  const label = heldLabel(claim);
  const suspected = assessment.decision === 'SIU_REFERRAL';   // API ghi approved = 0 nghĩa là chưa chi, không phải đã trừ
  const offered = (suspected ? null : cents(assessment.approvedAmount?.amount)) ?? covered;
  // decision.proposedAmount là số người duyệt nhập khi duyệt tay, có thể cao hơn đề xuất của AI
  const chosen = cents(decision?.proposedAmount?.amount) ?? offered;
  const final = cents(decision?.approvedAmount?.amount) ?? chosen;
  const beforeReview = chosen > offered ? chosen : offered;

  cut(2, covered - beforeReview, explain([...known(SHARE), ...unknown], SHARE, 'Phần không được chi trả'));
  cut(3, beforeReview - chosen, { label: 'Người duyệt chốt thấp hơn', clause: null, detail: null });
  cut(3, chosen - final, { label: 'Vượt hạn mức còn lại', clause: null, detail: null });
  if (cuts.some((c) => c.amount < 0n)) return null;   // các số của API mâu thuẫn nhau: không vẽ một đường tiền sai

  return { printed, cuts, held: label ? final : 0n, heldLabel: label, left: label ? 0n : final };
}

/** Chia sợi theo tỷ lệ. Khoản nào khác 0 cũng có ít nhất một sợi, và còn tiền thì còn ít nhất một sợi đi tiếp. */
export function strands(path) {
  const parts = path.cuts.map(({ node, amount }) => {
    const rounded = Number((amount * BigInt(STRANDS) * 2n + path.printed) / (path.printed * 2n));
    return { node, count: Math.max(1, rounded) };
  });
  const moneyRemains = path.held + path.left > 0n;
  const total = () => parts.reduce((sum, part) => sum + part.count, 0);
  const largest = () => parts.reduce((a, b) => (b.count > a.count ? b : a));
  while (parts.length && total() > (moneyRemains ? STRANDS - 1 : STRANDS)) largest().count -= 1;
  while (parts.length && !moneyRemains && total() < STRANDS) largest().count += 1;
  return parts;
}

/* ---------- Mã thành lời ---------- */

const BENEFIT = { INPATIENT: 'nhập viện', OUTPATIENT: 'khám ngoại trú', MOTOR: 'tai nạn xe' };

/** Tín hiệu gian lận (SignalCode của AI Service). */
const SIGNAL = {
  DUP_INVOICE: 'Hóa đơn đã dùng ở hồ sơ khác',
  SUM_MISMATCH: 'Tổng tiền không khớp các dòng',
  PLATE_MISMATCH: 'Biển số khác hợp đồng',
  PROMPT_INJECTION: 'Hóa đơn có câu ra lệnh cho AI',
  EINVOICE_MISMATCH: 'Khác bản hóa đơn điện tử đã đăng ký',
  LOOKUP_FAIL: 'Không tra được hóa đơn điện tử',
  DATE_INCONSISTENT: 'Ngày tháng mâu thuẫn',
  IMAGE_NEAR_DUP: 'Ảnh gần giống ảnh của hồ sơ cũ',
  PHOTO_META_MISMATCH: 'Ngày chụp ảnh không khớp ngày khai',
  BEHAVIOR_ANOMALY: 'Tài khoản có dòng tiền bất thường',
  EARLY_CLAIM: 'Phát sinh sớm sau khi mua bảo hiểm',
  PRICE_INFLATION: 'Đơn giá cao bất thường',
  NEAR_LIMIT: 'Số tiền sát trần quyền lợi',
  NON_PARTNER_NO_SURVEY: 'Sửa ngoài mạng lưới, chưa giám định',
  LLM_NARRATIVE: 'AI thấy mô tả đáng ngờ',
};

/** Điểm bất thường khi kiểm hóa đơn (FindingCode của AI Service); câu có tham số thì nhận số đúng theo máy tính lại. */
const FINDING = {
  MISSING_REQUIRED_FIELD: () => 'Thiếu thông tin bắt buộc',
  INVALID_TAX_CODE_FORMAT: () => 'Mã số thuế người bán sai định dạng',
  INVALID_INVOICE_SYMBOL_FORMAT: () => 'Ký hiệu hóa đơn sai định dạng',
  LINE_ARITHMETIC_MISMATCH: (right) => (right ? `Số lượng nhân đơn giá ra ${right}` : 'Số lượng nhân đơn giá ra số khác'),
  LINE_SUM_MISMATCH: (right) => (right ? `Cộng các dòng chỉ ra ${right}` : 'Cộng các dòng ra số khác'),
  VAT_MISMATCH: () => 'Tiền thuế không khớp thuế suất',
  TOTAL_MISMATCH: (right) => (right ? `Cộng lại chỉ được ${right}` : 'Cộng lại ra số khác'),
  AMOUNT_WORDS_DIGITS_MISMATCH: () => 'Khác tổng tiền ghi bằng số',
  AMOUNT_WORDS_UNPARSEABLE: () => 'Không đọc được số tiền bằng chữ',
  DATE_INCONSISTENT: () => 'Ngày tháng trên hóa đơn mâu thuẫn',
  EINVOICE_NOT_FOUND: () => 'Không có trong hệ thống hóa đơn điện tử',
  EINVOICE_MISMATCH: (right) => (right ? `Hóa đơn điện tử ghi ${right}` : 'Khác hóa đơn điện tử'),
  EINVOICE_UNAVAILABLE: () => 'Chưa tra được hóa đơn điện tử',
};

const EXCLUSION = {
  EXCLUDED_ALCOHOL: 'tài xế có nồng độ cồn',
  EXCLUDED_NO_LICENCE: 'tài xế không có bằng lái hợp lệ',
};

/** Vì sao ngân hàng từ chối lệnh chi. */
const PAYOUT_FAILURE = {
  ACCOUNT_BLOCKED: 'tài khoản nhận bị khóa',
  ACCOUNT_NOT_FOUND: 'không tìm thấy tài khoản nhận',
  CURRENCY_MISMATCH: 'tài khoản nhận dùng loại tiền khác',
  INSTRUCTION_EXPIRED: 'lệnh tới nơi sau khi đã hết hạn',
};
/** Payment tự chốt: hết hạn mà ngân hàng chưa từng nhận lệnh. Ngân hàng không từ chối gì cả. */
const NOT_RECEIVED = 'BANK_NOT_RECEIVED';

const RETAKE = 'Hãy chụp lại rõ nét, đủ bốn góc hóa đơn, rồi nộp lại.';

/** Trong các lỗi OCR_* của Policy, chỉ mã này là do ảnh; các mã khác là dịch vụ đọc ảnh hỏng. */
const UNREADABLE = 'OCR_EXTRACTION_UNPARSEABLE';

/** Mức nghi ngờ mà từ đó không ai duyệt được (ApprovalChannel.requiresSiu của Policy). */
const SIU_FROM = 60;
/** Mức nghi ngờ mà từ đó phải có người duyệt. */
const REVIEW_FROM = 30;

export const signalName = (code) => SIGNAL[code] ?? code;

/* ---------- Ranh giới với API ---------- */

/** Câu trả lời của GET /v1/claims/{id}/ocr thành một trạng thái mà trang biết cách hiện. */
export function ocrView(status, body) {
  if (status === 410) return { state: body?.code === 'OCR_RESULT_PURGED' ? 'purged' : 'missing', job: null };
  if (status !== 200 || !body) return { state: 'unavailable', job: null };
  if (body.status === 'FAILED') return { state: 'failed', job: body };
  if (body.result?.extraction) return { state: 'ready', job: body };
  return { state: body.purgedAt ? 'purged' : 'waiting', job: body };
}

/** Bản sao để hiện ở phần kỹ thuật. AI Service đã bỏ số giấy tờ của người mua; đây là lớp chặn thứ hai. */
export function safeOcr(job) {
  if (!job) return null;
  const copy = structuredClone(job);
  if (copy.result?.extraction) delete copy.result.extraction.buyer_citizen_id;
  return copy;
}

/* ---------- Định dạng ---------- */

/** Số tiền không kèm ₫, dùng trong bảng và mốc. */
export const num = (value) => vnd(value).replace('\u00a0₫', '');
/** "2026-11-12" → "12/11/2026"; không đổi múi giờ vì đây là ngày nghiệp vụ. */
const day = (date) => (/^\d{4}-\d{2}-\d{2}$/.test(date ?? '') ? date.split('-').reverse().join('/') : null);
/** Ghép tên vào giữa câu. Mã chưa có tên tiếng Việt (VD NEW_CAP) thì giữ nguyên. */
const lowerFirst = (text) => (/^[A-Z0-9_]+$/.test(text) ? text : text[0].toLowerCase() + text.slice(1));
const sentences = (...parts) => parts.filter(Boolean).join(' ');
const withClause = (detail, clause) => [detail, clause && `Điều khoản ${clause}`].filter(Boolean).join('. ') || null;

function waited(since, now) {
  const minutes = Math.floor((now - Date.parse(since)) / 60_000);
  if (!(minutes >= 1)) return null;
  const hours = Math.floor(minutes / 60);
  return `đã ${hours ? `${hours} giờ ${minutes % 60}` : minutes} phút`;
}

/* ---------- Người duyệt làm được gì ---------- */

/**
 * Chép các điều kiện khóa của Policy để nút trên trang khớp với câu trả lời của máy chủ:
 * Assessment.checkReviewApproval (điểm, số tiền, điều khoản), kiểm trùng hóa đơn trong ClaimDecisionCore, và
 * ClaimSubmission.canBeDecidedBy (người duyệt khác người nộp, ADR-0022). Policy vẫn kiểm lại tất cả.
 */
export function reviewOf(claim, { canApprove, me }) {
  const review = { mode: 'none', suggested: null, cap: null, message: null, duplicateOf: null, blocker: null };
  if (claim.status !== 'AWAITING_REVIEW') return review;

  const { assessment } = claim;
  const claimed = cents(assessment?.claimedAmount?.amount);
  const covered = cents(assessment?.coveredAmount?.amount);
  const score = assessment?.fraudScore ?? null;
  review.duplicateOf = claim.invoice?.duplicateOfClaimId ?? null;

  if (score !== null && score >= SIU_FROM) {
    review.blocker = 'fraud';
    review.message = `Không thể duyệt vì mức nghi ngờ gian lận là ${score}. Từ ${SIU_FROM} điểm chỉ được từ chối.`;
  } else if (review.duplicateOf) {
    review.blocker = 'duplicate';
    review.message = 'Không thể duyệt vì hóa đơn này đã được duyệt chi ở hồ sơ khác. Mỗi hóa đơn chỉ được chi một lần.';
  } else if (score === null || !claimed || !covered || !assessment.citedClauses?.length) {
    review.blocker = 'incomplete';
    review.message = assessment?.report?.customerAction === 'REQUEST_RESUBMIT_IMAGE'
      ? `Chỉ được từ chối. ${RETAKE}`
      : 'Chỉ được từ chối, vì báo cáo thiếu số tiền, điểm hoặc điều khoản làm căn cứ.';
  } else {
    review.cap = covered < claimed ? covered : claimed;
    review.suggested = cents(assessment.approvedAmount?.amount);
  }

  if (me && me === claim.submittedBy) {
    review.mode = 'waiting';
    review.message = 'Bạn là người nộp hồ sơ này, nên phải có người khác duyệt hoặc từ chối.';
  } else if (!canApprove) {
    review.mode = 'waiting';
    review.message = 'Hồ sơ đang chờ người duyệt. Tài khoản của bạn không có quyền duyệt.';
  } else {
    review.mode = review.blocker ? 'rejectOnly' : 'approve';
  }
  return review;
}

/** Số tiền gõ trong ô duyệt. Để trống nghĩa là lấy đúng số AI đề xuất. Chỉ nhận số nguyên đồng. */
export function reviewAmount(text, review) {
  const typed = text.trim();
  if (!typed) {
    return review.suggested === null
      ? { amount: null, error: 'Nhập số tiền chi, vì AI không đề xuất số nào' }
      : { amount: review.suggested, error: null };
  }
  if (!/^\d+$|^\d{1,3}(\.\d{3})+$/.test(typed)) return { amount: null, error: 'Chỉ nhập chữ số, VD 960.000' };
  const amount = BigInt(typed.replaceAll('.', '')) * 100n;
  if (amount === 0n) return { amount: null, error: 'Số tiền phải lớn hơn 0' };
  if (amount > review.cap) return { amount: null, error: `Tối đa ${vnd(review.cap)}` };
  return { amount, error: null };
}

/* ---------- Đang ở đâu ---------- */

const headline = (text, note, tone, live = false) => ({ headline: text, note, tone, live });

const RETRIES = (claim) => (claim.attempts > 0
  ? `Có ${claim.attempts} lần dịch vụ không trả lời, hệ thống đã tự thử lại.` : null);

/**
 * Vì sao hồ sơ không được tự duyệt, theo thứ tự Assessment.route xét: [lý do, phần giải thích nối tiếp].
 * Danh sách chờ duyệt có sẵn mã tín hiệu, còn trang hồ sơ có cả báo cáo AI.
 */
function whyParts({ assessment, behaviorStatus, invoice }) {
  const signals = assessment.signals ?? (assessment.report?.fraud?.signals ?? []).map((signal) => signal.code);
  if (signals.includes('PROMPT_INJECTION')) return ['Hóa đơn có câu ra lệnh cho AI', ', nên phải có người xem trước khi chi.'];
  if (assessment.fraudScore >= REVIEW_FROM) {
    return [`Mức nghi ngờ gian lận là ${assessment.fraudScore}`, ` trên 100. Từ ${REVIEW_FROM} điểm phải có người duyệt.`];
  }
  if (behaviorStatus === 'UNAVAILABLE') return ['Không lấy được dữ liệu tài khoản từ ngân hàng', ', nên phải có người duyệt.'];
  if (invoice?.check !== 'VERIFIED') return ['Chưa xác nhận được với hệ thống hóa đơn điện tử', ', nên phải có người duyệt.'];
  return ['Hồ sơ này cần người duyệt', ' trước khi chi.'];
}

export const reviewCause = (claim) => whyParts(claim)[0];
const whyReview = (claim) => whyParts(claim).join('');

/** Lý do nguyên văn của AI Service khi không tính được số tiền. */
const reasonsOf = (claim) => (claim.assessment?.report?.reasons ?? []).map((r) => withClause(r.detail, r.clauseId)).filter(Boolean);

function awaitingHeadline(claim, review) {
  const mine = review.mode !== 'waiting';
  const live = true;
  if (review.blocker === 'fraud') {
    return headline('Hồ sơ này không duyệt được',
      `Mức nghi ngờ gian lận là ${claim.assessment.fraudScore} trên 100. Từ ${SIU_FROM} điểm, hệ thống khóa nút duyệt với mọi tài khoản.`, 'stop', live);
  }
  if (review.blocker === 'duplicate') {
    return headline('Hóa đơn này đã được duyệt chi ở hồ sơ khác', `Hồ sơ được duyệt chi là ${review.duplicateOf}. Mỗi hóa đơn chỉ được chi một lần.`, 'stop', live);
  }
  if (review.blocker) {
    return headline('Chưa đủ căn cứ để chi', reasonsOf(claim)[0] ?? 'Báo cáo thẩm định thiếu số tiền, điểm hoặc điều khoản.', 'stop', live);
  }
  if (review.suggested === null) {
    return headline(`Cần ${mine ? 'bạn' : 'người duyệt'} xác định số tiền, tối đa ${vnd(review.cap)}`,
      sentences(whyReview(claim), 'AI chưa đề xuất số tiền nào.'), 'wait', live);
  }
  return headline(`Đề xuất chi ${vnd(review.suggested)}, chờ ${mine ? 'bạn quyết định' : 'người duyệt'}`, whyReview(claim), 'wait', live);
}

function approvedHeadline(claim, payout) {
  const approved = cents(claim.decision?.approvedAmount?.amount);
  const proposed = cents(claim.decision?.proposedAmount?.amount);
  const amount = vnd(approved);
  const auto = claim.reviewedBy === 'system:auto';
  let by = auto ? 'Hệ thống tự duyệt vì mức nghi ngờ thấp và hóa đơn đã được xác nhận.' : 'Người duyệt đã chốt số tiền này.';
  if (approved !== null && proposed > approved) {
    by = `${auto ? 'Hệ thống tự duyệt' : 'Người duyệt chốt'} ${vnd(proposed)} nhưng hạn mức còn lại chỉ đủ ${amount}.`;
  }
  if (payout?.error) {
    return headline(`Đã duyệt ${amount}`, `${by} Chưa hỏi được lệnh chi, trang sẽ tự hỏi lại.`, 'work', true);
  }
  switch (payout?.status) {
    case 'SUCCEEDED':
      return headline(`Đã chi ${amount} vào tài khoản khách`, by, 'paid');
    case 'UNKNOWN':
      return headline(`Đang hỏi lại ngân hàng về khoản ${amount}`,
        'Ngân hàng chưa xác nhận tiền đã đi hay chưa. Hệ thống không tự chi lại, để tránh chi hai lần.', 'wait', true);
    case 'FAILED':
      return headline(`Đã duyệt nhưng chưa chi được ${amount}`,
        `${payout.failureCode === NOT_RECEIVED ? 'Lệnh chi không tới được ngân hàng trước khi hết hạn'
          : `Ngân hàng từ chối: ${PAYOUT_FAILURE[payout.failureCode] ?? payout.failureCode ?? 'không nêu lý do'}`}. Khách chưa nhận được khoản này.`, 'stop');
    default:
      return headline(`Đã duyệt ${amount}, đang chuyển tiền`, by, 'work', true);
  }
}

function rejectedHeadline(claim) {
  if (claim.rejectionReason === 'REVIEWER_REJECTED') {
    return headline('Người duyệt đã từ chối hồ sơ này', 'Không có khoản tiền nào được chi.', 'stop');
  }
  if (claim.rejectionReason === 'LIMIT_EXHAUSTED') {
    return headline('Không chi được vì đã hết hạn mức năm', 'Các hồ sơ được chi trước đó đã dùng hết hạn mức của hợp đồng.', 'stop');
  }
  const excluded = exclusionOf(claim);
  return headline(excluded ? `Từ chối vì ${excluded.name}` : 'Không được chi theo điều khoản hợp đồng',
    excluded ? `${withClause(excluded.detail, excluded.clauseId)}.` : 'Hệ thống tự từ chối, không cần người duyệt.', 'stop');
}

function exclusionOf(claim) {
  const reason = (claim.assessment?.report?.reasons ?? []).find((r) => r.code in EXCLUSION);
  return reason && { ...reason, name: EXCLUSION[reason.code] };
}

/** Người đọc cần biết lỗi có phải do ảnh của mình không, và nộp lại có ích gì không. */
function failureNote({ failureCode }) {
  if (failureCode === UNREADABLE) return `AI không đọc được ảnh. ${RETAKE}`;
  if (failureCode === 'PRODUCT_RULES_UNKNOWN') {
    return 'Sản phẩm của hợp đồng này chưa có bản quy tắc bồi thường, nên nộp lại cũng không xét được. Cần quản trị viên bổ sung quy tắc.';
  }
  return failureCode?.startsWith('OCR_') ? 'Dịch vụ đọc ảnh gặp lỗi, không phải do ảnh của bạn. Hãy nộp lại hồ sơ.'
    : 'Một dịch vụ phía sau không trả lời sau nhiều lần thử. Hãy nộp lại hồ sơ.';
}

function headlineOf(claim, ocr, payout, review) {
  switch (claim.status) {
    case 'AWAITING_REVIEW': return awaitingHeadline(claim, review);
    case 'APPROVED': return approvedHeadline(claim, payout);
    case 'REJECTED': return rejectedHeadline(claim);
    case 'FAILED':
      return headline('Không xử lý được hồ sơ này', failureNote(claim), 'stop');
    default:
      return reading(claim, ocr)
        ? headline('AI đang đọc ảnh hóa đơn', sentences('Máy không có GPU thường cần khoảng 10 phút cho một ảnh. Bạn có thể rời trang, hồ sơ vẫn chạy tiếp.', RETRIES(claim)), 'work', true)
        : headline('AI đang đối chiếu với điều khoản hợp đồng', sentences('Đã đọc xong hóa đơn. Bước này thường mất dưới 2 phút.', RETRIES(claim)), 'work', true);
  }
}

const failedReading = (claim) => (claim.failureCode ?? '').startsWith('OCR_');
/** Policy chỉ đổi trạng thái khi thẩm định xong, nên OCR_PENDING mà AI đã có kết quả nghĩa là đang thẩm định. */
const reading = (claim, ocr) => claim.status === 'OCR_PENDING' && ocr.state !== 'ready';

/* ---------- Năm mốc ---------- */

const step = (name, value, detail, state) => ({ name, value, detail: detail ?? null, state });
const sum = (cuts) => cuts.reduce((total, cut) => total + cut.amount, 0n);
const loss = (cuts) => `−${num(sum(cuts))}`;

/** Tổng tiền trên hóa đơn: ưu tiên số trong báo cáo, chưa có thì lấy số AI vừa đọc. */
const printedOf = (claim, ocr) => cents(claim.assessment?.claimedAmount?.amount) ?? cents(ocr.job?.result?.extraction?.total_amount);

function stepsOf({ claim, ocr, payout, review, path, now }) {
  const isReading = reading(claim, ocr);
  const printed = printedOf(claim, ocr);
  const cutsAt = (node) => (path?.cuts ?? []).filter((cut) => cut.node === node);
  return [
    printed !== null ? step('Hóa đơn', num(printed), null, 'done')
      : claim.assessment ? step('Hóa đơn', 'chưa đọc được', null, 'stop') : step('Hóa đơn', 'Đã nhận ảnh', null, 'done'),
    readingStep(claim, ocr, isReading, cutsAt(1), now),
    assessingStep(claim, isReading, cutsAt(2)),
    decidingStep(claim, review, cutsAt(3)),
    receivingStep(claim, payout),
  ];
}

/** AI Service chỉ báo tổng sai khi đọc được dòng "cộng tiền hàng", nên không có phát hiện nào chưa có nghĩa là khớp. */
function totalCheck({ line_items: lines, vat_amount: vat, total_amount: total }) {
  const untaxed = lines.every((line) => ['KCT', '0'].includes(line.vat_rate));
  const amounts = [...lines.map((line) => cents(line.amount)), cents(vat) ?? (untaxed ? 0n : null)];
  const printed = cents(total);
  if (printed === null || amounts.includes(null)) return 'chưa kiểm được tổng';
  return amounts.reduce((a, b) => a + b, 0n) === printed ? 'cộng khớp tổng tiền' : 'không khớp tổng tiền';
}

function readingStep(claim, ocr, isReading, cuts, now) {
  const name = 'Đọc ảnh';
  if (claim.status === 'FAILED' && failedReading(claim)) return step(name, 'Không đọc được', null, 'stop');
  if (isReading) return step(name, 'Đang đọc', waited(claim.createdAt, now), 'now');
  if (cuts.length) return step(name, loss(cuts), 'không khớp các dòng', 'done');
  // Hỏng khi chưa có kết quả đọc thì không biết ảnh đã đọc xong hay chưa
  if (ocr.state !== 'ready') return claim.status === 'FAILED' ? step(name, 'Chưa rõ', null, 'done') : step(name, 'Đã đọc', null, 'done');
  const { extraction, findings } = ocr.job.result;
  const lines = extraction.line_items?.length ?? 0;
  if (!lines) return step(name, 'Không rõ', 'không đọc chắc được số tiền', 'stop');
  const wrong = (findings ?? []).length;
  return step(name, `${lines} dòng`, wrong ? `${wrong} chỗ cần xem lại` : totalCheck(extraction), 'done');
}

function assessingStep(claim, isReading, cuts) {
  const name = 'Thẩm định';
  const { assessment } = claim;
  if (!assessment) {
    if (claim.status === 'FAILED') return failedReading(claim) ? step(name, 'chưa tới', null, 'next') : step(name, 'Không xét được', null, 'stop');
    return isReading ? step(name, 'chưa tới', null, 'next') : step(name, 'Đang xét', null, 'now');
  }
  if (assessment.decision === 'REJECT' && cuts.length) {
    return step(name, loss(cuts), exclusionOf(claim)?.name ?? lowerFirst(cuts[0].label), 'stop');
  }
  const { fraudScore } = assessment;
  if (fraudScore !== null && fraudScore >= SIU_FROM) return step(name, `${fraudScore} điểm`, 'nghi ngờ gian lận', 'stop');
  if (cuts.length) return step(name, loss(cuts), cuts.map((cut) => lowerFirst(cut.label)).join(', '), 'done');
  if (cents(assessment.coveredAmount?.amount) === null) return step(name, 'chưa tính được', null, 'stop');
  return fraudScore >= REVIEW_FROM ? step(name, `${fraudScore} điểm`, 'nghi ngờ gian lận', 'done') : step(name, 'Không trừ', null, 'done');
}

function decidingStep(claim, review, cuts) {
  const name = 'Chốt tiền';
  if (claim.status === 'AWAITING_REVIEW') {
    if (review.blocker) return step(name, 'Đã khóa', 'chỉ được từ chối', 'stop');
    return step(name, review.mode === 'waiting' ? 'Chờ người duyệt' : 'Chờ bạn', null, 'now');
  }
  if (claim.status === 'REJECTED') {
    const why = { REVIEWER_REJECTED: 'người duyệt từ chối', LIMIT_EXHAUSTED: 'đã hết hạn mức năm' };
    return step(name, 'Không chi', why[claim.rejectionReason] ?? 'theo điều khoản', 'stop');
  }
  if (claim.status !== 'APPROVED') return step(name, 'chưa tới', null, 'next');

  const final = cents(claim.decision?.approvedAmount?.amount);
  const chosen = cents(claim.decision?.proposedAmount?.amount) ?? final;
  const offered = cents(claim.assessment?.approvedAmount?.amount);
  let how;
  if (final !== null && final < chosen) how = 'hạn mức chỉ còn chừng đó';
  else if (claim.reviewedBy === 'system:auto') how = 'hệ thống tự duyệt';
  else if (offered === null) how = 'người duyệt xác định';
  else if (final === offered) how = 'đúng số AI đề xuất';
  else how = `${final < offered ? 'thấp' : 'cao'} hơn đề xuất ${num(final < offered ? offered - final : final - offered)}`;
  return step(name, num(final), how, 'done');
}

function receivingStep(claim, payout) {
  const name = 'Khách nhận';
  if (claim.status === 'REJECTED') return step(name, '0', null, 'next');
  if (claim.status !== 'APPROVED') return step(name, 'chưa có', null, 'next');
  if (payout?.error) return step(name, 'Chưa hỏi được', null, 'now');
  switch (payout?.status) {
    case undefined: case 'PENDING': case 'PROCESSING': return step(name, 'Đang chuyển', null, 'now');
    case 'SUCCEEDED': return step(name, `+${num(cents(payout.amount?.amount))}`, null, 'done');
    case 'UNKNOWN': return step(name, 'Chưa rõ', 'đang hỏi ngân hàng', 'now');
    case 'FAILED': return step(name, 'Chưa chi được', payout.failureCode === NOT_RECEIVED ? 'lệnh không tới ngân hàng'
      : PAYOUT_FAILURE[payout.failureCode] ?? payout.failureCode, 'stop');
    default: return step(name, payout.status, null, 'now');
  }
}

/* ---------- Dải tiền ---------- */

/**
 * reach: đầu dải đang ở đâu. Phần nguyên là mốc (0 tới 4), phần lẻ là đoạn đường tới mốc kế tiếp.
 * active: có đang chạy không. Chờ người thì đứng yên, để chuyển động luôn có nghĩa là hệ thống đang làm việc.
 */
function ribbonOf({ claim, ocr, payout, review, path }) {
  const printed = path?.printed ?? printedOf(claim, ocr);
  const place = (reach, active, gate) => ({ reach, active, gate });
  let at;
  if (claim.status === 'AWAITING_REVIEW') at = place(3, false, review.blocker ? 'closed' : 'wait');
  else if (claim.status === 'REJECTED') {
    at = path && claim.assessment.decision === 'REJECT' ? place(2.6, false, 'none')
      : place(claim.rejectionReason === 'LIMIT_EXHAUSTED' ? 3.8 : 3, false, 'closed');
  } else if (claim.status === 'APPROVED') {
    if (payout?.status === 'SUCCEEDED') at = place(4, false, 'open');
    else at = place(3.5, payout?.status !== 'FAILED' && !payout?.error, 'open');
  } else if (claim.status === 'FAILED') at = place(failedReading(claim) ? 1 : 2, false, 'none');
  else at = reading(claim, ocr) ? place(1.55, true, 'none') : place(2.6, true, 'none');

  return {
    seed: claim.claimId,
    ...at,
    cuts: path ? strands(path) : [],
    strandValue: printed ? perStrand(printed)
      : claim.assessment ? 'Chưa biết số tiền nên các sợi chưa ứng với khoản nào.'
        : 'AI đọc xong thì mới biết số tiền. Khi đó mỗi sợi ứng với một phần bằng nhau của hóa đơn.',
  };
}

function perStrand(printed) {
  const exact = printed % BigInt(STRANDS * 100) === 0n;
  const share = (printed / BigInt(STRANDS * 100)) * 100n;
  return `Mỗi sợi ứng với ${exact ? '' : 'khoảng '}${vnd(share)} trên hóa đơn.`;
}

/* ---------- Hóa đơn ---------- */

const NO_READING = {
  waiting: 'Đang lấy nội dung AI đọc được từ ảnh.',
  failed: 'AI không đọc được ảnh này.',
  purged: 'Nội dung đọc từ ảnh đã xóa theo thời hạn lưu. Báo cáo thẩm định vẫn còn.',
  missing: 'Không còn tìm thấy nội dung đọc từ ảnh. Báo cáo thẩm định vẫn còn.',
  unavailable: 'AI Service chưa trả lời, trang sẽ tự hỏi lại. Báo cáo thẩm định vẫn còn.',
};

function checkOf(claim, verification) {
  if (!claim.invoice?.check && !verification?.status) return null;
  if (claim.invoice?.check === 'VERIFIED' || (!claim.invoice?.check && verification.status === 'VERIFIED')) {
    return 'Đã tra cứu hóa đơn điện tử, thông tin khớp.';
  }
  if (verification?.status === 'MISMATCH') return 'Tra cứu hóa đơn điện tử ra số liệu khác. Hãy đối chiếu với ảnh gốc.';
  if (claim.invoice?.check === 'MISSING') return 'Không đọc được số và ký hiệu hóa đơn, nên hệ thống không kiểm được trùng.';
  return 'Chưa xác nhận được với hệ thống hóa đơn điện tử. Hãy đối chiếu với ảnh gốc.';
}

function invoiceOf(claim, ocr) {
  const total = cents(claim.assessment?.claimedAmount?.amount);
  if (ocr.state !== 'ready') {
    if (!claim.assessment) return null;
    return {
      seller: null, ids: null, lines: [], tax: null, words: null, wordsFlag: null, fine: null, flags: [],
      total: { amount: num(total), flag: null }, check: checkOf(claim), message: NO_READING[ocr.state],
    };
  }
  const { extraction, findings = [], verification } = ocr.job.result;
  const { report } = claim.assessment ?? {};
  const signals = report?.fraud?.signals ?? [];
  const said = (finding) => (FINDING[finding.code] ?? (() => finding.code))(cents(finding.expected) === null ? null : num(cents(finding.expected)));
  const at = (field) => findings.find((finding) => finding.field === field);
  // Bằng chứng của AI Service ghi "dòng 3": chỉ dùng để biết tô dòng nào, không lấy số tiền từ câu chữ
  const pricey = new Set(signals.filter((s) => s.code === 'PRICE_INFLATION')
    .flatMap((s) => [...s.evidence.matchAll(/dòng (\d+)/g)].map((m) => Number(m[1]) - 1)));
  const lineFlag = (index) => {
    const excluded = report?.lines?.find((line) => line.index === index)?.exclusionClauseId;
    if (excluded) return `Ngoài phạm vi bảo hiểm, điều khoản ${excluded}`;
    const finding = at(`line_items[${index}].amount`);
    if (finding) return said(finding);
    return pricey.has(index) ? SIGNAL.PRICE_INFLATION : null;
  };
  const shown = /^(line_items\[\d+\]\.amount|total_amount|amount_in_words)$/;
  const date = day(extraction.issue_date);
  return {
    seller: extraction.seller_name || null,
    ids: [extraction.invoice_no && `số ${extraction.invoice_no}`, extraction.invoice_symbol && `ký hiệu ${extraction.invoice_symbol}`, date && `ngày ${date}`]
      .filter(Boolean).join(', ').replace(/^./, (c) => c.toUpperCase()) || null,
    lines: (extraction.line_items ?? []).map((line, index) => ({
      name: line.description || 'Không đọc được tên', amount: num(cents(line.amount)), flag: lineFlag(index),
    })),
    // Thiếu dòng này thì hóa đơn có thuế trông như cộng sai: các dòng hàng là tiền trước thuế
    tax: cents(extraction.vat_amount) ? num(cents(extraction.vat_amount)) : null,
    total: { amount: num(cents(extraction.total_amount)), flag: at('total_amount') ? said(at('total_amount')) : null },
    words: extraction.amount_in_words || null,
    wordsFlag: at('amount_in_words') ? said(at('amount_in_words')) : null,
    fine: extraction.free_text_notes
      ? { text: extraction.free_text_notes, suspicious: signals.some((s) => s.code === 'PROMPT_INJECTION') } : null,
    flags: [...new Set(findings.filter((finding) => !shown.test(finding.field)).map(said))],
    check: checkOf(claim, verification),
    message: null,
  };
}

/* ---------- Lý do ---------- */

function sumsOf(claim, path, review) {
  const { assessment } = claim;
  if (!assessment) return null;
  const row = (name, note, amount, kind) => ({ name, note, amount, kind });
  if (!path) {
    const claimed = cents(assessment.claimedAmount?.amount);
    return {
      title: 'Vì sao chưa có số tiền',
      rows: claimed === null ? [] : [row('Tổng tiền hóa đơn', null, num(claimed), 'total')],
      reasons: reasonsOf(claim),
    };
  }
  const rows = [row('Tổng tiền hóa đơn', null, num(path.printed), 'total')];
  for (const cut of path.cuts) rows.push(row(cut.label, withClause(cut.detail, cut.clause), `−${num(cut.amount)}`, 'minus'));
  if (path.held) rows.push(row(path.heldLabel, null, `−${num(path.held)}`, 'held'));

  const suspected = assessment.decision === 'SIU_REFERRAL' && claim.status === 'AWAITING_REVIEW';
  let result = 'Được chi';
  if (claim.status === 'APPROVED') result = 'Đã duyệt chi';
  else if (suspected) result = 'Đề xuất chi';
  else if (review.blocker && path.left) result = 'AI tính ra';   // chỉ được từ chối, nên không nói là được chi
  else if (review.mode !== 'none' && !review.blocker) result = review.suggested === null ? 'Phần được bảo hiểm' : 'AI đề xuất chi';
  rows.push(row(result, null, num(path.left), 'result'));

  const ceiling = review.mode !== 'none' && !review.blocker && review.suggested === null;
  let title = `Vì sao ${ceiling ? 'tối đa' : 'là'} ${vnd(path.left)}`;
  if (suspected) title = 'Vì sao không đề xuất chi';
  else if (path.left === 0n) title = 'Vì sao không được chi';
  return { title, rows, reasons: [] };
}

function fraudOf(claim) {
  const fraud = claim.assessment?.report?.fraud;
  if (!fraud || typeof claim.assessment.fraudScore !== 'number') return null;
  return {
    score: claim.assessment.fraudScore,
    signals: (fraud.signals ?? []).map(({ code, weight, evidence }) => ({ name: signalName(code), points: `+${weight}`, evidence: evidence ?? '' })),
  };
}

function bankOf(claim) {
  if (claim.behaviorStatus === 'UNAVAILABLE') {
    return 'Không lấy được dữ liệu tài khoản từ ngân hàng. Mức nghi ngờ chưa tính phần này.';
  }
  if (claim.behaviorStatus !== 'PROVIDED') return null;
  return (claim.assessment?.report?.fraud?.signals ?? []).some((signal) => signal.code === 'BEHAVIOR_ANOMALY')
    ? 'Dữ liệu tài khoản từ ngân hàng có dấu hiệu bất thường, đã cộng vào điểm ở trên.'
    : 'Dữ liệu tài khoản từ ngân hàng không có dấu hiệu bất thường.';
}

/* ---------- Cột quyết định khi không có nút ---------- */

/** Giờ Việt Nam, bất kể máy người xem đặt múi giờ nào: khớp với sao kê và log nghiệp vụ. */
function moment(iso) {
  if (!iso) return null;
  const parts = Object.fromEntries(new Intl.DateTimeFormat('en-GB', {
    timeZone: 'Asia/Ho_Chi_Minh', dateStyle: 'short', timeStyle: 'medium',
  }).formatToParts(new Date(iso)).map(({ type, value }) => [type, value]));
  return `${parts.hour}:${parts.minute}:${parts.second} ngày ${parts.day}/${parts.month}/${parts.year}`;
}

function verdictOf(claim, payout, review) {
  const verdict = (title, { amount = null, text = null, facts = [] }) => ({ title, amount, text, facts: facts.filter(([, value]) => value) });
  if (review.mode === 'waiting') return verdict('Đang chờ người duyệt', { text: review.message });
  if (review.mode !== 'none') return null;
  switch (claim.status) {
    case 'APPROVED':
      return verdict(payout?.status === 'SUCCEEDED' ? 'Đã chi cho khách' : 'Số tiền đã duyệt', {
        amount: vnd(cents(claim.decision?.approvedAmount?.amount)),
        facts: [
          ['Người chốt', claim.reviewedBy === 'system:auto' ? 'Hệ thống tự duyệt' : 'Người duyệt'],
          ['Chốt lúc', moment(claim.decidedAt)],
          ['Tiền vào tài khoản lúc', payout?.status === 'SUCCEEDED' && moment(payout.completedAt)],
          ['Mã giao dịch ngân hàng', payout?.bankReference],
          ['Mã lỗi lệnh chi', payout?.failureCode],
        ],
      });
    case 'REJECTED':
      return verdict('Không chi khoản nào', { text: 'Hồ sơ đã đóng.', facts: [['Từ chối lúc', moment(claim.decidedAt)]] });
    case 'FAILED':
      return verdict('Chưa có quyết định', { text: 'Hồ sơ dừng trước khi thẩm định xong, nên không có khoản tiền nào được chi.', facts: [['Mã lỗi', claim.failureCode]] });
    default:
      return verdict('Quyết định', { text: 'Chưa cần bạn làm gì. Khi hồ sơ cần người duyệt, phần này sẽ mở.' });
  }
}

/** Nhãn ngắn cho danh sách hồ sơ gần đây. */
export function claimStatus(claim) {
  const label = (text, tone) => ({ text, tone });
  switch (claim.status) {
    case 'OCR_PENDING': case 'ASSESSING': return label('AI đang xử lý', 'work');
    case 'AWAITING_REVIEW': return label('Chờ người duyệt', 'wait');
    case 'APPROVED': return label(`Đã duyệt ${vnd(cents(claim.decision?.approvedAmount?.amount))}`, 'paid');
    case 'REJECTED': return label('Đã từ chối', 'stop');
    case 'FAILED': return label('Lỗi xử lý', 'stop');
    default: return label(claim.status, 'work');
  }
}

/* ---------- Chi tiết kỹ thuật ---------- */

function technicalOf(claim, ocr, payout) {
  const { assessment } = claim;
  const { report } = assessment ?? {};
  const extractor = ocr.job?.extractor;
  return [
    ['Mã hợp đồng', claim.policyId],
    ['Trạng thái hồ sơ', claim.status],
    ['Mã lỗi', claim.failureCode],
    ['Người nộp', claim.submittedBy],
    ['Người duyệt', claim.reviewedBy],
    ['Đề xuất của AI', assessment?.decision],
    ['Điều khoản trích dẫn', assessment?.citedClauses?.join(', ')],
    ['Mã báo cáo thẩm định', assessment?.assessmentId],
    ['Bản quy tắc sản phẩm', report?.productVersion],
    ['Model đọc ảnh', extractor && `${extractor.provider}/${extractor.model}, prompt ${extractor.promptVersion}`],
    ['Model thẩm định', report?.audit?.model && `${report.audit.model}, prompt ${report.audit.promptVersion}`],
    ['Kết quả gọi LLM', report?.audit?.status],
    ['Nhận xét của LLM', report?.audit?.narrativeReason],
    ['Mã lệnh chi', payout?.id],
    ['Trạng thái lệnh chi', payout?.status],
    ['Mã lỗi lệnh chi', payout?.failureCode],
    ['Mã giao dịch ngân hàng', payout?.bankReference],
  ].filter(([, value]) => value);
}

/* ---------- Cả trang ---------- */

/** "khám ngoại trú ngày 12/11/2026" */
export const occasion = ({ benefit, eventDate }) => `${BENEFIT[benefit] ?? benefit} ngày ${day(eventDate) ?? 'chưa rõ'}`;

function subjectOf(claim, ocr) {
  const what = occasion(claim);
  const seller = ocr.job?.result?.extraction?.seller_name;
  if (!seller) return what;
  return claim.benefit === 'MOTOR' ? `${what}, sửa tại ${seller}` : `${what} tại ${seller}`;
}

/**
 * Mọi thứ trang cần để hiện một hồ sơ.
 *
 * @param ocr        kết quả của ocrView
 * @param payout     null khi chưa có lệnh chi, { error } khi Payment không trả lời
 * @param canApprove phiên có scope claims:approve
 * @param me         claim sub của người đang xem, null khi không biết
 * @param now        mili giây, để ghi đã chờ bao lâu
 */
export function claimView({ claim, ocr, payout = null, canApprove, me = null, now = Date.parse(claim.createdAt) }) {
  const review = reviewOf(claim, { canApprove, me });
  const path = claim.assessment ? moneyPath(claim) : null;
  const all = { claim, ocr, payout, review, path, now };
  return {
    id: claim.claimId,
    subject: subjectOf(claim, ocr),
    ...headlineOf(claim, ocr, payout, review),
    steps: stepsOf(all),
    ribbon: ribbonOf(all),
    invoice: invoiceOf(claim, ocr),
    sums: sumsOf(claim, path, review),
    fraud: fraudOf(claim),
    bank: bankOf(claim),
    review,
    verdict: verdictOf(claim, payout, review),
    decidedBy: claim.reviewedBy ?? null,
    pending: claim.status === 'FAILED' ? {
      invoice: 'Không có nội dung đọc được từ ảnh.',
      sums: 'Hồ sơ dừng trước khi thẩm định xong, nên không có số tiền và mức nghi ngờ gian lận.',
    } : {
      invoice: 'Nội dung hiện ra khi AI đọc xong.',
      sums: 'Khi thẩm định xong, số tiền được chi và mức nghi ngờ gian lận hiện ở đây.',
    },
    technical: technicalOf(claim, ocr, payout),
  };
}
