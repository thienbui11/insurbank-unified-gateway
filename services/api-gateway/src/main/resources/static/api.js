/*
 * Gọi API qua Gateway. Trình duyệt chỉ có cookie phiên, không bao giờ thấy access token.
 * fetch, cookie và việc chuyển trang được truyền vào để test chạy bằng Node, không cần trình duyệt.
 */

/** Policy tự bỏ cuộc với AI sau 10 giây, nên chờ lâu hơn cũng không có thêm câu trả lời nào. */
const PATIENCE_MS = 12_000;

/** @param onExpired gọi khi phiên hết hạn (401), trước khi ném lỗi */
export function createApi({ fetch, readCookie, onExpired }) {
  async function send(path, options) {
    options.headers.set('Accept', 'application/json');
    const response = await fetch(path, { ...options, credentials: 'same-origin' }).catch((error) => {
      throw error?.name === 'TimeoutError' ? new Error('Máy chủ trả lời quá lâu.') : error;
    });
    if (response.status === 401) {
      onExpired();
      throw new Error('Phiên đăng nhập đã hết, đang chuyển tới trang đăng nhập');
    }
    return response;
  }

  return {
    /** Gateway không đặt hạn chờ, nên trang tự đặt: một service im lặng không được giữ cả trang đứng theo. */
    get: (path, patience = PATIENCE_MS) => send(path, { method: 'GET', headers: new Headers(), signal: AbortSignal.timeout(patience) }),

    /** Không có hạn chờ: bỏ cuộc giữa chừng thì không biết máy chủ đã ghi hay chưa. */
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
 * Khóa idempotency theo nội dung yêu cầu. Khóa giữ nguyên cho tới khi người gọi báo đã đọc trọn câu trả lời thành công.
 * Mọi câu trả lời khác (409, 429, 5xx, cả 4xx) đều giữ khóa: lần gửi trước nó có thể đã được ghi mà trang không hay. Giữ
 * khóa sau khi bị từ chối cũng vô hại, vì Policy chỉ ghi khóa khi nhận yêu cầu. Thành công rồi thì lần bấm sau là yêu cầu
 * mới, kể cả cùng nội dung: nộp lại một hóa đơn là cách demo chặn trùng.
 */
export function requestKeys(newKey) {
  const open = new Map();
  return {
    keyFor(signature) {
      if (!open.has(signature)) open.set(signature, newKey());
      return open.get(signature);
    },
    settle(signature) {
      open.delete(signature);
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
