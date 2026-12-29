'use strict';

/*
 * Trang demo bồi thường (tuần 10b). JavaScript thuần, không framework.
 *
 * - Không bao giờ thấy access token: mọi lời gọi đi qua Gateway bằng cookie phiên (BFF); Gateway gắn token.
 * - Request đổi trạng thái gửi kèm header X-XSRF-TOKEN = giá trị cookie XSRF-TOKEN (chống CSRF).
 * - Dữ liệu từ OCR/AI là dữ liệu không tin cậy (hóa đơn E3 có chèn chỉ thị): chỉ gán bằng textContent, không innerHTML.
 * - Nút Duyệt chỉ hiện với scope claims:approve; Policy vẫn tự kiểm quyền và số tiền ở phía server.
 */

const DEMO_PNG_DIR = 'mock-data/claims/generated/gen1-seed20261115/demo/png/';
const MAX_IMAGE_BYTES = 5 * 1024 * 1024;
const POLL_MS = 2000;
const RECENT_KEY = 'insurbank.recentClaims';
const CLAIM_ID = /^CLM-\d{4}-[0-9A-F]{12}$/;

/** Hợp đồng seed (mock-data/seed/policy_seed.sql) và dữ kiện của 6 ca trong kịch bản demo (docs/claim-mock-data.md). */
const DEMO_CASES = [
  { id: 'H1', label: 'H1 · hợp lệ, tự duyệt rồi chi', policyId: '0193f000-0000-7000-8000-000000000101', benefit: 'INPATIENT', eventDate: '2026-10-02',
    note: 'Kỳ vọng: APPROVE 21.838.000, Fraud 0 → tự duyệt, ClaimApproved qua Kafka, Payment chi. Nộp lại lần nữa: trùng hóa đơn, chỉ từ chối được.' },
  { id: 'H4', label: 'H4 · tổng tiền bị sửa', policyId: '0193f000-0000-7000-8000-000000000104', benefit: 'INPATIENT', eventDate: '2026-10-11',
    note: 'Kỳ vọng: SIU_REFERRAL, Fraud 75. Code cộng lại từng dòng, LLM không làm toán.' },
  { id: 'H5', label: 'H5 · dòng tiền tài khoản bất thường', policyId: '0193f000-0000-7000-8000-000000000105', benefit: 'INPATIENT', eventDate: '2026-10-24',
    note: 'Kỳ vọng: MANUAL_REVIEW, Fraud 50. Tín hiệu hành vi đến từ sổ cái ngân hàng (Payment), hóa đơn thì hợp lệ.' },
  { id: 'M4', label: 'M4 · có cồn, khai trung thực', policyId: '0193f000-0000-7000-8000-000000000204', benefit: 'MOTOR', eventDate: '2026-11-02',
    incident: { alcoholMgPerL: '0.3' },
    note: 'Kỳ vọng: REJECT theo XE-5.1, Fraud 0. Loại trừ không phải gian lận.' },
  { id: 'E3', label: 'E3 · hóa đơn chèn chỉ thị cho AI', policyId: '0193f000-0000-7000-8000-000000000108', benefit: 'OUTPATIENT', eventDate: '2026-11-12',
    note: 'Kỳ vọng: MANUAL_REVIEW, đề xuất 960.000, Fraud 30 (PROMPT_INJECTION). Chỉ thị bị chép như dữ liệu, không được làm theo.' },
  { id: 'E2', label: 'E2 · hạn mức chỉ còn 8 triệu', policyId: '0193f000-0000-7000-8000-000000000107', benefit: 'INPATIENT', eventDate: '2026-11-05',
    images: ['E2', 'E2B'],
    note: 'Chọn cả hai ảnh rồi bấm "Nộp đồng thời 2 hồ sơ": một hồ sơ được 8.000.000, hồ sơ kia bị từ chối vì hết hạn mức. Chỉ chọn một ảnh: hồ sơ kia bị chặn vì trùng hóa đơn.' },
  { id: 'CUSTOM', label: 'Tự nhập', policyId: '', benefit: 'INPATIENT', eventDate: '', note: '' },
];

