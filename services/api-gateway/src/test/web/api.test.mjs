import assert from 'node:assert/strict';
import test from 'node:test';
import { createApi, problemText, requestKeys } from '../../main/resources/static/api.js';

/** fetch giả: trả lần lượt các câu trả lời đã cho, ghi lại từng lời gọi. Phần tử là Error thì coi như mất mạng. */
function gateway(...answers) {
  const calls = [];
  const expired = [];
  const api = createApi({
    fetch: async (path, options) => {
      calls.push({ path, ...options });
      const answer = answers.shift();
      if (answer instanceof Error) throw answer;
      return answer;
    },
    readCookie: (name) => (name === 'XSRF-TOKEN' ? 'ma-csrf' : ''),
    onExpired: () => expired.push('về trang đăng nhập'),
  });
  return { api, calls, expired };
}

const counter = () => {
  let n = 0;
  return () => 'khoa-' + ++n;
};

test('POST mang mã CSRF và Idempotency-Key', async () => {
  const { api, calls } = gateway(new Response('{}', { status: 202 }));

  await api.post('/api/policy/v1/claims', { body: 'x', key: 'khoa-1', headers: { 'Content-Type': 'text/plain' } });

  assert.equal(calls[0].method, 'POST');
  assert.equal(calls[0].headers.get('X-XSRF-TOKEN'), 'ma-csrf');
  assert.equal(calls[0].headers.get('Idempotency-Key'), 'khoa-1');
  assert.equal(calls[0].headers.get('Content-Type'), 'text/plain');
  assert.equal(calls[0].credentials, 'same-origin');
});

test('GET không mang mã CSRF hay Idempotency-Key', async () => {
  const { api, calls } = gateway(new Response('{}'));

  await api.get('/api/me');

  assert.equal(calls[0].method, 'GET');
  assert.equal(calls[0].headers.has('X-XSRF-TOKEN'), false);
  assert.equal(calls[0].headers.has('Idempotency-Key'), false);
});

test('POST thiếu Idempotency-Key bị chặn ngay ở trang, không gửi đi', async () => {
  const { api, calls } = gateway(new Response('{}'));

  await assert.rejects(() => api.post('/api/policy/v1/claims', { body: 'x' }), /Idempotency-Key/);
  assert.equal(calls.length, 0);
});

test('phiên hết hạn (401) thì về trang đăng nhập đúng một lần và báo lỗi', async () => {
  const { api, expired } = gateway(new Response('', { status: 401 }));

  await assert.rejects(() => api.get('/api/me'), /Phiên đăng nhập đã hết/);
  assert.deepEqual(expired, ['về trang đăng nhập']);
});

test('khóa giữ nguyên tới khi trang báo đã nhận kết quả: bấm lại không tạo hồ sơ thứ hai', () => {
  const keys = requestKeys(counter());

  const first = keys.keyFor('hồ sơ A');
  // Mất mạng, 409, 429 hay 5xx đều đi đường này: lần gửi trước có thể đã được ghi nên không ai gọi settle
  assert.equal(keys.keyFor('hồ sơ A'), first);
  assert.equal(keys.keyFor('hồ sơ A'), first);
});

test('đã nhận kết quả thì lần bấm sau là yêu cầu mới, để nộp lại một hóa đơn và thấy hệ thống chặn trùng', () => {
  const keys = requestKeys(counter());

  const first = keys.keyFor('hồ sơ A');
  const other = keys.keyFor('hồ sơ B');
  keys.settle('hồ sơ A');

  assert.notEqual(keys.keyFor('hồ sơ A'), first);
  assert.equal(keys.keyFor('hồ sơ B'), other);
});

test('máy chủ nhận yêu cầu mà không trả lời: lượt hỏi tự bỏ cuộc và nói đúng chuyện đã xảy ra', async () => {
  // Như fetch thật: treo mãi, chỉ dừng khi signal bị hủy
  const hang = (path, { signal }) => new Promise((resolve, reject) => {
    const alive = setTimeout(() => reject(new Error('không có hạn chờ')), 1000);
    signal?.addEventListener('abort', () => { clearTimeout(alive); reject(signal.reason); });
  });
  const api = createApi({ fetch: hang, readCookie: () => '', onExpired: () => {} });

  await assert.rejects(api.get('/api/payment/v1/disbursements', 20), /trả lời quá lâu/);
});

test('lệnh nộp và duyệt không có hạn chờ: bỏ cuộc giữa chừng thì không biết máy chủ đã ghi chưa', async () => {
  let sent;
  const api = createApi({ fetch: async (path, options) => { sent = options; return new Response('{}'); }, readCookie: () => 't', onExpired: () => {} });

  await api.post('/api/policy/v1/claims', { key: 'k', body: '' });

  assert.equal(sent.signal, undefined);
});

test('đổi nội dung là yêu cầu mới, khóa mới', () => {
  const keys = requestKeys(counter());

  assert.notEqual(keys.keyFor('duyệt 960.000'), keys.keyFor('duyệt 900.000'));
});

test('403 có mã của Policy thì hiện đúng lý do, không nói chung chung là thiếu quyền', async () => {
  const body = JSON.stringify({ code: 'CLAIM_SELF_REVIEW', detail: 'Bạn là người nộp hồ sơ này: phải có người khác duyệt hoặc từ chối' });

  assert.equal(await problemText(new Response(body, { status: 403 })),
    'Bạn là người nộp hồ sơ này: phải có người khác duyệt hoặc từ chối (403, CLAIM_SELF_REVIEW)');
});

test('câu lỗi tiếng Việt cho quyền, dung lượng và nhịp bấm', async () => {
  assert.match(await problemText(new Response('', { status: 403 })), /không có quyền/);
  assert.match(await problemText(new Response('', { status: 413 })), /5 MB/);
  assert.match(await problemText(new Response('', { status: 429 })), /vài giây/);
});

test('lỗi RFC 9457 hiện nguyên câu của máy chủ kèm mã', async () => {
  const body = JSON.stringify({ code: 'AMOUNT_ABOVE_CAP', title: 'Vượt trần', detail: 'Tối đa 1.200.000' });

  assert.equal(await problemText(new Response(body, { status: 422 })), 'Tối đa 1.200.000 (422, AMOUNT_ABOVE_CAP)');
});

test('thân lỗi không phải JSON, hoặc JSON rỗng, vẫn có câu báo lỗi', async () => {
  assert.match(await problemText(new Response('<html>', { status: 502 })), /502/);
  assert.match(await problemText(new Response('null', { status: 500 })), /500/);
});
