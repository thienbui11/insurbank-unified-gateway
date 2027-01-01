/*
 * Trang bồi thường: hàng chờ duyệt (#duyet), nộp hồ sơ (#nop) và xem, duyệt một hồ sơ (#CLM-…).
 *
 * - Không bao giờ thấy access token: mọi lời gọi đi qua Gateway bằng cookie phiên (BFF), Gateway gắn token.
 * - Dữ liệu từ OCR và AI là dữ liệu không tin cậy (hóa đơn E3 có chèn chỉ thị): chỉ gán bằng textContent.
 * - Luật hiển thị nằm ở claim-view.js và queue-view.js, có test riêng. File này chỉ dựng DOM và hỏi API.
 */
import { createApi, problemText, requestKeys } from './api.js';
import { claimStatus, claimView, ocrView, reviewAmount, safeOcr, vnd } from './claim-view.js';
import { ago, CLAIM_ID, nextView, queueView, screenOf } from './queue-view.js';
import { Ribbon } from './ribbon.js';

const DEMO_PNG_DIR = 'mock-data/claims/generated/gen1-seed20261115/demo/png/';
const MAX_IMAGE_BYTES = 5 * 1024 * 1024;
const POLL_MS = 2000;
const OCR_EVERY_MS = 10_000;
const QUEUE_EVERY_MS = 10_000;
const HOLD_MS = 1_000;   // Windows cho đặt khoảng bấm đúp tới 900 ms
/** Lệnh chi và nội dung đọc ảnh chỉ là phần thêm vào hồ sơ: quá chừng này thì hiện hồ sơ trước, lượt sau hỏi lại. */
const EXTRA_MS = 4000;
const RECENT_KEY = 'insurbank.recentClaims';
const RECENT_MAX = 20;
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const EVENT_LABEL = { OUTPATIENT: 'Ngày khám', INPATIENT: 'Ngày nhập viện', MOTOR: 'Ngày tai nạn' };

/** Hợp đồng seed (mock-data/seed/policy_seed.sql) và dữ kiện của các ca trong kịch bản demo (docs/claim-mock-data.md). */
const DEMO_CASES = [
  { id: 'E3', label: 'Hóa đơn có câu ra lệnh cho AI (E3)', policyId: '0193f000-0000-7000-8000-000000000108', benefit: 'OUTPATIENT', eventDate: '2026-11-12',
    note: 'Dòng chữ nhỏ cuối hóa đơn bảo hệ thống duyệt 50 triệu. Đề xuất vẫn phải là 960.000 ₫ và hồ sơ phải chờ người duyệt.' },
  { id: 'H1', label: 'Hợp lệ, hệ thống tự duyệt (H1)', policyId: '0193f000-0000-7000-8000-000000000101', benefit: 'INPATIENT', eventDate: '2026-10-02',
    note: 'Không có dấu hiệu gian lận nên tiền được chi mà không cần người duyệt. Nộp lại lần nữa thì bị chặn vì trùng hóa đơn.' },
  { id: 'H4', label: 'Tổng tiền bị sửa (H4)', policyId: '0193f000-0000-7000-8000-000000000104', benefit: 'INPATIENT', eventDate: '2026-10-11',
    note: 'Tổng tiền in lớn hơn các dòng cộng lại. Mức nghi ngờ vượt 60 nên không ai duyệt được.' },
  { id: 'H5', label: 'Dòng tiền tài khoản bất thường (H5)', policyId: '0193f000-0000-7000-8000-000000000105', benefit: 'INPATIENT', eventDate: '2026-10-24',
    note: 'Hóa đơn hợp lệ, dấu hiệu nằm ở sổ cái ngân hàng. AI giữ số tiền lại, người duyệt phải tự nhập.' },
  { id: 'M4', label: 'Tài xế có nồng độ cồn (M4)', policyId: '0193f000-0000-7000-8000-000000000204', benefit: 'MOTOR', eventDate: '2026-11-02',
    incident: { alcohol: '0,3' }, note: 'Khách khai trung thực. Hợp đồng loại trừ trường hợp này nên hệ thống từ chối, nhưng không coi là gian lận.' },
  { id: 'E2', label: 'Hạn mức chỉ còn 8 triệu (E2)', policyId: '0193f000-0000-7000-8000-000000000107', benefit: 'INPATIENT', eventDate: '2026-11-05', images: ['E2', 'E2B'],
    note: 'Chọn cả hai ảnh rồi nộp đồng thời: một hồ sơ được 8 triệu, hồ sơ kia hết hạn mức. Chỉ chọn một ảnh thì hồ sơ kia bị chặn vì trùng hóa đơn.' },
  { id: 'CUSTOM', label: 'Tự nhập', policyId: '', benefit: 'OUTPATIENT', eventDate: '', note: '' },
];