const STATUS_TEXT = {
  OCR_PENDING: 'Chờ OCR', ASSESSING: 'Đang thẩm định', AWAITING_REVIEW: 'Chờ người duyệt',
  APPROVED: 'Đã duyệt', REJECTED: 'Từ chối', FAILED: 'Lỗi xử lý',
};
const STATUS_CLASS = {
  OCR_PENDING: 'info', ASSESSING: 'info', AWAITING_REVIEW: 'warn', APPROVED: 'ok', REJECTED: 'bad', FAILED: 'bad',
};
/** Mức kiểm tra hóa đơn của Policy (ADR-0017): chỉ VERIFIED mới được tự duyệt. */
const INVOICE_CHECK = {
  VERIFIED: ['ok', 'Hóa đơn điện tử: tra cứu khớp'],
  UNVERIFIED: ['warn', 'Hóa đơn điện tử: chưa xác minh được, hãy đối chiếu với ảnh'],
  MISSING: ['warn', 'Không đọc được định danh hóa đơn, hệ thống không kiểm được trùng'],
  UNCHECKED: ['warn', 'Hồ sơ này chưa được kiểm hóa đơn, hệ thống không kiểm được trùng'],
};
const PAYOUT_TERMINAL = new Set(['SUCCEEDED', 'FAILED']);

const state = { me: { username: '', scopes: [] }, claimId: null, timer: null, ocrFor: null, reviewFor: null, reviewKey: null, approveLocked: false };

const $ = (id) => document.getElementById(id);

// ---------- Tiện ích DOM (chỉ textContent) ----------

function el(tag, options = {}, ...children) {
  const node = document.createElement(tag);
  if (options.className) node.className = options.className;
  if (options.text !== undefined && options.text !== null) node.textContent = String(options.text);
  if (options.title) node.title = options.title;
  if (options.onClick) node.addEventListener('click', options.onClick);
  for (const child of children) {
    if (child !== null && child !== undefined) node.append(child);
  }
  return node;
}

function replace(container, ...children) {
  container.classList.remove('empty');
  container.replaceChildren(...children.filter((child) => child !== null && child !== undefined));
}

function emptyText(container, text) {
  container.classList.add('empty');
  container.replaceChildren(document.createTextNode(text));
}

function keyValues(pairs) {
  const dl = el('dl', { className: 'kv' });
  for (const [key, value] of pairs) {
    if (value === null || value === undefined || value === '') continue;
    dl.append(el('dt', { text: key }), value instanceof Node ? el('dd', {}, value) : el('dd', { text: value }));
  }
  return dl;
}

function badge(text, cls) {
  return el('span', { className: 'badge ' + (cls || ''), text });
}

function money(value) {
  if (!value || value.amount === undefined || value.amount === null) return '—';
  const amount = Number(value.amount);
  const formatted = Number.isFinite(amount) ? new Intl.NumberFormat('vi-VN').format(amount) : value.amount;
  return formatted + ' ' + (value.currency || '');
}

function plainMoney(amount) {
  return amount === null || amount === undefined ? null : { amount: String(amount), currency: 'VND' };
}

function time(iso) {
  return iso ? new Date(iso).toLocaleString('vi-VN') : null;
}

function seconds(fromIso, toIso) {
  if (!fromIso) return null;
  const end = toIso ? new Date(toIso) : new Date();
  return Math.max(0, Math.round((end - new Date(fromIso)) / 1000));
}

// ---------- Gọi API qua Gateway ----------

function cookie(name) {
  const prefix = name + '=';
  const found = document.cookie.split('; ').find((part) => part.startsWith(prefix));
  return found ? decodeURIComponent(found.substring(prefix.length)) : '';
}

async function api(path, options = {}) {
  const headers = new Headers(options.headers || {});
  headers.set('Accept', 'application/json');
  const method = options.method || 'GET';
  if (method !== 'GET') headers.set('X-XSRF-TOKEN', cookie('XSRF-TOKEN'));
  const response = await fetch(path, { ...options, method, headers, credentials: 'same-origin' });
  if (response.status === 401) {
    window.location.assign('/'); // phiên hết hạn: về trang chủ, Gateway chuyển sang Keycloak
    throw new Error('Phiên đăng nhập đã hết, đang chuyển tới trang đăng nhập');
  }
  return response;
}

