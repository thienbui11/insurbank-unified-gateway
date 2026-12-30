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

test('mất mạng rồi bấm lại: cùng nội dung thì cùng khóa, máy chủ không tạo hồ sơ thứ hai', () => {
  const keys = requestKeys(counter());

  const first = keys.keyFor('hồ sơ A');
  // fetch ném lỗi: không có câu trả lời nên không gọi settle
  assert.equal(keys.keyFor('hồ sơ A'), first);
});

test('409 (yêu cầu trước còn đang xử lý) giữ khóa để hỏi lại', () => {
  const keys = requestKeys(counter());

  const first = keys.keyFor('duyệt');
  keys.settle('duyệt', 409);

  assert.equal(keys.keyFor('duyệt'), first);
});

for (const status of [200, 202, 400, 422, 429]) {
  test(`đã có câu trả lời ${status} thì lần bấm sau dùng khóa mới`, () => {
    const keys = requestKeys(counter());

    const first = keys.keyFor('duyệt');
    keys.settle('duyệt', status);

    assert.notEqual(keys.keyFor('duyệt'), first);
  });
}

for (const status of [500, 502, 503, 504]) {
  test(`lỗi ${status} không cho biết máy chủ đã ghi hay chưa nên giữ khóa`, () => {
    const keys = requestKeys(counter());

    const first = keys.keyFor('duyệt');
    keys.settle('duyệt', status);

    assert.equal(keys.keyFor('duyệt'), first);
  });
}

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