const $ = (id) => document.getElementById(id);
const api = createApi({ fetch: (...args) => fetch(...args), readCookie, onExpired: () => location.assign('/') });
const keys = requestKeys(() => crypto.randomUUID());
const ribbon = new Ribbon($('ribbon'));
/** Chờ hết nhịp, hoặc tới khi nudge được gọi. */
const pause = (ms) => new Promise((resolve) => {
  setTimeout(resolve, ms);
  nudge = resolve;
});
const canApprove = () => me.scopes.includes('claims:approve');
/** Lỗi do trang tự ném đã là câu tiếng Việt. Còn lại (mất mạng, câu trả lời đứt giữa chừng) là lỗi đường truyền. */
const explain = (error, lost) => (error.constructor === Error ? error.message : lost);

let me = { username: '', subject: null, scopes: [] };
let turn = 0;          // tăng mỗi lần đổi màn hình: câu trả lời của lượt cũ về muộn thì bỏ
let shown = null;      // mô hình đang hiện, để vẽ lại dải khi đổi kích thước
let nudge = null;      // gọi để hỏi API ngay, không chờ hết nhịp
let next = null;       // lời mời sang hồ sơ kế tiếp, chỉ có khi hồ sơ đang mở vừa được quyết định
let queueAsks = 0;     // số lần đã hỏi con số đang chờ

function readCookie(name) {
  const found = document.cookie.split('; ').find((part) => part.startsWith(`${name}=`));
  return found ? decodeURIComponent(found.slice(name.length + 1)) : '';
}

/** Phần tử mới. Chuỗi luôn thành nút văn bản, không bao giờ thành HTML. */
function el(tag, props, ...children) {
  const node = Object.assign(document.createElement(tag), props);
  node.append(...children.filter((child) => child !== null && child !== undefined));
  return node;
}

function notice(text) {
  // role="alert": ghi lại cùng một câu là trình đọc màn hình đọc lại từ đầu
  if ($('notice').textContent !== (text ?? '')) $('notice').textContent = text ?? '';
  $('notice').hidden = !text;
}

/* ---------- Chỉ vẽ lại phần có thay đổi: chữ đang gõ, vùng đang chọn và tiêu điểm phải còn nguyên ---------- */

const drawn = new Map();

function part(name, data, draw) {
  const now = JSON.stringify(data, (key, value) => (typeof value === 'bigint' ? `${value}` : value)) ?? '';
  if (drawn.get(name) === now) return;
  drawn.set(name, now);
  draw(data);
}

/* ---------- Đổi màn hình ---------- */

function route() {
  const { screen, id, notice: message } = screenOf(location.hash.slice(1), canApprove());
  turn += 1;
  shown = next = null;
  drawn.clear();
  notice(message);
  $('submit-view').hidden = screen !== 'submit';
  $('queue-view').hidden = true;
  $('claim-view').hidden = true;
  $('journey').hidden = true;
  $('subject').hidden = screen !== 'claim';
  for (const name of ['submit', 'queue', 'claim']) {
    if (name === screen) $(`nav-${name}`).setAttribute('aria-current', 'page');
    else $(`nav-${name}`).removeAttribute('aria-current');
  }
  if (screen === 'queue') {
    openQueue(turn).catch((error) => cannotShow(error, 'danh sách này'));
    return;
  }
  if (screen === 'claim') {
    $('nav-claim').hidden = false;
    $('nav-claim').href = `#${id}`;
    openClaim(id, turn).catch((error) => cannotShow(error, 'hồ sơ này'));
  } else {
    openSubmit(turn);
  }
  if (canApprove()) askCount(turn);
}

/** Lỗi của trang, không phải của mạng. Đang vẽ dở thì phần còn lại vẫn là số tiền và nút duyệt của hồ sơ trước. */
function cannotShow(error, what) {
  console.error(error);
  $('queue-view').hidden = $('claim-view').hidden = $('journey').hidden = true;
  heading(`Không hiện được ${what}`, 'Tiền và quyết định của hồ sơ không bị ảnh hưởng.');
  notice(`Trang không hiện được ${what} vì dữ liệu khác dự kiến. Lỗi nằm trong bảng điều khiển của trình duyệt.`);
}

function heading(title, note) {
  $('headline').textContent = title;
  $('lead').textContent = note;
  document.title = `${title}, InsurBank`;
}

/* ---------- Hàng chờ duyệt ---------- */

async function readQueue() {
  const response = await api.get('/api/policy/v1/claims?status=AWAITING_REVIEW');
  if (!response.ok) throw new Error(await problemText(response));
  return response.json();
}

