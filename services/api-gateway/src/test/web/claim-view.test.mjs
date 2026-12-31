import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { all } from './fixtures.mjs';
import { claimStatus, claimView, ocrView, reviewAmount, safeOcr, signalName } from '../../main/resources/static/claim-view.js';

const REVIEWER = '5d1f0c7e-3a52-4b0e-9c41-0b7a6e2f1a02';
const OFFICER = '5d1f0c7e-3a52-4b0e-9c41-0b7a6e2f1a01';

/** Hồ sơ mẫu như trang nhận được: OCR đi qua ocrView, người xem là người duyệt nếu không nói khác. */
function view(name, viewer = {}) {
  const { claim, ocr, payout } = all[name];
  return claimView({ claim, ocr: ocrView(ocr.status === 410 ? 410 : 200, ocr), payout, canApprove: true, me: REVIEWER, ...viewer });
}
const step = (name, index, viewer) => { const s = view(name, viewer).steps[index]; return [s.value, s.detail, s.state]; };
/** Số tiền trong câu dùng khoảng trắng không ngắt trước ₫; test viết khoảng trắng thường cho dễ đọc. */
const plain = (text) => text.replaceAll('\u00a0', ' ');
const json = (value) => JSON.stringify(value, (key, v) => (typeof v === 'bigint' ? `${v}n` : v));

/* Mỗi dòng của bảng 6.1 trong thiết kế: tiêu đề, quyền của người duyệt, còn phải hỏi API không. */
for (const [name, headline, mode, live] of [
  ['e3Reading', 'AI đang đọc ảnh hóa đơn', 'none', true],
  ['e3ReadButPending', 'AI đang đối chiếu với điều khoản hợp đồng', 'none', true],
  ['e3Assessing', 'AI đang đối chiếu với điều khoản hợp đồng', 'none', true],
  ['e3Awaiting', 'Đề xuất chi 960.000 ₫, chờ bạn quyết định', 'approve', true],
  ['h5Awaiting', 'Cần bạn xác định số tiền, tối đa 55.200.000 ₫', 'approve', true],
  ['e3Duplicate', 'Hóa đơn này đã được duyệt chi ở hồ sơ khác', 'rejectOnly', true],
  ['h4Awaiting', 'Hồ sơ này không duyệt được', 'rejectOnly', true],
  ['e3Blurred', 'Chưa đủ căn cứ để chi', 'rejectOnly', true],
  ['e3AuditUnavailable', 'Chưa đủ căn cứ để chi', 'rejectOnly', true],
  ['e3Paying', 'Đã duyệt 960.000 ₫, đang chuyển tiền', 'none', true],
  ['e3', 'Đã chi 960.000 ₫ vào tài khoản khách', 'none', false],
  ['e3Unknown', 'Đang hỏi lại ngân hàng về khoản 960.000 ₫', 'none', true],
  ['e3PayoutFailed', 'Đã duyệt nhưng chưa chi được 960.000 ₫', 'none', false],
  ['e3NeverReceived', 'Đã duyệt nhưng chưa chi được 960.000 ₫', 'none', false],
  ['m4', 'Từ chối vì tài xế có nồng độ cồn', 'none', false],
  ['m4AnnualLimit', 'Không được chi theo điều khoản hợp đồng', 'none', false],
  ['e3ReviewerRejected', 'Người duyệt đã từ chối hồ sơ này', 'none', false],
  ['h4', 'Người duyệt đã từ chối hồ sơ này', 'none', false],
  ['e3LimitExhausted', 'Không chi được vì đã hết hạn mức năm', 'none', false],
  ['e3Failed', 'Không xử lý được hồ sơ này', 'none', false],
  ['e3NoRules', 'Không xử lý được hồ sơ này', 'none', false],
]) {
  test(`${name}: "${headline}"`, () => {
    const v = view(name);
    assert.equal(plain(v.headline), headline);
    assert.equal(v.review.mode, mode);
    assert.equal(v.live, live);
  });
}

test('hồ sơ nào cũng có đúng năm mốc, mỗi mốc có tên và giá trị', () => {
  for (const name of Object.keys(all)) {
    const { steps } = view(name);
    assert.deepEqual(steps.map((s) => s.name), ['Hóa đơn', 'Đọc ảnh', 'Thẩm định', 'Chốt tiền', 'Khách nhận'], name);
    for (const s of steps) {
      assert.ok(s.value, name);
      assert.match(s.state, /^(done|now|stop|next)$/, name);
    }
  }
});

test('E3 chờ duyệt: năm mốc kể đúng đường đi của tiền', () => {
  assert.deepEqual(view('e3Awaiting').steps.map((s) => [s.value, s.detail, s.state]), [
    ['1.200.000', null, 'done'],
    ['4 dòng', 'cộng khớp tổng tiền', 'done'],
    ['−240.000', 'khách tự trả', 'done'],
    ['Chờ bạn', null, 'now'],
    ['chưa có', null, 'next'],
  ]);
});