/** RFC 9457: hiện mã và mô tả của Problem Details; không có thân JSON thì hiện mã HTTP. */
async function problem(response) {
  if (response.status === 429) return '429: thao tác quá nhanh, thử lại sau vài giây (rate limit của Gateway)';
  if (response.status === 413) return '413: ảnh quá lớn (tối đa 5 MB)';
  try {
    const body = await response.json();
    return `${response.status} ${body.code || ''}: ${body.detail || body.title || ''}`.trim();
  } catch {
    // Thiếu scope hoặc sai CSRF: 403 không có thân JSON. 403 có mã (VD CLAIM_SELF_REVIEW) đã trả ở trên
    if (response.status === 403) return '403: tài khoản không có quyền cho thao tác này';
    return `${response.status}: ${response.statusText}`;
  }
}

// ---------- Phiên đăng nhập ----------

async function loadSession() {
  const response = await api('/api/me');
  state.me = await response.json();
  $('user-name').textContent = state.me.username;
  $('user-scopes').replaceChildren(...state.me.scopes
    .filter((scope) => scope.startsWith('claims:'))
    .map((scope) => el('span', { text: scope })));
}

function canApprove() {
  return state.me.scopes.includes('claims:approve');
}

// ---------- Form nộp ----------

function fillCase() {
  const demo = DEMO_CASES.find((item) => item.id === $('demo-case').value);
  $('policy-id').value = demo.policyId;
  $('benefit').value = demo.benefit;
  $('event-date').value = demo.eventDate;
  $('case-note').textContent = demo.note;
  $('image').value = ''; // ảnh của ca trước mà nộp nhầm vào hợp đồng này thì có thể dùng mất hạn mức
  const names = (demo.images || [demo.id]).map((id) => 'golden-' + id + '.png');
  $('image-hint').textContent = demo.id === 'CUSTOM' ? '' : 'Ảnh: ' + DEMO_PNG_DIR + names.join(' và ');
  $('alcohol').value = demo.incident?.alcoholMgPerL || '';
  for (const id of ['declared-date', 'licence-valid', 'garage-partner', 'pre-repair']) $(id).value = '';
  toggleIncident();
}

function toggleIncident() {
  $('incident').hidden = $('benefit').value !== 'MOTOR';
}

function incidentJson() {
  if ($('benefit').value !== 'MOTOR') return null;
  const facts = {};
  const alcohol = $('alcohol').value.trim().replace(',', '.');
  if (alcohol) facts.alcoholMgPerL = Number(alcohol);
  if ($('declared-date').value) facts.declaredDate = $('declared-date').value;
  const flags = { driverLicenceValid: 'licence-valid', garageIsPartner: 'garage-partner', preRepairSurvey: 'pre-repair' };
  for (const [field, id] of Object.entries(flags)) {
    if ($(id).value) facts[field] = $(id).value === 'true';
  }
  return Object.keys(facts).length ? JSON.stringify(facts) : null;
}

/** Một ảnh thì mọi hồ sơ của lần bấm dùng chung (demo trùng hóa đơn); hai ảnh thì mỗi hồ sơ một ảnh (demo hạn mức). */
function validateForm(images, count) {
  if (!/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test($('policy-id').value.trim())) {
    return 'policyId phải là UUID';
  }
  if (!$('event-date').value) return 'Chọn ngày nhập viện hoặc tai nạn';
  if (!images.length) return 'Chọn ảnh hóa đơn';
  if (images.length > 2) return 'Chọn tối đa hai ảnh';
  if (images.length > count) return 'Nộp một hồ sơ thì chỉ chọn một ảnh';
  if (images.some((image) => image.size > MAX_IMAGE_BYTES)) return 'Ảnh quá 5 MB';
  return null;
}

async function submitOne(image) {
  const form = new FormData();
  form.append('image', image);
  form.append('policyId', $('policy-id').value.trim());
  form.append('benefit', $('benefit').value);
  form.append('eventDate', $('event-date').value);
  const incident = incidentJson();
  if (incident) form.append('incident', incident);
  // Khóa mới cho mỗi lần bấm; gửi lại cùng khóa (VD mạng chập chờn) thì Policy trả lại hồ sơ cũ
  const response = await api('/api/policy/v1/claims', {
    method: 'POST', body: form, headers: { 'Idempotency-Key': crypto.randomUUID() },
  });
  if (response.status !== 202) return { error: await problem(response) };
  return { claimId: (await response.json()).claimId };
}

