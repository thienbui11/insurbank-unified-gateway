/*
 * Câu chữ của hàng chờ duyệt. Không đụng DOM, nên test chạy thẳng bằng Node.
 * Luật "duyệt được hay chỉ được từ chối" lấy từ claim-view.js: hai bản luật riêng thì sớm muộn danh sách nói một đằng,
 * trang hồ sơ nói một nẻo.
 */
import { cents, num, occasion, reviewCause, reviewOf, vnd } from './claim-view.js';

export const CLAIM_ID = /^CLM-\d{4}-[0-9A-F]{12}$/;

/**
 * Màn hình mở theo phần sau dấu # của địa chỉ. Không có gì (vừa đăng nhập) thì ai vào việc nấy: người duyệt thấy hàng
 * chờ, người nộp thấy trang nộp.
 */
export function screenOf(target, canApprove) {
  const id = target.toUpperCase();
  if (CLAIM_ID.test(id)) return { screen: 'claim', id, notice: null };
  if (canApprove && (target === '' || target === 'duyet')) return { screen: 'queue', id: null, notice: null };
  let notice = null;
  if (target === 'duyet') notice = 'Tài khoản của bạn không có quyền duyệt hồ sơ.';
  else if (target && target !== 'nop') notice = 'Mã hồ sơ có dạng CLM-2026-0123456789AB';
  return { screen: 'submit', id: null, notice };
}

/** "2 giờ 14 phút trước". Đồng hồ máy người xem chạy chậm hơn máy chủ thì coi như vừa xong. */
export function ago(iso, now) {
  const minutes = Math.floor((now - Date.parse(iso)) / 60_000);
  if (!(minutes >= 1)) return 'vừa xong';
  const hours = Math.floor(minutes / 60);
  if (hours >= 24) return `${Math.floor(hours / 24)} ngày trước`;
  return `${[hours && `${hours} giờ`, minutes % 60 && `${minutes % 60} phút`].filter(Boolean).join(' ')} trước`;
}

const upperFirst = (text) => text[0].toUpperCase() + text.slice(1);

/** Tiền, ghi chú dưới tiền, lý do và màu của một dòng. */
function offer(item, me) {
  const { assessment } = item;
  if (!assessment) {
    return { amount: 'Chưa có số', amountNote: null, reason: 'Không đọc được báo cáo thẩm định, cần báo bộ phận kỹ thuật', tone: 'stop' };
  }
  const review = reviewOf(item, { canApprove: true, me });
  const claimed = cents(assessment.claimedAmount?.amount);
  const amountNote = claimed === null ? null : `hóa đơn ${num(claimed)}`;
  if (review.blocker) {
    const reason = {
      fraud: `Mức nghi ngờ gian lận là ${assessment.fraudScore}`,
      duplicate: `Hóa đơn đã được duyệt chi ở hồ sơ ${review.duplicateOf}`,
      incomplete: 'Chưa đủ căn cứ để chi',
    }[review.blocker];
    return { amount: 'Chỉ được từ chối', amountNote, reason, tone: 'stop' };
  }
  const reason = reviewCause(item);
  return review.suggested === null
    ? { amount: 'Cần nhập số tiền', amountNote: `tối đa ${num(review.cap)}`, reason, tone: 'wait' }
    : { amount: vnd(review.suggested), amountNote, reason, tone: 'wait' };
}

function rowOf(item, me) {
  const score = item.assessment?.fraudScore ?? null;
  return {
    id: item.claimId,
    ...offer(item, me),
    detail: upperFirst(occasion(item)) + (score === null ? '' : `, điểm nghi ngờ ${score}`),
    createdAt: item.createdAt,
  };
}

/**
 * Mọi thứ màn "Chờ duyệt" cần để hiện.
 *
 * @param queue câu trả lời của GET /v1/claims?status=AWAITING_REVIEW, hồ sơ của người khác đứng trước, nộp sớm nhất trước
 * @param me    claim sub của người đang xem
 * @param now   mili giây; chỉ note đổi theo nó
 */
export function queueView({ queue, me, now }) {
  const { total, decidable, items } = queue;
  const rowsWhere = (mine) => items.filter((item) => (item.submittedBy === me) === mine).map((item) => rowOf(item, me));
  const rows = rowsWhere(false);
  const oldest = rows.length ? ago(rows[0].createdAt, now) : null;
  return {
    headline: decidable ? `${decidable} hồ sơ chờ bạn duyệt` : 'Không có hồ sơ nào chờ bạn duyệt',
    note: oldest === null ? 'Hồ sơ mới cần người duyệt sẽ tự hiện ở đây.'
      : `Hồ sơ lâu nhất ${oldest === 'vừa xong' ? 'vừa được nộp' : `nộp ${oldest}`}.`,
    count: decidable,
    more: total > items.length ? `Đang hiện ${items.length} hồ sơ nộp sớm nhất.` : null,
    rows,
    own: rowsWhere(true),
  };
}

/** Hồ sơ nên mở sau khi quyết định xong hồ sơ current. Hồ sơ có báo cáo hỏng chỉ được chọn khi không còn hồ sơ nào khác. */
export function nextView({ queue, me, current, decidedBy }) {
  const other = !decidedBy || decidedBy === me ? [] : ['Người khác vừa quyết định hồ sơ này.'];
  if (!queue) return other.length ? { text: other[0], id: null } : null;
  const others = queue.items.filter((item) => item.submittedBy !== me);
  const waiting = others.filter((item) => item.claimId !== current);
  if (!waiting.length) return { text: [...other, 'Không còn hồ sơ nào chờ bạn duyệt.'].join(' '), id: null };
  const left = queue.decidable - (others.length - waiting.length);
  return { text: [...other, `Còn ${left} hồ sơ chờ bạn.`].join(' '), id: (waiting.find((item) => item.assessment) ?? waiting[0]).claimId };
}