test('mốc Đọc ảnh và Thẩm định của các ca khác', () => {
  assert.deepEqual(step('e3Reading', 0), ['Đã nhận ảnh', null, 'done']);
  assert.deepEqual(step('e3Reading', 1), ['Đang đọc', null, 'now']);
  assert.deepEqual(step('e3Reading', 2), ['chưa tới', null, 'next']);
  assert.deepEqual(step('e3ReadButPending', 0), ['1.200.000', null, 'done']);
  assert.deepEqual(step('e3ReadButPending', 2), ['Đang xét', null, 'now']);
  assert.deepEqual(step('h4Awaiting', 1), ['−30.000.000', 'không khớp các dòng', 'done']);
  assert.deepEqual(step('h4Awaiting', 2), ['70 điểm', 'nghi ngờ gian lận', 'stop']);
  assert.deepEqual(step('m4', 2), ['−12.600.000', 'tài xế có nồng độ cồn', 'stop']);
  assert.deepEqual(step('h5Awaiting', 2), ['45 điểm', 'nghi ngờ gian lận', 'done']);
  assert.deepEqual(step('e3Blurred', 0), ['chưa đọc được', null, 'stop']);
  assert.deepEqual(step('e3Failed', 1), ['Không đọc được', null, 'stop']);
  assert.deepEqual(step('e3Purged', 1), ['Đã đọc', null, 'done']);
});

test('mốc Chốt tiền nói ai chốt và chênh bao nhiêu so với đề xuất', () => {
  assert.deepEqual(step('e3', 3), ['960.000', 'đúng số AI đề xuất', 'done']);
  assert.deepEqual(step('e3ReviewerLower', 3), ['900.000', 'thấp hơn đề xuất 60.000', 'done']);
  assert.deepEqual(step('e3ReviewerHigher', 3), ['1.100.000', 'cao hơn đề xuất 140.000', 'done']);
  assert.deepEqual(step('e3LimitCut', 3), ['700.000', 'hạn mức chỉ còn chừng đó', 'done']);
  assert.deepEqual(step('e3AutoApproved', 3), ['960.000', 'hệ thống tự duyệt', 'done']);
  assert.deepEqual(step('h5', 3), ['55.200.000', 'người duyệt xác định', 'done']);
  assert.deepEqual(step('h4Awaiting', 3), ['Đã khóa', 'chỉ được từ chối', 'stop']);
  assert.deepEqual(step('m4', 3), ['Không chi', 'theo điều khoản', 'stop']);
  assert.deepEqual(step('e3ReviewerRejected', 3), ['Không chi', 'người duyệt từ chối', 'stop']);
  assert.deepEqual(step('e3LimitExhausted', 3), ['Không chi', 'đã hết hạn mức năm', 'stop']);
});

test('mốc Khách nhận theo lệnh chi, không đoán khi Payment không trả lời', () => {
  assert.deepEqual(step('e3', 4), ['+960.000', null, 'done']);
  assert.deepEqual(step('e3Paying', 4), ['Đang chuyển', null, 'now']);
  assert.deepEqual(step('e3Unknown', 4), ['Chưa rõ', 'đang hỏi ngân hàng', 'now']);
  assert.deepEqual(step('e3PayoutFailed', 4), ['Chưa chi được', 'tài khoản nhận bị khóa', 'stop']);
  assert.deepEqual(step('e3PayoutUnavailable', 4), ['Chưa hỏi được', null, 'now']);
  assert.deepEqual(step('m4', 4), ['0', null, 'next']);
});

test('lúc đọc ảnh có ghi đã chờ mấy phút, không đếm từng giây', () => {
  const { claim } = all.e3Reading;
  const after = (ms) => step('e3Reading', 1, { now: Date.parse(claim.createdAt) + ms })[1];
  assert.equal(after(30_000), null);
  assert.equal(after(4 * 60_000 + 12_000), 'đã 4 phút');
  assert.equal(after(125 * 60_000), 'đã 2 giờ 5 phút');
  assert.equal(after(-5_000), null, 'đồng hồ máy chậm hơn máy chủ');
});

test('dải tiền dừng ở bước hiện tại và chỉ chuyển động khi hệ thống đang làm việc', () => {
  const at = (name) => { const { reach, active, gate } = view(name).ribbon; return [Math.floor(reach), active, gate]; };
  assert.deepEqual(at('e3Reading'), [1, true, 'none']);
  assert.deepEqual(at('e3Assessing'), [2, true, 'none']);
  assert.deepEqual(at('e3Awaiting'), [3, false, 'wait']);
  assert.deepEqual(at('h4Awaiting'), [3, false, 'closed']);
  assert.deepEqual(at('e3Paying'), [3, true, 'open']);
  assert.deepEqual(at('e3Unknown'), [3, true, 'open']);
  assert.deepEqual(at('e3PayoutFailed'), [3, false, 'open']);
  assert.deepEqual(at('e3'), [4, false, 'open']);
  assert.deepEqual(at('m4'), [2, false, 'none']);
  assert.deepEqual(at('e3ReviewerRejected'), [3, false, 'closed']);
  assert.deepEqual(at('e3Failed'), [1, false, 'none']);
});