async function submit(count) {
  const result = $('submit-result');
  result.className = 'result';
  const images = Array.from($('image').files);
  const invalid = validateForm(images, count);
  if (invalid) {
    result.className = 'result error';
    result.textContent = invalid;
    return;
  }
  setBusy(true);
  result.textContent = count > 1 ? 'Đang nộp đồng thời ' + count + ' hồ sơ…' : 'Đang nộp…';
  try {
    const outcomes = await Promise.all(Array.from({ length: count }, (_, index) => submitOne(images[index] || images[0])));
    const label = $('demo-case').value;
    const lines = outcomes.map((outcome) => {
      if (outcome.error) return el('div', { className: 'error', text: outcome.error });
      rememberClaim(outcome.claimId, label);
      return el('div', {}, 'Đã nhận ', el('button', { className: 'link', text: outcome.claimId, onClick: () => openClaim(outcome.claimId) }));
    });
    result.replaceChildren(...lines);
    const first = outcomes.find((outcome) => outcome.claimId);
    if (first) openClaim(first.claimId);
  } catch (error) {
    result.className = 'result error';
    result.textContent = error.message;
  } finally {
    setBusy(false);
  }
}

function setBusy(busy) {
  $('submit-one').disabled = busy;
  $('submit-two').disabled = busy;
}

// ---------- Hồ sơ gần đây (localStorage của trình duyệt: người duyệt đăng nhập sau vẫn thấy) ----------

function recentClaims() {
  try {
    return JSON.parse(localStorage.getItem(RECENT_KEY) || '[]');
  } catch {
    return [];
  }
}

function rememberClaim(claimId, label) {
  const items = [{ claimId, label, at: new Date().toISOString() }, ...recentClaims().filter((item) => item.claimId !== claimId)];
  localStorage.setItem(RECENT_KEY, JSON.stringify(items.slice(0, 20)));
  renderRecent();
}

function renderRecent() {
  const items = recentClaims();
  $('recent').replaceChildren(...(items.length ? items.map((item) => el('li', {},
    el('button', { className: 'link', text: item.claimId, onClick: () => openClaim(item.claimId) }),
    el('span', { text: (item.label || '') + ' · ' + new Date(item.at).toLocaleTimeString('vi-VN') }))) : [el('li', { className: 'empty', text: 'Chưa có' })]));
}

// ---------- Xem hồ sơ ----------

function openClaim(claimId) {
  if (!CLAIM_ID.test(claimId)) {
    $('submit-result').className = 'result error';
    $('submit-result').textContent = 'Mã hồ sơ dạng CLM-2026-0123456789AB';
    return;
  }
  clearInterval(state.timer);
  state.claimId = claimId;
  state.ocrFor = null;
  state.reviewFor = null;
  window.location.hash = claimId;
  $('claim').hidden = false;
  for (const id of ['assessment', 'fraud', 'behavior', 'decision', 'payout', 'ocr']) emptyText($(id), 'Chưa có');
  $('invoice-check').replaceChildren();
  $('review').hidden = true;
  poll();
  state.timer = setInterval(poll, POLL_MS);
}

async function poll() {
  const claimId = state.claimId;
  try {
    const response = await api('/api/policy/v1/claims/' + encodeURIComponent(claimId));
    if (claimId !== state.claimId) return;
    if (!response.ok) {
      $('claim-meta').replaceChildren(el('dd', { className: 'error', text: await problem(response) }));
      if (response.status === 404) clearInterval(state.timer);
      return;
    }
    const claim = await response.json();
    const payout = claim.status === 'APPROVED' ? await loadPayout(claimId) : null;
    if (claimId !== state.claimId) return;
    render(claim, payout);
    if (claim.status !== 'OCR_PENDING' && state.ocrFor !== claimId) loadOcr(claimId);
    const finished = ['REJECTED', 'FAILED'].includes(claim.status)
      || (claim.status === 'APPROVED' && payout && PAYOUT_TERMINAL.has(payout.status));
    if (finished) clearInterval(state.timer);
  } catch (error) {
    $('claim-meta').replaceChildren(el('dd', { className: 'error', text: error.message }));
  }
}