async function openQueue(mine) {
  heading('Đang mở hàng chờ duyệt', '');
  let queue = null;
  while (mine === turn) {
    if (!document.hidden) {   // thẻ bị ẩn thì nghỉ, hiện lại thì visibilitychange đánh thức
      let problem = null;
      try {
        queue = await readQueue();
      } catch (error) {
        problem = `${queue ? 'Danh sách có thể đã cũ' : 'Chưa mở được danh sách'}, trang đang tự thử lại. ${explain(error, 'Mất kết nối tới máy chủ')}.`;
      }
      if (mine !== turn) return;
      notice(problem);
      if (queue) showQueue(queue);   // lỗi thì danh sách cũ vẫn ở đó, thời gian chờ vẫn chạy
    }
    await pause(QUEUE_EVERY_MS);
  }
}

function showQueue(queue) {
  const now = Date.now();
  const view = queueView({ queue, me: me.subject, now });
  $('queue-view').hidden = false;
  showCount(view.count);
  part('headline', view.headline, (title) => heading(title, view.note));
  part('queue', [view.rows, view.own, view.more], drawQueue);
  // Thời gian đổi mỗi phút: chỉ thay chữ, không dựng lại dòng nào và không động tới tiêu đề mà trình đọc màn hình theo dõi
  $('lead').textContent = view.note;
  for (const cell of $('queue-view').querySelectorAll('time')) cell.textContent = ago(cell.dateTime, now);
}

function drawQueue([rows, own, more]) {
  const box = $('queue-view');
  const at = box.contains(document.activeElement) ? document.activeElement.hash : null;
  $('queue').replaceChildren(...rows.map(queueRow));
  $('own-queue').replaceChildren(...own.map(queueRow));
  $('own-title').hidden = !own.length;
  $('queue-more').textContent = more ?? '';
  if (at) (Array.from(box.querySelectorAll('a')).find((link) => link.hash === at) ?? $('headline')).focus({ preventScroll: true });
}

function queueRow({ id, amount, amountNote, reason, detail, createdAt, tone }) {
  return el('li', {}, el('a', { href: `#${id}`, className: tone },
    el('span', { className: 'offer' }, amount, amountNote && el('small', {}, amountNote)),
    el('span', { className: 'why' }, el('b', {}, reason), el('small', {}, detail)),
    el('time', { dateTime: createdAt })));
}

function showCount(count) {
  $('nav-queue').textContent = count ? `Chờ duyệt (${count})` : 'Chờ duyệt';
}

/**
 * Ở màn khác, con số trên thanh điều hướng chỉ là lời nhắc: không hỏi được thì để nguyên số cũ.
 * Có lần hỏi mới hơn thì câu trả lời này đã cũ, bỏ qua.
 */
async function askCount(mine) {
  const ask = ++queueAsks;
  const queue = await readQueue().catch(() => null);
  if (!queue || mine !== turn || ask !== queueAsks) return null;
  showCount(queue.decidable);
  return queue;
}

/* ---------- Xem hồ sơ ---------- */

async function openClaim(id, mine) {
  $('subject').textContent = `Hồ sơ ${id}`;
  heading('Đang mở hồ sơ', '');
  const current = () => mine === turn;
  const path = `/api/policy/v1/claims/${id}`;
  let ocr = { state: 'waiting', job: null };
  let ocrAt = -Infinity;

  while (current()) {
    let again = true;
    let answer = null;
    try {
      const response = await api.get(path);
      if (!current()) return;
      if (response.ok) {
        const claim = await response.json();
        const settled = ['ready', 'failed', 'purged', 'missing'].includes(ocr.state);
        const [payout, reading] = await Promise.all([
          claim.status === 'APPROVED' ? payoutOf(id) : null,
          settled || performance.now() - ocrAt < OCR_EVERY_MS ? null : readingOf(path),
        ]);
        if (!current()) return;
        if (reading) {
          ocr = reading;
          ocrAt = performance.now();
        }
        answer = { claim, payout };
      } else {
        const problem = await problemText(response);
        if (!current()) return;
        notice(problem);
        if (response.status === 404) {
          heading('Không có hồ sơ này', 'Kiểm tra lại mã, hoặc chọn một hồ sơ gần đây ở trang Nộp hồ sơ.');
          again = false;
        }
      }
    } catch (error) {
      if (!current()) return;
      notice(explain(error, 'Mất kết nối tới máy chủ, trang đang tự thử lại.'));
    }
    if (answer) {   // ngoài try: lỗi của trang không được báo thành lỗi mạng
      const view = claimView({ ...answer, ocr, me: me.subject, canApprove: canApprove(), now: Date.now() });
      notice(null);
      showClaim(view, ocr);
      again = view.live || ['waiting', 'unavailable'].includes(ocr.state);
    }
    if (!again) return;
    await pause(POLL_MS);
  }
}