test('dòng dưới dải nói mỗi sợi là bao nhiêu tiền', () => {
  assert.equal(plain(view('e3Awaiting').ribbon.strandValue), 'Mỗi sợi ứng với 30.000 ₫ trên hóa đơn.');
  assert.match(view('e3Reading').ribbon.strandValue, /AI đọc xong thì mới biết số tiền/);
  assert.deepEqual(view('e3Awaiting').ribbon.cuts, [{ node: 2, count: 8 }]);
  assert.equal(view('e3Awaiting').ribbon.seed, all.e3Awaiting.claim.claimId);
});

test('dòng chủ đề ghi việc gì, ngày nào, ở đâu', () => {
  assert.equal(view('e3Awaiting').subject, 'khám ngoại trú ngày 12/11/2026 tại Phòng khám Đa khoa Lam Hà');
  assert.equal(view('h4').subject, 'nhập viện ngày 11/10/2026 tại Bệnh viện Binh Tâm');
  assert.equal(view('m4').subject, 'tai nạn xe ngày 02/11/2026, sửa tại Garage Ô tô Tân Thịnh Phát');
  assert.equal(view('e3Reading').subject, 'khám ngoại trú ngày 12/11/2026');
});

test('ghi chú nói vì sao hồ sơ phải qua người duyệt', () => {
  assert.match(view('e3Awaiting').note, /câu ra lệnh cho AI/);
  assert.match(view('h5Awaiting').note, /45 trên 100/);
  assert.match(view('h4Awaiting').note, /70 trên 100.*từ 60/i);
  assert.match(view('e3Blurred').note, /Không đọc chắc được số tiền trên ảnh/);
  assert.match(view('e3AuditUnavailable').note, /LLM quá 90 giây/);

  const quiet = structuredClone(all.e3Awaiting);
  quiet.claim.assessment.report.fraud = { score: 0, routing: 'AUTO', signals: [] };
  quiet.claim.assessment.fraudScore = 0;
  const note = (change) => {
    const x = structuredClone(quiet);
    change(x.claim);
    return claimView({ ...x, ocr: ocrView(200, x.ocr), canApprove: true, me: REVIEWER }).note;
  };
  assert.match(note((c) => { c.behaviorStatus = 'UNAVAILABLE'; }), /dữ liệu tài khoản từ ngân hàng/);
  assert.match(note((c) => { c.invoice.check = 'UNVERIFIED'; }), /hóa đơn điện tử/);
  assert.match(note(() => {}), /cần người duyệt/i);
});

test('hồ sơ tự duyệt ghi rõ là hệ thống tự duyệt', () => {
  assert.match(view('e3AutoApproved').note, /Hệ thống tự duyệt/);
  assert.doesNotMatch(view('e3').note, /tự duyệt/);
});

test('có lần dịch vụ không trả lời thì nói chuyện đã xảy ra, không nói đang lỗi', () => {
  assert.match(view('e3Retried').note, /Có 1 lần dịch vụ không trả lời, hệ thống đã tự thử lại/);
  assert.doesNotMatch(view('e3Assessing').note, /không trả lời/);
});

test('mất phản hồi của ngân hàng: nói rõ hệ thống không tự chi lại', () => {
  assert.match(view('e3Unknown').note, /không tự chi lại/);
});

test('Payment không trả lời: chưa hỏi được, không được nói là chưa chi hay chi lỗi', () => {
  const v = view('e3PayoutUnavailable');
  assert.match(v.note, /chưa hỏi được lệnh chi/i);
  assert.doesNotMatch(v.headline + v.note, /chưa chi|không chi|thất bại/i);
  assert.equal(v.live, true);
});

test('lỗi không phải do đọc ảnh thì dải dừng ở Thẩm định và có hướng dẫn', () => {
  const x = structuredClone(all.e3Assessing);
  Object.assign(x.claim, { status: 'FAILED', failureCode: 'AI_UNAVAILABLE', nextAttemptAt: null });
  const v = claimView({ ...x, ocr: ocrView(200, x.ocr), canApprove: true, me: REVIEWER });
  assert.deepEqual([v.steps[1].state, v.steps[2].value, v.steps[2].state], ['done', 'Không xét được', 'stop']);
  assert.match(v.note, /nộp lại/i);
  assert.match(view('e3Failed').note, /chụp lại/i);
});

/** Hồ sơ hỏng vì mã này, AI chưa có kết quả đọc. */
function failedWith(failureCode) {
  const x = structuredClone(all.e3Failed);
  Object.assign(x.claim, { failureCode });
  return claimView({ ...x, ocr: ocrView(200, x.ocr), canApprove: true, me: REVIEWER });
}