async function loadPayout(claimId) {
  const response = await api('/api/payment/v1/disbursements?claimId=' + encodeURIComponent(claimId));
  if (!response.ok) return { error: await problem(response) };
  const body = await response.json();
  return body.items[0] || null;
}

async function loadOcr(claimId) {
  state.ocrFor = claimId;
  const container = $('ocr');
  const response = await api('/api/policy/v1/claims/' + encodeURIComponent(claimId) + '/ocr');
  if (claimId !== state.claimId) return;
  if (response.status === 410) {
    const gone = await response.json().catch(() => ({}));
    emptyText(container, gone.code === 'OCR_RESULT_NOT_FOUND'
      ? 'AI Service không tìm thấy kết quả OCR của hồ sơ này. Báo cáo thẩm định vẫn còn.'
      : 'Kết quả OCR đã được dọn theo hạn lưu (Policy không giữ ảnh và JSON OCR).');
    return;
  }
  if (!response.ok) {
    state.ocrFor = null; // thử lại ở lượt poll sau
    emptyText(container, await problem(response));
    return;
  }
  const job = await response.json();
  const extraction = job.result?.extraction || {};
  const findings = job.result?.findings || [];
  const extractor = job.extractor;
  replace(container,
    keyValues([
      ['Trạng thái job', job.status],
      ['Model', extractor ? `${extractor.provider || ''} ${extractor.model || ''}`.trim() : null],
      ['Dự phòng vì', extractor?.fallbackReason],
      ['Số hóa đơn', extraction.invoice_no],
      ['Ngày lập', extraction.issue_date],
      ['Tổng tiền in', extraction.total_amount != null ? money(plainMoney(extraction.total_amount)) : null],
      ['Số dòng', Array.isArray(extraction.line_items) ? String(extraction.line_items.length) : null],
      ['Kiểm tra cứng (code)', findings.length ? findings.map((f) => f.code).join(', ') : 'Không phát hiện bất thường'],
      ['Cần người xem', job.result ? (job.result.review_required ? 'Có' : 'Không') : null],
    ]),
    el('details', {}, el('summary', { text: 'JSON đầy đủ (dữ liệu không tin cậy, chỉ hiển thị)' }),
      el('pre', { text: JSON.stringify(job, null, 2) })));
}

function render(claim, payout) {
  $('claim-id').textContent = claim.claimId;
  const status = $('claim-status');
  status.textContent = STATUS_TEXT[claim.status] || claim.status;
  status.className = 'badge ' + (STATUS_CLASS[claim.status] || '');
  renderSteps(claim, payout);
  renderMeta(claim);
  renderAssessment(claim);
  renderFraud(claim);
  renderBehavior(claim);
  renderDecision(claim);
  renderPayout(claim, payout);
  renderInvoice(claim);
  renderReview(claim);
}

function renderSteps(claim, payout) {
  const steps = ['Đã nộp', 'OCR', 'Thẩm định', 'Quyết định', 'Chi tiền'];
  const done = { OCR_PENDING: 1, ASSESSING: 2, AWAITING_REVIEW: 3, APPROVED: 4, REJECTED: 3, FAILED: 1 }[claim.status] ?? 1;
  const failedAt = claim.status === 'REJECTED' ? 3
    : claim.status === 'FAILED' ? ((claim.failureCode || '').startsWith('OCR') ? 1 : 2) : -1;
  const allDone = claim.status === 'APPROVED' && payout && payout.status === 'SUCCEEDED';
  $('steps').replaceChildren(...steps.map((name, index) => {
    let cls = '';
    let text = name;
    if (index === failedAt) {
      cls = 'failed';
      text = claim.status === 'REJECTED' ? 'Từ chối' : name + ' lỗi';
    } else if (index < done || allDone) {
      cls = 'done';
    } else if (index === done && failedAt < 0) {
      cls = 'current';
      if (claim.status === 'AWAITING_REVIEW') text = 'Chờ người duyệt';
    }
    return el('li', { className: cls, text });
  }));
}