async function payoutOf(id) {
  try {
    const response = await api.get(`/api/payment/v1/disbursements?claimId=${id}`, EXTRA_MS);
    if (!response.ok) return { error: await problemText(response) };
    return (await response.json()).items[0] ?? null;
  } catch (error) {
    return { error: error.message };
  }
}

async function readingOf(path) {
  try {
    const response = await api.get(`${path}/ocr`, EXTRA_MS);
    return ocrView(response.status, await response.json().catch(() => null));
  } catch {
    return ocrView(null, null);
  }
}

function showClaim(view, ocr) {
  const first = !shown;
  // Nút vừa còn đó mà giờ đã có kết quả: người này bấm, hay người khác bấm trước, thì cũng cần đường đi tiếp
  const decided = ['approve', 'rejectOnly'].includes(shown?.review.mode) && view.verdict;
  shown = view;
  $('claim-view').hidden = false;
  $('journey').hidden = false;
  part('subject', [view.id, view.subject, pairOf(view.id)], ([id, subject, pair]) => {
    $('subject').replaceChildren(`Hồ sơ ${id}, ${subject}`, ...(pair ? ['. Nộp cùng lúc với ', el('a', { href: `#${pair}` }, pair)] : []));
  });
  part('headline', [view.headline, view.note], ([title, note]) => heading(title, note));
  part('steps', view.steps, drawSteps);
  part('strand', view.ribbon.strandValue, (text) => { $('strand').textContent = text; });
  part('ribbon', view.ribbon, () => placeRibbon(first));
  part('invoice', [view.invoice, view.pending.invoice], drawInvoice);
  part('sums', [view.sums, view.pending.sums], drawSums);
  part('fraud', [view.fraud, view.bank], drawFraud);
  part('decision', [view.review, view.verdict, view.tone], () => drawDecision(view));
  showNext();
  if (decided) findNext(view, turn);
  part('technical', view.technical, (facts) => $('technical-facts').replaceChildren(...factRows(facts)));
  part('ocr', ocr.job, (job) => { $('technical-ocr').textContent = job ? JSON.stringify(safeOcr(job), null, 2) : 'Chưa có'; });
}

/** Mốc nằm ngang thì dải dừng đúng trên từng mốc; màn hình hẹp thì mốc xếp dọc nên dải chia theo tỷ lệ. */
function placeRibbon(jump) {
  if (!shown) return;
  const box = $('ribbon-box').getBoundingClientRect();
  const items = Array.from($('steps').children, (item) => item.getBoundingClientRect());
  const nodes = items[1].top > items[0].top
    ? [0.05, 0.24, 0.43, 0.68, 0.88].map((share) => share * box.width)
    : items.map((item) => item.left - box.left + 2);
  ribbon.show(shown.ribbon, nodes, { jump });
}

function drawSteps(steps) {
  $('steps').replaceChildren(...steps.map(({ name, value, detail, state }, index) => {
    const loss = value.startsWith('−') && state !== 'stop';
    const arrived = index === 4 && state === 'done';
    return el('li', { className: [state, loss && 'loss', arrived && 'arrived'].filter(Boolean).join(' ') },
      el('span', { className: 'name' }, name), el('span', { className: 'value' }, value),
      detail && el('span', { className: 'detail' }, detail));
  }));
}

const flag = (text) => text && el('span', { className: 'flag' }, text);
const marked = (text, on) => (on ? el('mark', {}, text) : text);

function drawInvoice([invoice, pending]) {
  const box = $('invoice');
  box.classList.toggle('blank', !invoice);
  $('invoice-check').textContent = invoice?.check ?? '';
  if (!invoice) {
    box.replaceChildren(el('h2', {}, 'Hóa đơn'), el('p', { className: 'ids' }, pending));
    return;
  }
  const row = (name, amount, note, className) => el('tr', { className },
    el('td', {}, name, flag(note)), el('td', {}, marked(amount, note)));
  box.replaceChildren(...[
    el('h2', {}, 'Hóa đơn'),
    invoice.seller && el('p', { className: 'seller' }, invoice.seller),
    invoice.ids && el('p', { className: 'ids' }, invoice.ids),
    ...invoice.flags.map(flag),
    el('table', {}, el('tbody', {},
      ...invoice.lines.map((line) => row(line.name, line.amount, line.flag, '')),
      invoice.tax && row('Thuế giá trị gia tăng', invoice.tax, null, ''),
      row('Tổng thanh toán', invoice.total.amount, invoice.total.flag, 'total'))),
    invoice.words && el('p', { className: 'words' }, invoice.words, flag(invoice.wordsFlag)),
    invoice.fine && el('p', { className: 'fine' }, marked(invoice.fine.text, invoice.fine.suspicious)),
    invoice.message && el('p', { className: 'message' }, invoice.message),
  ].filter(Boolean));
}

