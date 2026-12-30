/*
 * Gọi API qua Gateway. Trình duyệt chỉ có cookie phiên, không bao giờ thấy access token.
 * fetch, cookie và việc chuyển trang được truyền vào để test chạy bằng Node, không cần trình duyệt.
 */

/** @param onExpired gọi khi phiên hết hạn (401), trước khi ném lỗi */
export function createApi({ fetch, readCookie, onExpired }) {
  async function send(path, options) {
    options.headers.set('Accept', 'application/json');
    const response = await fetch(path, { ...options, credentials: 'same-origin' });
    if (response.status === 401) {
      onExpired();
      throw new Error('Phiên đăng nhập đã hết, đang chuyển tới trang đăng nhập');
    }
    return response;
  }

  return {
    get: (path) => send(path, { method: 'GET', headers: new Headers() }),

    async post(path, { body, headers, key }) {
      if (!key) throw new Error('Thiếu Idempotency-Key: gửi lại có thể tạo hai hồ sơ hoặc hai quyết định');
      const all = new Headers(headers);
      all.set('X-XSRF-TOKEN', readCookie('XSRF-TOKEN'));
      all.set('Idempotency-Key', key);
      return send(path, { method: 'POST', headers: all, body });
    },
  };
}

/**
 * Khóa idempotency theo nội dung yêu cầu. Giữ khóa khi chưa biết máy chủ đã ghi hay chưa: mất mạng (không ai gọi
 * settle), 409 (yêu cầu trước còn chạy) và 5xx (Gateway mất phản hồi của service). Có câu trả lời rõ ràng thì lần bấm
 * sau là yêu cầu mới, kể cả cùng nội dung: nộp lại một hóa đơn là cách demo chặn trùng.
 */
export function requestKeys(newKey) {
  const open = new Map();
  return {
    keyFor(signature) {
      if (!open.has(signature)) open.set(signature, newKey());
      return open.get(signature);
    },
    settle(signature, status) {
      if (status !== 409 && status < 500) open.delete(signature);
    },
  };
}

/** Câu báo lỗi cho người dùng. Lỗi RFC 9457 thì giữ nguyên câu của máy chủ, kèm mã để tra. */
export async function problemText(response) {
  if (response.status === 413) return 'Ảnh quá lớn, tối đa 5 MB (413)';
  if (response.status === 429) return 'Bạn bấm quá nhanh, thử lại sau vài giây (429)';
  const problem = await response.json().catch(() => null);
  const text = problem?.detail || problem?.title;
  // 403 vì thiếu scope không có thân; 403 có thân là luật nghiệp vụ, VD người nộp tự duyệt hồ sơ của mình
  if (!text && response.status === 403) return 'Tài khoản này không có quyền làm thao tác đó (403)';
  if (!text) return `Hệ thống chưa trả lời được, thử lại sau (${response.status})`;
  return `${text} (${[response.status, problem.code].filter(Boolean).join(', ')})`;
}