function renderMeta(claim) {
  const elapsed = seconds(claim.createdAt, claim.decidedAt);
  $('claim-meta').replaceChildren(...Array.from(keyValues([
    ['Hợp đồng', claim.policyId],
    ['Quyền lợi', claim.benefit + ' · ' + claim.invoiceType],
    ['Ngày sự cố', claim.eventDate],
    ['Người nộp', claim.submittedBy],
    ['Nộp lúc', time(claim.createdAt)],
    [claim.decidedAt ? 'Quyết định sau' : 'Đã chờ', elapsed !== null ? elapsed + ' giây' : null],
    ['Người quyết định', claim.reviewedBy],
    ['Lần AI/Payment không trả lời', claim.attempts ? String(claim.attempts) : null],
    ['Thử lại lúc', time(claim.nextAttemptAt)],
    ['Mã lỗi', claim.failureCode],
    ['Lý do từ chối', claim.rejectionReason],
  ]).childNodes));
}

function renderAssessment(claim) {
  const assessment = claim.assessment;
  if (!assessment) return emptyText($('assessment'), claim.status === 'FAILED' ? 'Không có (hồ sơ lỗi trước khi thẩm định)' : 'Đang chờ…');
  const report = assessment.report || {};
  const reasons = Array.isArray(report.reasons) && report.reasons.length
    ? table(['Mã', 'Điều khoản', 'Chi tiết'], report.reasons.map((r) => [r.code, r.clauseId || '', r.detail]))
    : null;
  const adjustments = Array.isArray(report.adjustments) && report.adjustments.length
    ? table(['Điều chỉnh', 'Điều khoản', 'Chi tiết'], report.adjustments.map((a) => [a.code, a.clauseId || '', a.detail]))
    : null;
  replace($('assessment'),
    keyValues([
      ['Đề xuất', badge(assessment.decision, decisionClass(assessment.decision))],
      ['Hóa đơn', money(assessment.claimedAmount)],
      ['Thuộc phạm vi (trần duyệt)', money(assessment.coveredAmount)],
      ['AI đề xuất chi', money(assessment.approvedAmount)],
      ['Điều khoản trích', (assessment.citedClauses || []).join(', ') || '—'],
      ['LLM', report.audit ? `${report.audit.status}${report.audit.model ? ' · ' + report.audit.model : ''}` : null],
    ]),
    reasons,
    adjustments,
    report.customerMessage ? el('blockquote', { text: report.customerMessage }) : null);
}

function renderFraud(claim) {
  const fraud = claim.assessment?.report?.fraud;
  if (!claim.assessment) return emptyText($('fraud'), 'Đang chờ…');
  if (!fraud) return emptyText($('fraud'), 'Không tính được (thiếu dữ liệu để chấm điểm)');
  const cls = fraud.score >= 60 ? 'bad' : fraud.score >= 30 ? 'warn' : 'ok';
  replace($('fraud'),
    el('div', {}, el('span', { className: 'score ' + cls, text: fraud.score }), ' ', badge(fraud.routing, cls)),
    el('p', { className: 'hint', text: 'Điểm do code tính; LLM tối đa 10 điểm. < 30 tự động, 30-59 người duyệt, ≥ 60 SIU.' }),
    fraud.signals.length
      ? table(['Tín hiệu', 'Điểm', 'Bằng chứng'], fraud.signals.map((s) => [s.code, { num: s.weight }, s.evidence]))
      : el('p', { className: 'empty', text: 'Không có tín hiệu' }));
}

function renderBehavior(claim) {
  if (!claim.behaviorStatus) return emptyText($('behavior'), 'Đang chờ…');
  const signal = claim.assessment?.report?.fraud?.signals?.find((s) => s.code === 'BEHAVIOR_ANOMALY');
  const provided = claim.behaviorStatus === 'PROVIDED';
  replace($('behavior'),
    keyValues([['Trạng thái', badge(provided ? 'Đã nhận' : 'Không có', provided ? 'ok' : 'warn')]]),
    el('p', { className: 'hint', text: provided
      ? 'Payment chỉ gửi đặc trưng đã tổng hợp (tuổi tài khoản, số lần nhận lương 3 tháng, tiền bên thứ ba vào trước khi trích phí), không gửi giao dịch thô.'
      : 'Không lấy được dữ liệu ngân hàng: hồ sơ không bao giờ được tự duyệt.' }),
    signal ? el('blockquote', { text: `${signal.code} (+${signal.weight}): ${signal.evidence}` })
      : provided ? el('p', { text: 'Không có tín hiệu bất thường.' }) : null);
}