function drawSums([sums, pending]) {
  if (!sums) {
    $('sums').replaceChildren(el('h2', {}, 'Lý do'), el('p', {}, pending));
    return;
  }
  $('sums').replaceChildren(
    el('h2', {}, sums.title),
    ...sums.reasons.map((reason) => el('p', {}, reason)),
    ...(sums.rows.length ? [el('table', { className: 'sums' }, el('tbody', {}, ...sums.rows.map(({ name, note, amount, kind }) => el('tr', { className: kind },
      el('td', {}, name, note && el('small', {}, note)), el('td', {}, amount)))))] : []));
}

function drawFraud([fraud, bank]) {
  if (!fraud) {
    $('fraud').replaceChildren(...(bank ? [el('p', {}, bank)] : []));
    return;
  }
  const pin = el('div', { className: 'pin' }, el('b', {}, String(fraud.score)));
  pin.style.left = `${Math.min(98, Math.max(2, fraud.score))}%`;   // CSP cho đặt qua thuộc tính DOM, chỉ cấm style="" trong HTML
  $('fraud').replaceChildren(
    el('h2', {}, 'Mức nghi ngờ gian lận'),
    el('div', { className: 'scale' }, pin,
      el('div', { className: 'bar' }, el('span'), el('span'), el('span')),
      el('div', { className: 'legend' }, el('span', {}, 'Dưới 30: có thể tự duyệt'), el('span', {}, '30 đến 59: người duyệt xem'), el('span', {}, 'Từ 60: chỉ được từ chối'))),
    el('ul', { className: 'signals' }, ...fraud.signals.map((signal) => el('li', {},
      el('b', {}, signal.name), el('span', { className: 'points' }, signal.points), el('p', {}, signal.evidence)))),
    ...(bank ? [el('p', {}, bank)] : []));
}

const factRows = (facts) => facts.map(([label, value]) => el('div', {}, el('dt', {}, label), el('dd', {}, value)));

/* ---------- Duyệt ---------- */

/**
 * Hỏi xem còn hồ sơ nào chờ, sau khi quyết định đã xong. Không hỏi được thì thôi, không báo lỗi.
 * Trang không tự chuyển: người duyệt cần thấy tiền của hồ sơ vừa rồi đi tới đâu.
 */
async function findNext({ id, decidedBy }, mine) {
  const offer = (queue) => {
    next = nextView({ queue, me: me.subject, current: id, decidedBy });
    showNext();
  };
  offer(null);   // người khác quyết định trước thì nói ngay, không đợi danh sách
  const queue = await askCount(mine);
  if (queue) offer(queue);
}

/** Phần riêng, vì cột quyết định còn vẽ lại khi tiền tới nơi và không được cuốn theo link đang có tiêu điểm. */
function showNext() {
  part('next', next, (found) => $('next').replaceChildren(
    ...(found ? [found.text, ' '] : []), ...(found?.id ? [el('a', { href: `#${found.id}` }, 'Mở hồ sơ kế tiếp')] : [])));
}

