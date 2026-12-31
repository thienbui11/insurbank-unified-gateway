import assert from 'node:assert/strict';
import { after, test } from 'node:test';
import { all } from './fixtures.mjs';
import { startPreview } from './preview.mjs';

const preview = await startPreview({ pace: 5 });
after(() => preview.close());

const cookies = (user) => ({ Cookie: `XSRF-TOKEN=t; preview_user=${user}` });
const post = (path, body, headers) => fetch(preview.url + path, { method: 'POST', body, headers: { 'X-XSRF-TOKEN': 't', ...headers } });

test('trang xem thử dùng đúng CSP của Gateway', async () => {
  const response = await fetch(preview.url);
  const csp = response.headers.get('content-security-policy');
  assert.match(csp, /^default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' blob: data:; /);
  assert.match(csp, /form-action 'self' http:\/\/localhost:9000$/);
  assert.equal((await fetch(`${preview.url}/%2e%2e/application.yml`)).status, 404);
});

test('nộp rồi duyệt đi hết các trạng thái, cùng khóa thì không tạo hồ sơ thứ hai', async () => {
  const submit = () => post('/api/policy/v1/claims', 'x', { ...cookies('officer'), 'Idempotency-Key': 'nop-1' }).then((r) => r.json());
  const { claimId } = await submit();
  assert.equal((await submit()).claimId, claimId);

  const claim = async () => (await fetch(`${preview.url}/api/policy/v1/claims/${claimId}`)).json();
  while ((await claim()).status !== 'AWAITING_REVIEW') await new Promise((r) => { setTimeout(r, 5); });

  const approve = (user, key) => post(`/api/policy/v1/claims/${claimId}/review`, '{"decision":"APPROVE"}', { ...cookies(user), 'Idempotency-Key': key });
  assert.equal((await approve('owner', 'd-1')).status, 403);
  assert.equal((await approve('reviewer', 'd-2')).status, 200);
  assert.equal((await claim()).status, 'APPROVED');
});

test('thiếu CSRF token hoặc Idempotency-Key thì bị từ chối như Gateway và Policy', async () => {
  assert.equal((await fetch(`${preview.url}/api/policy/v1/claims`, { method: 'POST', headers: { 'Idempotency-Key': 'k' } })).status, 403);
  assert.equal((await post('/api/policy/v1/claims', 'x', cookies('officer'))).status, 400);
});

test('mỗi hồ sơ mẫu có đủ ba API', async () => {
  for (const [name, { claim }] of Object.entries(all)) {
    assert.equal((await fetch(`${preview.url}/api/policy/v1/claims/${claim.claimId}`)).status, 200, name);
    assert.ok([200, 410].includes((await fetch(`${preview.url}/api/policy/v1/claims/${claim.claimId}/ocr`)).status), name);
    assert.ok([200, 503].includes((await fetch(`${preview.url}/api/payment/v1/disbursements?claimId=${claim.claimId}`)).status), name);
  }
});