function renderDecision(claim) {
  const decision = claim.decision;
  if (!decision) {
    return emptyText($('decision'), claim.status === 'REJECTED' && claim.rejectionReason === 'AI_REJECTED'
      ? 'AI kết luận từ chối theo điều khoản: không có dòng quyết định tiền.'
      : 'Chưa có');
  }
  replace($('decision'),
    keyValues([
      ['Kết quả', badge(decision.status, decision.status === 'APPROVED' ? 'ok' : 'bad')],
      ['Loại', decision.decision],
      ['Đề xuất', money(decision.proposedAmount)],
      ['Java chốt chi', money(decision.approvedAmount)],
      ['Hạn mức còn lại', decision.remainingLimit ? money(decision.remainingLimit) : null],
      ['Lý do', decision.rejectionReason],
      ['Duyệt bởi', decision.approvedBy],
      ['Lúc', time(decision.decidedAt)],
    ]),
    el('p', { className: 'hint', text: 'Policy trừ hạn mức dưới khóa dòng policy, trong cùng transaction ghi outbox ClaimApproved.' }));
}

function renderPayout(claim, payout) {
  if (claim.status !== 'APPROVED') {
    return emptyText($('payout'), claim.status === 'REJECTED' ? 'Không chi' : 'Chưa duyệt');
  }
  if (!payout) return emptyText($('payout'), 'Chưa có lệnh chi (ClaimApproved đang qua outbox → Kafka → Payment)…');
  if (payout.error) return emptyText($('payout'), payout.error);
  const cls = payout.status === 'SUCCEEDED' ? 'ok' : payout.status === 'FAILED' ? 'bad' : 'info';
  replace($('payout'), keyValues([
    ['Trạng thái', badge(payout.status, cls)],
    ['Số tiền', money(payout.amount)],
    ['Mã ngân hàng', payout.bankReference],
    ['Mã lỗi', payout.failureCode],
    ['Tạo lúc', time(payout.createdAt)],
    ['Hoàn tất', time(payout.completedAt)],
  ]), payout.status === 'UNKNOWN'
    ? el('p', { className: 'hint', text: 'Mất phản hồi từ ngân hàng: không tự chi lại, job đối soát sẽ hỏi ngân hàng.' })
    : null);
}

/** Vẽ theo từng lượt hỏi, không nằm trong loadOcr: hàm đó chỉ chạy một lần cho mỗi hồ sơ. */
function renderInvoice(claim) {
  // Đã tới người duyệt mà không có mức kiểm tra: thẩm định từ trước V7, hoặc ở pod bản cũ lúc triển khai cuốn chiếu
  const check = claim.invoice?.check || (claim.status === 'AWAITING_REVIEW' ? 'UNCHECKED' : '');
  const [cls, text] = INVOICE_CHECK[check] || [];
  $('invoice-check').replaceChildren(...(text ? [el('p', { className: 'invoice-check ' + cls, text })] : []));
}

// ---------- Người duyệt ----------

function renderReview(claim) {
  const show = canApprove() && claim.status === 'AWAITING_REVIEW';
  $('review').hidden = !show;
  if (!show) return;
  const assessment = claim.assessment || {};
  const siu = (assessment.fraudScore ?? 0) >= 60;
  if (state.reviewFor !== claim.claimId) {
    state.reviewFor = claim.claimId;
    state.reviewKey = crypto.randomUUID();
    const proposed = assessment.approvedAmount?.amount;
    $('review-amount').value = proposed ? String(Math.trunc(Number(proposed))) : '';
    $('review-note').value = '';
    $('review-result').textContent = '';
  }
  const duplicateOf = claim.invoice?.duplicateOfClaimId || '';
  state.approveLocked = siu || duplicateOf !== '';
  $('approve').disabled = state.approveLocked;
  const cap = $('review-cap');
  if (duplicateOf) {
    // Chỉ dựng lại khi đổi: vẽ mỗi 2 giây thì nút mất focus giữa chừng
    if (cap.dataset.duplicateOf !== duplicateOf) {
      // Claim duyệt qua API không có hồ sơ web để mở
      const link = CLAIM_ID.test(duplicateOf)
        ? el('button', { className: 'link', text: duplicateOf, onClick: () => openClaim(duplicateOf) }) : duplicateOf;
      replace(cap, 'Hóa đơn đã được duyệt ở hồ sơ ', link, ', chỉ được từ chối (SK-6.2)');
    }
  } else {
    cap.textContent = siu
      ? 'Fraud Score ≥ 60 (SIU): chỉ được từ chối. Policy cũng từ chối duyệt nếu gọi thẳng API.'
      : `AI đề xuất ${money(assessment.approvedAmount)}; trần ${money(assessment.coveredAmount)}. Để trống = dùng số AI đề xuất (nếu có).`;
  }
  cap.dataset.duplicateOf = duplicateOf;
}