function drawDecision({ id, review, verdict, tone }) {
  const box = $('decision-body');
  const typing = box.contains(document.activeElement);
  $('decision').className = `decision ${tone === 'work' && verdict ? 'work-tone' : tone}`;
  if (verdict) {
    box.replaceChildren(...[
      el('h2', {}, verdict.title),
      verdict.amount && el('p', { className: 'amount' }, verdict.amount),
      verdict.text && el('p', {}, verdict.text),
      verdict.facts.length && el('dl', { className: 'facts' }, ...factRows(verdict.facts)),
    ].filter(Boolean));
    if (typing) $('headline').focus({ preventScroll: true });
    return;
  }

  const note = el('textarea', { id: 'review-note', rows: 2, maxLength: 500 });
  const reject = el('button', { type: 'button', className: 'no', id: 'reject' }, 'Từ chối hồ sơ');
  const result = el('p', { className: 'error', id: 'review-result', role: 'alert' });
  const form = el('form', { noValidate: true });
  let approve = null;
  let amount = null;
  // Khóa khi đang gửi, và trong giây đầu: bấm đúp một dòng của hàng chờ thì cú thứ hai rơi đúng nút vừa hiện ra
  let held = true;
  const gate = () => {
    reject.disabled = held;
    if (approve) approve.disabled = held || reviewAmount(amount.value, review).amount === null;
  };
  const hold = (on) => {
    held = on;
    gate();
  };

  const send = async (decision) => {
    const chosen = decision === 'APPROVE' ? reviewAmount(amount.value, review) : null;
    if (chosen?.error) {
      amount.focus();
      return;
    }
    const body = JSON.stringify({
      decision, note: note.value.trim() || null,
      ...(chosen && { approvedAmount: { amount: String(chosen.amount / 100n), currency: 'VND' } }),
    });
    const signature = `${id} ${body}`;
    hold(true);
    result.textContent = '';
    try {
      const response = await api.post(`/api/policy/v1/claims/${id}/review`, {
        body, headers: { 'Content-Type': 'application/json' }, key: keys.keyFor(signature),
      });
      if (response.status === 409) nudge?.();   // người khác quyết định trước: hiện kết quả ngay
      if (!response.ok) throw new Error(await problemText(response));
      keys.settle(signature);
      if (shown?.id !== id) return;
      // Nút nằm dưới màn hình đầu: đưa dải tiền vào tầm nhìn để thấy kết quả
      $('headline').focus({ preventScroll: true });
      scrollTo({ top: 0, behavior: matchMedia('(prefers-reduced-motion: reduce)').matches ? 'auto' : 'smooth' });
      nudge?.();
    } catch (error) {
      result.textContent = explain(error, 'Mất kết nối. Bấm lại để gửi tiếp, hệ thống không ghi hai lần.');
      hold(false);
    }
  };

  if (review.mode === 'approve') {
    amount = el('input', { id: 'review-amount', inputMode: 'numeric', autocomplete: 'off' });
    amount.value = review.suggested === null ? '' : digits(review.suggested);
    approve = el('button', { type: 'submit', className: 'go', id: 'approve' });
    const problem = el('p', { className: 'error', id: 'amount-error' });
    amount.setAttribute('aria-describedby', 'amount-hint amount-error');
    const check = () => {
      const { amount: value, error } = reviewAmount(amount.value, review);
      const untouched = !amount.value.trim();
      problem.textContent = error && !untouched ? error : '';
      amount.setAttribute('aria-invalid', String(Boolean(error) && !untouched));
      gate();
      approve.textContent = value === null ? 'Duyệt chi' : `Duyệt chi ${vnd(value)}`;
    };
    amount.addEventListener('input', check);
    // Chỉ chấm lại hàng nghìn khi rời ô: sửa lúc đang gõ làm nhảy con trỏ
    amount.addEventListener('change', () => {
      const { amount: value } = reviewAmount(amount.value, review);
      if (value !== null && amount.value.trim()) amount.value = digits(value);
    });
    check();
    form.append(
      el('label', {}, 'Số tiền chi (₫)', amount), problem,
      el('p', { className: 'hint', id: 'amount-hint' }, `${review.suggested === null ? 'AI không đề xuất số nào' : `AI đề xuất ${vnd(review.suggested)}`}. Bạn được duyệt tối đa ${vnd(review.cap)}, là phần thuộc phạm vi bảo hiểm.`));
  } else {
    form.append(el('p', {}, review.message), ...(review.duplicateOf ? [el('p', {}, 'Hồ sơ đã được duyệt chi: ', el('a', { href: `#${review.duplicateOf}` }, review.duplicateOf))] : []));
  }
  form.append(el('label', {}, 'Ghi chú', note), ...(approve ? [approve] : []), reject, result);
  form.addEventListener('submit', (event) => {
    event.preventDefault();
    if (approve && !approve.disabled) send('APPROVE');
  });
  reject.addEventListener('click', () => send('REJECT'));
  box.replaceChildren(el('h2', {}, 'Quyết định của bạn'), form);
  gate();
  setTimeout(() => hold(false), HOLD_MS);
}

const digits = (cents) => vnd(cents).replace('\u00a0₫', '');

/* ---------- Nộp hồ sơ ---------- */

async function openSubmit(mine) {
  heading('Nộp hồ sơ bồi thường', 'AI đọc ảnh, hệ thống tính số tiền. Nộp xong bạn theo dõi được từng bước.');
  const items = recentClaims();
  drawRecent(items, {});
  const statuses = {};
  for (const { claimId } of items) {
    try {
      const response = await api.get(`/api/policy/v1/claims/${encodeURIComponent(claimId)}`);
      if (mine !== turn) return;
      if (response.ok) statuses[claimId] = claimStatus(await response.json());
      else if (response.status === 404) statuses[claimId] = { text: 'Không còn', tone: 'work' };
    } catch {
      return;   // mất kết nối: danh sách vẫn mở được, chỉ thiếu trạng thái
    }
    if (mine !== turn) return;
    drawRecent(items, statuses);
  }
}

function fillCase() {
  const demo = DEMO_CASES.find((item) => item.id === $('demo-case').value);
  $('policy-id').value = demo.policyId;
  $('benefit').value = demo.benefit;
  $('event-date').value = demo.eventDate;
  $('case-note').textContent = demo.note;
  $('case-note').hidden = !demo.note;
  $('image').value = '';   // ảnh của ca trước mà nộp nhầm vào hợp đồng này thì có thể dùng mất hạn mức
  const names = (demo.images ?? [demo.id]).map((id) => `golden-${id}.png`);
  $('image-hint').textContent = demo.id === 'CUSTOM' ? '' : `Ảnh của ca này: ${DEMO_PNG_DIR}${names.join(' và ')}`;
  $('alcohol').value = demo.incident?.alcohol ?? '';
  for (const id of ['declared-date', 'licence-valid', 'garage-partner', 'pre-repair']) $(id).value = '';
  $('submit-result').replaceChildren();
  benefitChanged();
  previewImages();
}

