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
  if (claim.invoice?.duplicateOfClaimId) return 'Hóa đơn đã được chi ở hồ sơ khác';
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