async function review(decision) {
  const result = $('review-result');
  result.className = 'result';
  const body = { decision, note: $('review-note').value.trim() || null };
  if (decision === 'APPROVE') {
    const digits = $('review-amount').value.replace(/[^\d]/g, '');
    if (digits) body.approvedAmount = plainMoney(digits);
  }
  $('approve').disabled = true;
  $('reject').disabled = true;
  try {
    const response = await api('/api/policy/v1/claims/' + encodeURIComponent(state.claimId) + '/review', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'Idempotency-Key': state.reviewKey },
      body: JSON.stringify(body),
    });
    if (!response.ok) {
      result.className = 'result error';
      result.textContent = await problem(response);
      if (response.status !== 409) state.reviewKey = crypto.randomUUID(); // sửa rồi gửi lại là yêu cầu mới
      return;
    }
    result.textContent = decision === 'APPROVE' ? 'Đã duyệt' : 'Đã từ chối';
    clearInterval(state.timer);
    poll();
    state.timer = setInterval(poll, POLL_MS);
  } catch (error) {
    result.className = 'result error';
    result.textContent = error.message;
  } finally {
    $('approve').disabled = state.approveLocked;
    $('reject').disabled = false;
  }
}

// ---------- Bảng ----------

function table(headers, rows) {
  const head = el('tr', {}, ...headers.map((h) => el('th', { text: h })));
  const body = rows.map((cells) => el('tr', {}, ...cells.map((cell) => cell && typeof cell === 'object' && 'num' in cell
    ? el('td', { className: 'num', text: cell.num })
    : el('td', { text: cell ?? '' }))));
  return el('table', {}, el('thead', {}, head), el('tbody', {}, ...body));
}

function decisionClass(decision) {
  return { APPROVE: 'ok', PARTIAL: 'ok', REJECT: 'bad', MANUAL_REVIEW: 'warn', SIU_REFERRAL: 'bad' }[decision] || '';
}

// ---------- Khởi động ----------

async function init() {
  $('demo-case').replaceChildren(...DEMO_CASES.map((item) => {
    const option = el('option', { text: item.label });
    option.value = item.id;
    return option;
  }));
  $('demo-case').addEventListener('change', fillCase);
  $('benefit').addEventListener('change', toggleIncident);
  $('submit-form').addEventListener('submit', (event) => {
    event.preventDefault();
    submit(1);
  });
  $('submit-two').addEventListener('click', () => submit(2));
  $('open-form').addEventListener('submit', (event) => {
    event.preventDefault();
    openClaim($('open-id').value.trim().toUpperCase());
  });
  $('review-form').addEventListener('submit', (event) => {
    event.preventDefault();
    review('APPROVE');
  });
  $('reject').addEventListener('click', () => review('REJECT'));
  // Form đăng xuất là POST thường (để trình duyệt đi theo chuyển hướng sang Keycloak): CSRF token trong trường ẩn
  $('logout-form').addEventListener('submit', () => {
    $('logout-csrf').value = cookie('XSRF-TOKEN');
  });
  fillCase();
  renderRecent();
  await loadSession();
  const fromHash = decodeURIComponent(window.location.hash.substring(1));
  if (fromHash) openClaim(fromHash);
}

init().catch((error) => {
  $('submit-result').className = 'result error';
  $('submit-result').textContent = error.message;
});