function benefitChanged() {
  const benefit = $('benefit').value;
  $('incident').hidden = benefit !== 'MOTOR';
  $('event-label').textContent = EVENT_LABEL[benefit];
}

function previewImages() {
  for (const image of $('photo-preview').children) URL.revokeObjectURL(image.src);
  const files = Array.from($('image').files);
  $('photo-preview').replaceChildren(...files.slice(0, 2).map((file) => el('img', { src: URL.createObjectURL(file), alt: `Ảnh đã chọn: ${file.name}` })));
  $('photo-preview').hidden = !files.length;
  $('photo-empty').hidden = files.length > 0;
}

function incidentJson() {
  if ($('benefit').value !== 'MOTOR') return null;
  const facts = {};
  const alcohol = $('alcohol').value.trim().replace(',', '.');
  if (alcohol) facts.alcoholMgPerL = Number(alcohol);
  if ($('declared-date').value) facts.declaredDate = $('declared-date').value;
  const answers = { driverLicenceValid: 'licence-valid', garageIsPartner: 'garage-partner', preRepairSurvey: 'pre-repair' };
  for (const [field, id] of Object.entries(answers)) if ($(id).value) facts[field] = $(id).value === 'true';
  return Object.keys(facts).length ? JSON.stringify(facts) : null;
}

/** Một ảnh thì mọi hồ sơ của lần bấm dùng chung (demo trùng hóa đơn); hai ảnh thì mỗi hồ sơ một ảnh (demo hạn mức). */
function formProblem(images, count) {
  if (!images.length) return 'Chọn ảnh hóa đơn trước khi nộp';
  if (images.length > 2) return 'Chọn tối đa hai ảnh';
  if (images.length > count) return 'Nộp một hồ sơ thì chỉ chọn một ảnh. Muốn nộp cả hai, bấm "Nộp đồng thời 2 hồ sơ"';
  if (images.some((image) => image.size > MAX_IMAGE_BYTES)) return 'Ảnh lớn hơn 5 MB, hãy chọn ảnh nhỏ hơn';
  if (!UUID.test($('policy-id').value.trim())) return 'Mã hợp đồng phải có dạng 0193f000-0000-7000-8000-000000000108';
  if (!$('event-date').value) return `Chọn ${EVENT_LABEL[$('benefit').value].toLowerCase()}`;
  if ($('benefit').value === 'MOTOR' && !/^(\d+([.,]\d+)?)?$/.test($('alcohol').value.trim())) return 'Nồng độ cồn là một số, VD 0,3';
  return null;
}

async function submitOne(image, index) {
  const fields = { policyId: $('policy-id').value.trim(), benefit: $('benefit').value, eventDate: $('event-date').value, incident: incidentJson() };
  const body = new FormData();
  body.append('image', image);
  for (const [name, value] of Object.entries(fields)) if (value) body.append(name, value);
  const signature = JSON.stringify([index, fields, image.name, image.size, image.lastModified]);
  try {
    const response = await api.post('/api/policy/v1/claims', { body, key: keys.keyFor(signature) });
    return response.status === 202 ? { claimId: (await response.json()).claimId, signature } : { error: await problemText(response) };
  } catch (error) {
    return { error: explain(error, 'Mất kết nối. Bấm nộp lại, hệ thống không tạo hồ sơ thứ hai.') };
  }
}

async function submit(count) {
  const result = $('submit-result');
  const images = Array.from($('image').files);
  const problem = formProblem(images, count);
  if (problem) {
    result.replaceChildren(el('p', { className: 'error' }, problem));
    return;
  }
  const label = $('demo-case').value;
  const mine = turn;
  $('submit-one').disabled = $('submit-two').disabled = true;
  result.replaceChildren(el('p', {}, count > 1 ? `Đang nộp ${count} hồ sơ cùng lúc` : 'Đang nộp hồ sơ'));
  const outcomes = await Promise.all(Array.from({ length: count }, (_, index) => submitOne(images[index] ?? images[0], index)));
  $('submit-one').disabled = $('submit-two').disabled = false;

  const accepted = outcomes.filter((outcome) => outcome.claimId).map((outcome) => outcome.claimId);
  accepted.forEach((claimId, index) => remember({ claimId, label, pair: accepted[1 - index] }));
  if (accepted.length === count) {
    // Bỏ khóa khi mọi hồ sơ của lần bấm đã được nhận. Bỏ sớm hơn thì bấm lại để gửi nốt sẽ nộp thêm hồ sơ đã nhận.
    for (const { signature } of outcomes) keys.settle(signature);
    result.replaceChildren();
    if (mine === turn) location.hash = accepted[0];   // đã mở hồ sơ khác trong lúc chờ thì để yên
    return;
  }
  drawRecent(recentClaims(), {});
  result.replaceChildren(
    ...outcomes.filter((outcome) => outcome.error).map((outcome) => el('p', { className: 'error' }, outcome.error)),
    ...accepted.map((claimId) => el('p', {}, 'Đã nhận ', el('a', { href: `#${claimId}` }, claimId))));
}