test('chỉ bảo chụp lại khi lỗi nằm ở ảnh; dịch vụ hỏng thì không đổ cho người nộp', () => {
  assert.match(failedWith('OCR_EXTRACTION_UNPARSEABLE').note, /chụp lại/i);
  for (const code of ['OCR_EXTRACTORS_UNAVAILABLE', 'OCR_ATTEMPTS_EXHAUSTED', 'OCR_PROCESSING_ERROR', 'OCR_JOB_NOT_FOUND', 'OCR_FAILED']) {
    const v = failedWith(code);
    assert.doesNotMatch(v.note, /chụp lại/i, code);
    assert.match(v.note, /không phải do ảnh.*nộp lại/i, code);
  }
});

test('hợp đồng chưa có quy tắc bồi thường: không bảo nộp lại, vì nộp lại vẫn hỏng', () => {
  const { note, verdict } = view('e3NoRules');
  assert.match(note, /quy tắc bồi thường/i);
  assert.doesNotMatch(note + verdict.text, /hãy nộp lại|nộp lại để/i);
});

test('hồ sơ hỏng và lệnh chi hỏng đều hiện mã lỗi ngay trên trang, không giấu trong phần kỹ thuật', () => {
  assert.deepEqual(view('e3Failed').verdict.facts, [['Mã lỗi', 'OCR_EXTRACTION_UNPARSEABLE']]);
  assert.deepEqual(view('e3PayoutFailed').verdict.facts.at(-1), ['Mã lỗi lệnh chi', 'ACCOUNT_BLOCKED']);
});

test('dịch vụ hỏng trước khi đọc xong ảnh: không nói là đã đọc', () => {
  assert.notEqual(failedWith('AI_UNAVAILABLE').steps[1].value, 'Đã đọc');
});

test('lệnh chi hỏng: chỉ nói ngân hàng từ chối khi ngân hàng đã trả lời', () => {
  assert.match(view('e3PayoutFailed').note, /Ngân hàng từ chối: tài khoản nhận bị khóa/);
  const lost = view('e3NeverReceived');
  assert.doesNotMatch(lost.note, /từ chối/i);
  assert.match(lost.note, /không tới được ngân hàng.*chưa nhận được/i);
  assert.equal(lost.steps[4].detail, 'lệnh không tới ngân hàng');
  for (const failureCode of ['INSTRUCTION_EXPIRED', 'CURRENCY_MISMATCH']) {
    const x = structuredClone(all.e3PayoutFailed);
    x.payout.failureCode = failureCode;
    assert.doesNotMatch(claimView({ ...x, ocr: ocrView(200, x.ocr), canApprove: true, me: REVIEWER }).note, /[A-Z]{3,}_/, failureCode);
  }
});

test('hóa đơn trùng: hồ sơ kia mới được duyệt chi, chưa chắc tiền đã tới, nên không nói đã nhận tiền', () => {
  const v = view('e3Duplicate');
  assert.doesNotMatch(json([v.headline, v.note, v.review.message, v.sums]), /đã nhận tiền|đã được chi/i);
});

test('chỉ nói cộng khớp khi các dòng và thuế thật sự cộng ra tổng', () => {
  const detail = (name, change) => {
    const x = structuredClone(all[name]);
    change?.(x.ocr.result.extraction);
    return claimView({ ...x, ocr: ocrView(200, x.ocr), canApprove: true, me: REVIEWER }).steps[1].detail;
  };
  assert.equal(detail('e3'), 'cộng khớp tổng tiền');
  assert.equal(detail('m4'), 'cộng khớp tổng tiền');   // 11.454.545 tiền hàng và 1.145.455 thuế
  assert.equal(detail('e3', (x) => { x.vat_amount = null; }), 'cộng khớp tổng tiền');   // KCT: không có thuế để đọc
  // AI Service chỉ so tổng khi đọc được cộng tiền hàng: thiếu nó thì không có phát hiện nào, dù tổng sai
  assert.equal(detail('e3', (x) => { x.subtotal = null; x.total_amount = '9200000'; }), 'không khớp tổng tiền');
  for (const unread of [(x) => { x.total_amount = null; }, (x) => { x.line_items[1].amount = null; }]) {
    assert.equal(detail('e3', unread), 'chưa kiểm được tổng');
  }
  assert.equal(detail('m4', (x) => { x.vat_amount = null; }), 'chưa kiểm được tổng');
});

/* ---------- Ai được bấm nút ---------- */

test('người không có quyền duyệt: tiêu đề không giao việc cho họ, không có nút', () => {
  const officer = { canApprove: false, me: 'người-khác' };
  assert.equal(plain(view('e3Awaiting', officer).headline), 'Đề xuất chi 960.000 ₫, chờ người duyệt');
  assert.equal(plain(view('h5Awaiting', officer).headline), 'Cần người duyệt xác định số tiền, tối đa 55.200.000 ₫');
  assert.equal(view('e3Awaiting', officer).steps[3].value, 'Chờ người duyệt');
  for (const name of ['e3Awaiting', 'h5Awaiting', 'h4Awaiting', 'e3Duplicate', 'e3Blurred']) {
    assert.equal(view(name, officer).review.mode, 'waiting', name);
  }
});

