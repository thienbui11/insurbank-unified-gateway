/*
 * Phục vụ trang web với hồ sơ mẫu, không cần Docker, Keycloak hay AI: `make web-preview`.
 * CSP đọc thẳng từ SecurityConfig.java, nên trang chạy được ở đây thì cũng không bị Gateway chặn.
 * Nộp và duyệt được, trạng thái giữ trong bộ nhớ. Người xem chọn bằng cookie preview_user: reviewer (mặc định), officer,
 * hoặc owner (người nộp có cả quyền duyệt).
 */
import { randomBytes } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { extname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { all, derived, queueItem } from './fixtures.mjs';

const STATIC = new URL('../../main/resources/static/', import.meta.url);
const SECURITY = new URL('../../main/java/com/insurbank/gateway/security/SecurityConfig.java', import.meta.url);
const TYPES = { '.html': 'text/html;charset=UTF-8', '.css': 'text/css', '.js': 'text/javascript', '.woff2': 'font/woff2', '.txt': 'text/plain' };
const QUEUE_LIMIT = 50;   // như ClaimSubmissionQueryService của Policy
const OFFICER = '5d1f0c7e-3a52-4b0e-9c41-0b7a6e2f1a01';
const REVIEWER = '5d1f0c7e-3a52-4b0e-9c41-0b7a6e2f1a02';
const USERS = {
  reviewer: { username: 'reviewer', subject: REVIEWER, scopes: ['claims:approve', 'claims:submit'] },
  colleague: { username: 'reviewer2', subject: '7c0e4b1a-2d63-4f58-8a7e-1f9b3c5d6e03', scopes: ['claims:approve', 'claims:submit'] },
  officer: { username: 'officer', subject: OFFICER, scopes: ['claims:submit'] },
  owner: { username: 'officer', subject: OFFICER, scopes: ['claims:approve', 'claims:submit'] },
};

/** Ghép các chuỗi trong thân contentSecurityPolicy(). Đổi cách viết ở Java mà không đọc được thì dừng, không đoán. */
export async function contentSecurityPolicy() {
  const java = await readFile(SECURITY, 'utf8');
  const body = /static String contentSecurityPolicy\(String issuerUri\) \{[\s\S]*?return ([\s\S]*?);\n/.exec(java)?.[1];
  const policy = [...(body ?? '').matchAll(/"([^"]*)"/g)].map((m) => m[1]).join('');
  if (!policy.includes("script-src 'self'") || !policy.endsWith("form-action 'self' ")) {
    throw new Error('Không đọc được CSP từ SecurityConfig.java');
  }
  return policy + 'http://localhost:9000';
}

/** @param pace mili giây cho mỗi bước giả lập: đọc ảnh, thẩm định, chuyển tiền */
export async function startPreview({ port = 0, pace = 6000 } = {}) {
  const csp = await contentSecurityPolicy();
  const claims = new Map(Object.values(all).map((x) => [x.claim.claimId, structuredClone(x)]));
  const answered = new Map();   // Idempotency-Key → câu trả lời, như Policy
  const requests = [];          // trang đã gửi gì, xem ở /preview/requests: Playwright không đọc được thân có file

  function submit(user) {
    const claimId = `CLM-2026-${randomBytes(6).toString('hex').toUpperCase()}`;
    const become = (name) => {
      const next = structuredClone(derived[name]);
      Object.assign(next.claim, { claimId, submittedBy: user.subject, createdAt: claims.get(claimId)?.claim.createdAt ?? new Date().toISOString() });
      claims.set(claimId, next);
    };
    become('e3Reading');
    setTimeout(become, pace, 'e3ReadButPending').unref();
    setTimeout(become, 2 * pace, 'e3Awaiting').unref();
    return [202, { claimId, status: 'OCR_PENDING' }];
  }

  function review(user, x, { decision, approvedAmount }) {
    const { claim } = x;
    if (claim.submittedBy === user.subject) {
      return [403, { code: 'CLAIM_SELF_REVIEW', detail: 'Bạn là người nộp hồ sơ này: phải có người khác duyệt hoặc từ chối' }];
    }
    if (claim.status !== 'AWAITING_REVIEW') return [409, { code: 'CLAIM_NOT_AWAITING_REVIEW', detail: 'Hồ sơ không còn chờ duyệt' }];
    Object.assign(claim, { reviewedBy: user.subject, decidedAt: new Date().toISOString() });
    if (decision === 'REJECT') {
      Object.assign(claim, { status: 'REJECTED', rejectionReason: 'REVIEWER_REJECTED' });
      return [200, claim];
    }
    const amount = approvedAmount ?? claim.assessment.approvedAmount;
    Object.assign(claim, { status: 'APPROVED', decision: { claimId: claim.claimId, status: 'APPROVED', proposedAmount: amount, approvedAmount: amount } });
    setTimeout(() => {
      x.payout = { ...structuredClone(all.e3.payout), claimId: claim.claimId, amount, completedAt: new Date().toISOString() };
    }, pace / 2).unref();
    return [200, claim];
  }

  /** Như ReviewQueueResponse của Policy: hồ sơ người khác nộp trước, trong mỗi nhóm nộp sớm nhất trước. */
  function queue(status, user) {
    if (!user.scopes.includes('claims:approve')) return [403, null];
    if (status !== 'AWAITING_REVIEW') return [400, { code: status ? 'INVALID_STATUS' : 'MISSING_REQUIRED_INPUT', detail: 'status phải là AWAITING_REVIEW' }];
    const mine = (claim) => claim.submittedBy === user.subject;
    const waiting = Array.from(claims.values(), (x) => x.claim).filter((claim) => claim.status === 'AWAITING_REVIEW')
      .sort((a, b) => mine(a) - mine(b) || a.createdAt.localeCompare(b.createdAt) || a.claimId.localeCompare(b.claimId));
    return [200, { total: waiting.length, decidable: waiting.filter((claim) => !mine(claim)).length, items: waiting.slice(0, QUEUE_LIMIT).map(queueItem) }];
  }

  function get(path, query, user) {
    if (path === '/api/me') return [200, user];
    if (path === '/api/policy/v1/claims') return queue(query.get('status'), user);
    if (path === '/api/payment/v1/disbursements') {
      const payout = claims.get(query.get('claimId'))?.payout;
      return payout?.error ? [503, { code: 'SERVICE_UNAVAILABLE' }] : [200, { items: payout ? [payout] : [] }];
    }
    const [, id, part] = /^\/api\/policy\/v1\/claims\/([A-Z0-9-]+)(\/ocr)?$/.exec(path) ?? [];
    const x = claims.get(id);
    if (!x) return [404, { code: 'CLAIM_NOT_FOUND', detail: 'Không có hồ sơ này' }];
    if (!part) return [200, x.claim];
    return [x.ocr.status === 410 ? 410 : 200, x.ocr];
  }

  async function post(request, path, user, cookies) {
    const chunks = [];
    for await (const chunk of request) chunks.push(chunk);
    const body = Buffer.concat(chunks);
    const key = request.headers['idempotency-key'];
    requests.push({ path, key, files: Array.from(body.toString('latin1').matchAll(/filename="([^"]*)"/g), (m) => m[1]) });
    if (!cookies['XSRF-TOKEN'] || request.headers['x-xsrf-token'] !== cookies['XSRF-TOKEN']) return [403, null];
    if (!key) return [400, { code: 'MISSING_IDEMPOTENCY_KEY', detail: 'Thiếu Idempotency-Key' }];
    if (!answered.has(key)) {
      const id = /^\/api\/policy\/v1\/claims\/([A-Z0-9-]+)\/review$/.exec(path)?.[1];
      if (id && claims.has(id)) answered.set(key, review(user, claims.get(id), JSON.parse(body.toString('utf8'))));
      else if (path === '/api/policy/v1/claims') answered.set(key, submit(user));
      else return [404, null];
    }
    return answered.get(key);
  }

  const server = createServer(async (request, response) => {
    const url = new URL(request.url, 'http://preview');
    const cookies = Object.fromEntries((request.headers.cookie ?? '').split('; ').map((c) => c.split('=')));
    const user = USERS[cookies.preview_user] ?? USERS.reviewer;
    const headers = { 'Content-Security-Policy': csp, 'X-Content-Type-Options': 'nosniff', 'Cache-Control': 'no-store' };
    if (!cookies['XSRF-TOKEN']) headers['Set-Cookie'] = `XSRF-TOKEN=${randomBytes(16).toString('hex')}; Path=/`;
    try {
      if (url.pathname.startsWith('/api/')) {
        const [status, body] = request.method === 'POST'
          ? await post(request, url.pathname, user, cookies) : get(url.pathname, url.searchParams, user);
        response.writeHead(status, { ...headers, ...(body && { 'Content-Type': 'application/json' }) });
        response.end(body ? JSON.stringify(body) : undefined);
        return;
      }
      if (url.pathname === '/preview/requests') {
        response.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify(requests));
        return;
      }
      const file = new URL(url.pathname === '/' ? 'index.html' : url.pathname.slice(1), STATIC);
      if (!file.href.startsWith(STATIC.href)) throw new Error('ngoài thư mục static');
      const content = await readFile(file);
      response.writeHead(200, { ...headers, 'Content-Type': TYPES[extname(file.pathname)] ?? 'application/octet-stream' });
      response.end(content);
    } catch {
      response.writeHead(404, headers).end();
    }
  });
  await new Promise((resolve, reject) => { server.once('error', reject).listen(port, '127.0.0.1', resolve); });
  return { url: `http://127.0.0.1:${server.address().port}`, close: () => { server.closeAllConnections(); server.close(); } };
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const { url } = await startPreview({ port: Number(process.env.PORT ?? 8099), pace: Number(process.env.PACE ?? 6000) });
  console.log(`Trang xem thử: ${url}  (đổi người xem: document.cookie = 'preview_user=officer')`);
  for (const [name, { claim, why }] of Object.entries(all)) {
    console.log(`  ${url}/#${claim.claimId}  ${name}: ${why ?? 'phản hồi thật ngày 28/12/2026'}`);
  }
}