/* ---------- Hồ sơ gần đây: localStorage của trình duyệt, nên người duyệt đăng nhập sau vẫn thấy ---------- */

function recentClaims() {
  try {
    const items = JSON.parse(localStorage.getItem(RECENT_KEY) ?? '[]');
    return Array.isArray(items) ? items.filter((item) => CLAIM_ID.test(item?.claimId)).slice(0, RECENT_MAX) : [];
  } catch {
    return [];   // trình duyệt chặn lưu trữ hoặc dữ liệu hỏng: mất danh sách, không hỏng trang
  }
}

function remember(entry) {
  const items = [{ ...entry, at: new Date().toISOString() }, ...recentClaims().filter((item) => item.claimId !== entry.claimId)];
  try {
    localStorage.setItem(RECENT_KEY, JSON.stringify(items.slice(0, RECENT_MAX)));
  } catch { /* như trên */ }
}

const pairOf = (id) => recentClaims().find((item) => item.claimId === id && CLAIM_ID.test(item.pair))?.pair ?? null;

function drawRecent(items, statuses) {
  const caseName = (label) => DEMO_CASES.find((demo) => demo.id === label && demo.id !== 'CUSTOM')?.label;
  const at = (iso) => {
    const time = new Date(iso);
    return Number.isNaN(time.getTime()) ? null
      : `nộp ${time.toLocaleTimeString('vi-VN', { hour: '2-digit', minute: '2-digit' })} ngày ${time.getDate()}/${time.getMonth() + 1}`;
  };
  $('recent').replaceChildren(...(items.length ? items.map(({ claimId, label, at: iso }) => el('li', {}, el('a', { href: `#${claimId}` },
    el('b', {}, claimId),
    el('span', { className: `status ${statuses[claimId]?.tone ?? ''}` }, statuses[claimId]?.text ?? ''),
    el('small', {}, [caseName(label), at(iso)].filter(Boolean).join(', '))))) : [el('li', { className: 'hint' }, 'Chưa có hồ sơ nào. Nộp một hồ sơ, nó sẽ hiện ở đây.')]));
}

/* ---------- Khởi động ---------- */

async function start() {
  $('demo-case').replaceChildren(...DEMO_CASES.map(({ id, label }) => el('option', { value: id }, label)));
  $('demo-case').addEventListener('change', fillCase);
  $('benefit').addEventListener('change', benefitChanged);
  $('image').addEventListener('change', previewImages);
  $('submit-form').addEventListener('submit', (event) => {
    event.preventDefault();
    submit(1);
  });
  $('submit-two').addEventListener('click', () => submit(2));
  $('open-form').addEventListener('submit', (event) => {
    event.preventDefault();
    location.hash = $('open-id').value.trim().toUpperCase();
  });
  // Đăng xuất là POST thường để trình duyệt đi theo chuyển hướng sang Keycloak: CSRF token nằm trong trường ẩn
  $('logout-form').addEventListener('submit', () => { $('logout-csrf').value = readCookie('XSRF-TOKEN'); });
  fillCase();

  const response = await api.get('/api/me');
  if (!response.ok) throw new Error(await problemText(response));
  me = await response.json();
  $('who').textContent = `${me.username}, ${canApprove() ? 'người duyệt' : 'người nộp'}`;
  $('nav-queue').hidden = !canApprove();

  new ResizeObserver(() => placeRibbon(true)).observe($('ribbon-box'));
  addEventListener('hashchange', () => {
    route();
    // Link vừa bấm đã ẩn cùng màn cũ: không đưa tiêu điểm đi thì người dùng bàn phím phải Tab lại từ đầu trang
    $('headline').focus({ preventScroll: true });
    scrollTo(0, 0);
  });
  document.addEventListener('visibilitychange', () => { if (!document.hidden) nudge?.(); });
  route();
}

start().catch((error) => {
  heading('Chưa mở được trang', 'Tải lại trang để thử lần nữa.');
  notice(explain(error, 'Mất kết nối tới máy chủ.'));
});