test('người nộp có quyền duyệt cũng không quyết định được hồ sơ của mình (ADR-0022)', () => {
  const own = { canApprove: true, me: OFFICER };
  for (const name of ['e3Awaiting', 'h5Awaiting', 'h4Awaiting', 'e3Duplicate', 'e3Blurred']) {
    const v = view(name, own);
    assert.equal(v.review.mode, 'waiting', name);
    assert.match(v.review.message, /Bạn là người nộp hồ sơ này.*người khác/, name);
    assert.doesNotMatch(v.headline, /bạn/, name);
  }
});

test('không biết người xem là ai thì vẫn cho duyệt, vì Policy mới là nơi chặn', () => {
  assert.equal(view('e3Awaiting', { me: null }).review.mode, 'approve');
});

test('khóa nút duyệt theo đúng các điều kiện của Policy và nêu lý do', () => {
  assert.match(view('h4Awaiting').review.message, /từ 60/i);
  assert.match(view('e3Duplicate').review.message, /đã được duyệt chi/);
  assert.equal(view('e3Duplicate').review.duplicateOf, all.e3.claim.claimId);
  assert.match(view('e3Blurred').review.message, /chụp lại/);

  const broken = (change) => {
    const x = structuredClone(all.e3Awaiting);
    change(x.claim.assessment);
    return claimView({ ...x, ocr: ocrView(200, x.ocr), canApprove: true, me: REVIEWER }).review.mode;
  };
  assert.equal(broken((a) => { a.citedClauses = []; }), 'rejectOnly');
  assert.equal(broken((a) => { a.fraudScore = null; }), 'rejectOnly');
  assert.equal(broken((a) => { a.coveredAmount.amount = '0.00'; }), 'rejectOnly');
  assert.equal(broken((a) => { a.fraudScore = 60; }), 'rejectOnly');
  assert.equal(broken((a) => { a.fraudScore = 59; }), 'approve');
});

test('số tiền người duyệt nhập', () => {
  const { review } = view('e3Awaiting');
  assert.deepEqual([review.suggested, review.cap], [96000000n, 120000000n]);
  assert.deepEqual(reviewAmount('1.100.000', review), { amount: 110000000n, error: null });
  assert.deepEqual(reviewAmount(' 900000 ', review), { amount: 90000000n, error: null });
  assert.deepEqual(reviewAmount('1.200.000', review), { amount: 120000000n, error: null });
  assert.deepEqual(reviewAmount('', review), { amount: 96000000n, error: null });
  assert.equal(plain(reviewAmount('1.200.001', review).error), 'Tối đa 1.200.000 ₫');
  for (const wrong of ['0', '000', '-5', '1,5', 'abc', '1e6', '960.000 đồng']) {
    assert.equal(reviewAmount(wrong, review).amount, null, wrong);
    assert.ok(reviewAmount(wrong, review).error, wrong);
  }
});

test('trần duyệt là số nhỏ hơn giữa phần được bảo hiểm và tổng hóa đơn', () => {
  assert.equal(view('e3LineExcluded').review.cap, 110000000n);
  const x = structuredClone(all.e3Awaiting);
  x.claim.assessment.coveredAmount.amount = '1500000.00';
  assert.equal(claimView({ ...x, ocr: ocrView(200, x.ocr), canApprove: true, me: REVIEWER }).review.cap, 120000000n);
});

test('AI giữ số tiền thì để trống là lỗi: phải có người nhập số', () => {
  const { review } = view('h5Awaiting');
  assert.equal(review.suggested, null);
  assert.equal(reviewAmount('', review).amount, null);
  assert.match(reviewAmount('', review).error, /Nhập số tiền/);
  assert.equal(reviewAmount('55.200.000', review).amount, 5520000000n);
});

test('cột quyết định khi không có nút: ai chốt, lúc nào, tiền tới lúc nào', () => {
  const paid = view('e3').verdict;
  assert.deepEqual([paid.title, plain(paid.amount)], ['Đã chi cho khách', '960.000 ₫']);
  assert.deepEqual(paid.facts, [
    ['Người chốt', 'Người duyệt'],
    ['Chốt lúc', '10:19:27 ngày 28/12/2026'],
    ['Tiền vào tài khoản lúc', '10:19:29 ngày 28/12/2026'],
    ['Mã giao dịch ngân hàng', all.e3.payout.bankReference],
  ]);
  assert.equal(view('e3AutoApproved').verdict.facts[0][1], 'Hệ thống tự duyệt');
  assert.equal(view('e3Unknown').verdict.title, 'Số tiền đã duyệt');
  assert.equal(view('e3Unknown').verdict.facts.length, 2, 'chưa có xác nhận thì không ghi giờ tiền tới');
  assert.match(view('e3Reading').verdict.text, /Chưa cần bạn làm gì/);
  assert.equal(view('m4').verdict.title, 'Không chi khoản nào');
  assert.match(view('e3Failed').verdict.text, /không có khoản tiền nào được chi/i);
  assert.match(view('e3Awaiting', { me: OFFICER }).verdict.text, /Bạn là người nộp/);
  assert.equal(view('e3Awaiting').verdict, null, 'có nút bấm thì không có câu kết');
});

test('hạn mức cắt bớt thì ghi rõ người duyệt chốt bao nhiêu và hạn mức đủ bao nhiêu', () => {
  assert.equal(plain(view('e3LimitCut').note), 'Người duyệt chốt 900.000 ₫ nhưng hạn mức còn lại chỉ đủ 700.000 ₫.');
  assert.equal(plain(view('e3').note), 'Người duyệt đã chốt số tiền này.');
});

test('chưa có dữ liệu thì nói đúng việc sắp xảy ra, hồ sơ hỏng thì không hứa', () => {
  assert.deepEqual(view('e3Reading').pending, {
    invoice: 'Nội dung hiện ra khi AI đọc xong.',
    sums: 'Khi thẩm định xong, số tiền được chi và mức nghi ngờ gian lận hiện ở đây.',
  });
  assert.deepEqual(view('e3Failed').pending, {
    invoice: 'Không có nội dung đọc được từ ảnh.',
    sums: 'Hồ sơ dừng trước khi thẩm định xong, nên không có số tiền và mức nghi ngờ gian lận.',
  });
});

test('mã lạ giữ nguyên chữ hoa, AI không đề xuất thì tiêu đề nói là mức tối đa', () => {
  assert.equal(view('e3NewCodes').steps[2].detail, 'NEW_CAP');
  assert.equal(plain(view('h5Awaiting').sums.title), 'Vì sao tối đa 55.200.000 ₫');
  assert.equal(plain(view('h5ReviewerLower').sums.title), 'Vì sao là 50.000.000 ₫');
});

test('nhãn ngắn cho danh sách hồ sơ gần đây', () => {
  const label = (name) => { const { text, tone } = claimStatus(all[name].claim); return [plain(text), tone]; };
  assert.deepEqual(label('e3Reading'), ['AI đang xử lý', 'work']);
  assert.deepEqual(label('e3Awaiting'), ['Chờ người duyệt', 'wait']);
  assert.deepEqual(label('e3'), ['Đã duyệt 960.000 ₫', 'paid']);
  assert.deepEqual(label('m4'), ['Đã từ chối', 'stop']);
  assert.deepEqual(label('e3Failed'), ['Lỗi xử lý', 'stop']);
  assert.equal(claimStatus({ status: 'NEW_STATUS' }).text, 'NEW_STATUS');
});

/* ---------- Ba cột nội dung ---------- */

test('hóa đơn hiện ngay khi AI đọc xong, trước khi thẩm định', () => {
  assert.equal(view('e3Reading').invoice, null);
  const { invoice } = view('e3ReadButPending');
  assert.equal(invoice.seller, 'Phòng khám Đa khoa Lam Hà');
  assert.equal(invoice.ids, 'Số 68657301, ký hiệu 1C26TLH, ngày 12/11/2026');
  assert.deepEqual(invoice.lines[3], { name: 'Thuốc kê đơn', amount: '670.000', flag: null });
  assert.equal(invoice.total.amount, '1.200.000');
  assert.equal(invoice.words, 'Một triệu hai trăm nghìn đồng');
});

test('nói cộng khớp thì các số trên tờ hóa đơn phải cộng đúng bằng tổng, kể cả thuế', () => {
  const amount = (text) => Number(text.replaceAll('.', ''));
  let taxed = 0;
  for (const name of Object.keys(all)) {
    const { invoice, steps } = view(name);
    if (steps[1].detail !== 'cộng khớp tổng tiền') continue;
    const parts = [...invoice.lines.map((line) => line.amount), ...(invoice.tax ? [invoice.tax] : [])].map(amount);
    assert.equal(parts.reduce((a, b) => a + b, 0), amount(invoice.total.amount), name);
    taxed += invoice.tax ? 1 : 0;
  }
  assert.ok(taxed > 0, 'phải có hồ sơ mẫu có thuế');
  assert.equal(view('m4').invoice.tax, '1.145.455');
  assert.equal(view('e3').invoice.tax, null, 'thuế 0 thì không ghi thêm dòng');
});

test('chỗ bất thường được đánh dấu ngay trên hóa đơn', () => {
  assert.deepEqual([view('e3Awaiting').invoice.fine.suspicious, view('e3AutoApproved').invoice.fine], [true, null]);
  const { invoice } = view('h4Awaiting');
  assert.equal(invoice.total.flag, 'Cộng lại chỉ được 12.250.000');
  assert.equal(invoice.wordsFlag, 'Khác tổng tiền ghi bằng số');
  assert.equal(invoice.lines[2].flag, 'Đơn giá cao bất thường');
  assert.deepEqual(invoice.lines.filter((l) => l.flag).length, 1);
  assert.match(invoice.check, /số liệu khác/);
  assert.match(view('e3Awaiting').invoice.check, /thông tin khớp/);
});

test('dòng ngoài phạm vi bảo hiểm được đánh dấu theo báo cáo', () => {
  const x = structuredClone(all.e3Awaiting);
  Object.assign(x.claim.assessment.report.lines[3], { coveredAmount: '0', exclusionClauseId: 'SK-5.1' });
  const v = claimView({ ...x, ocr: ocrView(200, x.ocr), canApprove: true, me: REVIEWER });
  assert.equal(v.invoice.lines[3].flag, 'Ngoài phạm vi bảo hiểm, điều khoản SK-5.1');
});

test('kết quả đọc ảnh đã bị dọn: còn tổng tiền và câu giải thích, lý do và quyết định vẫn đủ', () => {
  const v = view('e3Purged');
  assert.equal(v.invoice.total.amount, '1.200.000');
  assert.deepEqual(v.invoice.lines, []);
  assert.match(v.invoice.message, /đã xóa/);
  assert.equal(v.sums.rows.length, 3);
  assert.equal(v.review.mode, 'approve');
});

test('AI tạm nghỉ: không nói là đã xóa', () => {
  const { claim, payout } = all.e3Awaiting;
  const v = claimView({ claim, ocr: ocrView(503, { code: 'AI_UNAVAILABLE' }), payout, canApprove: true, me: REVIEWER });
  assert.match(v.invoice.message, /chưa trả lời/);
  assert.doesNotMatch(v.invoice.message, /xóa/);
});

test('vì sao là số tiền đó: từng khoản trừ, câu của API và điều khoản', () => {
  const { sums } = view('e3Awaiting');
  assert.equal(plain(sums.title), 'Vì sao là 960.000 ₫');
  assert.deepEqual(sums.rows, [
    { name: 'Tổng tiền hóa đơn', note: null, amount: '1.200.000', kind: 'total' },
    { name: 'Khách tự trả', note: 'Đồng chi trả 20%: khách tự trả 240.000. Điều khoản SK-4.3', amount: '−240.000', kind: 'minus' },
    { name: 'AI đề xuất chi', note: null, amount: '960.000', kind: 'result' },
  ]);
  assert.equal(view('e3').sums.rows.at(-1).name, 'Đã duyệt chi');
  assert.equal(view('h5Awaiting').sums.rows.at(-1).name, 'Phần được bảo hiểm');
});

test('có số tiền nhưng thiếu điều khoản nên không ai duyệt được: cột lý do không nói là được chi', () => {
  const x = structuredClone(all.e3Awaiting);
  x.claim.assessment.citedClauses = [];
  const { review, sums } = claimView({ ...x, ocr: ocrView(200, x.ocr), canApprove: true, me: REVIEWER });
  assert.equal(review.mode, 'rejectOnly');
  assert.deepEqual([sums.rows.at(-1).name, sums.rows.at(-1).amount], ['AI tính ra', '960.000']);
});

test('không được chi thì tiêu đề cột lý do cũng nói vậy', () => {
  const rows = (name) => view(name).sums.rows.map((r) => [r.name, r.amount, r.kind]);
  assert.equal(view('h4Awaiting').sums.title, 'Vì sao không đề xuất chi');
  assert.deepEqual(rows('h4Awaiting'), [
    ['Tổng tiền hóa đơn', '42.250.000', 'total'],
    ['Phần không khớp các dòng', '−30.000.000', 'minus'],
    ['Giữ lại vì nghi ngờ gian lận', '−12.250.000', 'held'],
    ['Đề xuất chi', '0', 'result'],
  ]);
  assert.equal(view('m4').sums.title, 'Vì sao không được chi');
  assert.equal(rows('m4').at(-1)[1], '0');
  assert.deepEqual(rows('e3ReviewerRejected').at(-1), ['Được chi', '0', 'result']);
});

test('chưa tính được số tiền thì nêu lý do nguyên văn, không bịa số', () => {
  const { sums } = view('e3Blurred');
  assert.equal(sums.title, 'Vì sao chưa có số tiền');
  assert.deepEqual(sums.rows, []);
  assert.deepEqual(sums.reasons, ['Không đọc chắc được số tiền trên ảnh. Điều khoản SK-6.1']);
  assert.equal(view('e3AuditUnavailable').sums.rows[0].amount, '1.200.000');
});

test('mức nghi ngờ: điểm, từng tín hiệu có tên và bằng chứng nguyên văn', () => {
  const { fraud } = view('h4Awaiting');
  assert.equal(fraud.score, 70);
  assert.deepEqual(fraud.signals.map((s) => [s.name, s.points]), [
    ['Tổng tiền không khớp các dòng', '+30'],
    ['Khác bản hóa đơn điện tử đã đăng ký', '+25'],
    ['Đơn giá cao bất thường', '+15'],
  ]);
  assert.equal(fraud.signals[0].evidence, 'Tổng tiền không khớp (total_amount: tính lại 12.250.000, in 42.250.000)');
  assert.equal(view('e3Blurred').fraud, null);
});

test('dữ liệu ngân hàng: có dấu hiệu, không có dấu hiệu, và không lấy được là ba chuyện khác nhau', () => {
  assert.match(view('h5Awaiting').bank, /bất thường/);
  assert.match(view('e3Awaiting').bank, /không có dấu hiệu bất thường/);
  const x = structuredClone(all.e3Awaiting);
  x.claim.behaviorStatus = 'UNAVAILABLE';
  assert.match(claimView({ ...x, ocr: ocrView(200, x.ocr), canApprove: true, me: REVIEWER }).bank, /Không lấy được/);
});

test('mọi mã tín hiệu trong golden_cases.json có tên tiếng Việt', () => {
  const golden = readFileSync(new URL('../../../../../mock-data/claims/golden_cases.json', import.meta.url), 'utf8');
  const codes = new Set([...golden.matchAll(/"code": "([A-Z_]+)", "weight"/g)].map((m) => m[1]));
  assert.ok(codes.size >= 14, `chỉ thấy ${codes.size} mã`);
  for (const code of codes) assert.notEqual(signalName(code), code);
});

test('mã lạ của AI Service bản mới: hiện mã và bằng chứng, trang không hỏng', () => {
  const v = view('e3NewCodes');
  assert.deepEqual(v.fraud.signals, [{ name: 'NEW_SIGNAL', points: '+30', evidence: 'Bằng chứng của tín hiệu mới' }]);
  assert.equal(v.sums.rows[1].name, 'NEW_CAP');
  const x = structuredClone(all.e3);
  x.payout.status = 'REVERSED';
  const strange = claimView({ ...x, ocr: ocrView(200, x.ocr), canApprove: true, me: REVIEWER });
  assert.match(strange.steps[4].value, /REVERSED/);
  assert.equal(strange.live, true);
});

/* ---------- Ranh giới với API ---------- */

test('câu trả lời của API đọc ảnh thành một trong sáu trạng thái', () => {
  const state = (status, body) => ocrView(status, body).state;
  assert.equal(state(200, all.e3.ocr), 'ready');
  assert.equal(state(200, all.e3Reading.ocr), 'waiting');
  assert.equal(state(200, all.e3Failed.ocr), 'failed');
  assert.equal(state(200, { ...all.e3.ocr, result: null, purgedAt: '2027-01-01T00:00:00Z' }), 'purged');
  assert.equal(state(410, { code: 'OCR_RESULT_PURGED' }), 'purged');
  assert.equal(state(410, { code: 'OCR_RESULT_NOT_FOUND' }), 'missing');
  assert.equal(state(503, { code: 'AI_UNAVAILABLE' }), 'unavailable');
  assert.equal(state(502, null), 'unavailable');
});

test('số giấy tờ của người mua không bao giờ lên trang, dù AI Service bản cũ có trả', () => {
  const job = structuredClone(all.e3.ocr);
  job.result.extraction.buyer_citizen_id = '0'.repeat(12);
  assert.doesNotMatch(JSON.stringify(safeOcr(job)), /0{12}/);
  assert.equal(job.result.extraction.buyer_citizen_id, '0'.repeat(12), 'không sửa bản gốc');
  assert.equal(safeOcr(null), null);
  const { claim, payout } = all.e3Awaiting;
  assert.doesNotMatch(json(claimView({ claim, ocr: ocrView(200, job), payout, canApprove: true, me: REVIEWER })), /0{12}/);
});

test('chi tiết kỹ thuật có đủ mã để tra log, không có dòng rỗng', () => {
  const labels = Object.fromEntries(view('e3').technical);
  assert.equal(labels['Mã hợp đồng'], all.e3.claim.policyId);
  assert.equal(labels['Mã giao dịch ngân hàng'], all.e3.payout.bankReference);
  assert.match(labels['Model đọc ảnh'], /qwen3-vl/);
  assert.equal(labels['Người duyệt'], REVIEWER);
  for (const name of Object.keys(all)) for (const [label, value] of view(name).technical) assert.ok(label && value, `${name}: ${label}`);
});

test('mọi hồ sơ, mọi người xem: không lộ undefined, NaN, null, mã trạng thái thô hay số giấy tờ ra chữ', () => {
  for (const name of Object.keys(all)) {
    for (const viewer of [{}, { canApprove: false, me: OFFICER }, { ocrState: 'unavailable' }]) {
      const { ocrState, ...who } = viewer;
      const { technical, ribbon, ...shown } = view(name, ocrState ? { ocr: { state: ocrState, job: null } } : who);
      const text = json({ ...shown, note2: ribbon.strandValue });
      assert.doesNotMatch(text, /undefined|NaN|null ₫|null\u00a0₫|\[object/, name);
      // Mã lỗi chỉ được đứng ở dòng ghi rõ "Mã lỗi", không lẫn vào câu chữ
      const facts = shown.verdict?.facts.filter(([label]) => !label.startsWith('Mã lỗi'));
      const words = json([shown.headline, shown.note, shown.steps, shown.sums, shown.bank, shown.verdict?.text, facts, shown.review.message]);
      if (name !== 'e3NewCodes') assert.doesNotMatch(words, /\b[A-Z]{3,}_[A-Z_]+\b/, name);
    }
  }
});
