import assert from 'node:assert/strict';
import test from 'node:test';
import { STRANDS, cents, moneyPath, strands, vnd } from '../../main/resources/static/claim-view.js';
import { all } from './fixtures.mjs';

const dong = (amount) => BigInt(amount) * 100n;
const path = (name) => moneyPath(all[name].claim);
/** Các khoản tách ra, viết gọn: [mốc, số tiền, tên khoản, điều khoản]. */
const cuts = (name) => path(name).cuts.map((c) => [c.node, c.amount, c.label, c.clause]);

test('đọc số tiền chính xác tới 1/100 đồng, không qua số thực', () => {
  assert.equal(cents('1200000.00'), 120000000n);
  assert.equal(cents('1200000'), 120000000n);
  assert.equal(cents('0.5'), 50n);
  assert.equal(cents('99999999999999999.99'), 9999999999999999999n); // Number đã làm tròn sai ở cỡ này
});

test('thiếu số hoặc không phải số thì là null, không đoán', () => {
  for (const value of [null, undefined, '', 'abc', '1.200.000', '1e6', NaN]) assert.equal(cents(value), null, String(value));
});

test('hiện tiền kiểu Việt Nam, ₫ không bị rớt xuống dòng dưới', () => {
  assert.equal(vnd(dong(1200000)), '1.200.000\u00a0₫');
  assert.equal(vnd(12345n), '123,45\u00a0₫');
  assert.equal(vnd(0n), '0\u00a0₫');
  assert.equal(vnd(null), 'chưa tính được');
});

test('E3: khách tự trả 20% ở mốc Thẩm định, còn 960.000', () => {
  assert.deepEqual(cuts('e3Awaiting'), [[2, dong(240000), 'Khách tự trả', 'SK-4.3']]);
  assert.equal(path('e3Awaiting').cuts[0].detail, 'Đồng chi trả 20%: khách tự trả 240.000');
  assert.equal(path('e3Awaiting').left, dong(960000));
  assert.equal(path('e3').left, dong(960000));
});

test('H4: phần tổng tiền bị sửa tách ở mốc Đọc ảnh, phần còn lại bị giữ vì nghi gian lận', () => {
  assert.deepEqual(cuts('h4Awaiting'), [[1, dong(30000000), 'Phần không khớp các dòng', null]]);
  assert.equal(path('h4Awaiting').held, dong(12250000));
  assert.equal(path('h4Awaiting').heldLabel, 'Giữ lại vì nghi ngờ gian lận');
  assert.equal(path('h4Awaiting').left, 0n);
  assert.equal(path('h4').held, dong(12250000));
});

test('H5: AI giữ số tiền thì không tách khoản nào, còn nguyên phần được bảo hiểm', () => {
  assert.deepEqual(cuts('h5Awaiting'), []);
  assert.equal(path('h5Awaiting').left, dong(55200000));
});

test('H5: người duyệt chốt thấp hơn phần được bảo hiểm khi AI không đề xuất số nào', () => {
  assert.deepEqual(cuts('h5ReviewerLower'), [[3, dong(5200000), 'Người duyệt chốt thấp hơn', null]]);
  assert.equal(path('h5ReviewerLower').left, dong(50000000));
});

test('M4: loại trừ nồng độ cồn lấy hết hóa đơn, không nhắc dòng khấu trừ không có tác dụng', () => {
  assert.deepEqual(cuts('m4'), [[2, dong(12600000), 'Không thuộc phạm vi bảo hiểm', 'XE-5.1']]);
  assert.equal(path('m4').cuts[0].detail, 'Biên bản ghi nồng độ cồn 0,30 mg/l khí thở');
  assert.equal(path('m4').left, 0n);
});

test('AI từ chối vì hết hạn mức năm thì ghi hạn mức, không ghi loại trừ', () => {
  assert.deepEqual(cuts('m4AnnualLimit'), [[2, dong(12600000), 'Vượt hạn mức năm', 'SK-4.1']]);
});

test('khấu trừ hiện ra khi nó thật sự làm giảm số tiền', () => {
  assert.deepEqual(cuts('m4Deductible'), [[2, dong(500000), 'Khấu trừ', 'XE-3.1']]);
});

test('dòng ngoài phạm vi và phần khách tự trả là hai khoản riêng', () => {
  assert.deepEqual(cuts('e3LineExcluded'), [
    [2, dong(850000), 'Dòng ngoài phạm vi bảo hiểm', 'SK-5.1'],
    [2, dong(220000), 'Khách tự trả', 'SK-4.3'],
  ]);
});

test('người duyệt hạ số tiền: phần chênh tách ở mốc Chốt tiền', () => {
  assert.deepEqual(cuts('e3ReviewerLower').at(-1), [3, dong(60000), 'Người duyệt chốt thấp hơn', null]);
  assert.equal(path('e3ReviewerLower').left, dong(900000));
});

test('người duyệt chốt cao hơn đề xuất: phần khách tự trả nhỏ lại', () => {
  assert.deepEqual(cuts('e3ReviewerHigher'), [[2, dong(100000), 'Khách tự trả', 'SK-4.3']]);
  assert.equal(path('e3ReviewerHigher').left, dong(1100000));
});

test('hạn mức cắt thêm tách riêng với phần người duyệt hạ', () => {
  assert.deepEqual(cuts('e3LimitCut').slice(1), [
    [3, dong(60000), 'Người duyệt chốt thấp hơn', null],
    [3, dong(200000), 'Vượt hạn mức còn lại', null],
  ]);
  assert.deepEqual(cuts('e3LimitExhausted').at(-1), [3, dong(960000), 'Vượt hạn mức còn lại', null]);
  assert.equal(path('e3LimitExhausted').left, 0n);
});

test('người duyệt từ chối hoặc hóa đơn trùng: tiền dừng ở cổng, không biến mất', () => {
  assert.equal(path('e3ReviewerRejected').held, dong(960000));
  assert.equal(path('e3ReviewerRejected').heldLabel, 'Người duyệt từ chối');
  assert.equal(path('e3Duplicate').held, dong(960000));
  assert.equal(path('e3Duplicate').heldLabel, 'Hóa đơn đã được duyệt chi ở hồ sơ khác');
});

test('mã điều chỉnh chưa từng có vẫn giữ đúng số tiền và câu của API', () => {
  assert.deepEqual(cuts('e3NewCodes'), [[2, dong(240000), 'NEW_CAP', 'SK-9.9']]);
});

test('chưa có số tiền thì không có đường tiền, không ném lỗi', () => {
  for (const name of ['e3Blurred', 'e3AuditUnavailable', 'e3Reading', 'e3Failed']) assert.equal(path(name), null, name);
});

test('mọi hồ sơ: các khoản tách, phần giữ lại và phần còn lại cộng đúng bằng hóa đơn', () => {
  for (const name of Object.keys(all)) {
    const p = path(name);
    if (!p) continue;
    const parts = [...p.cuts.map((c) => c.amount), p.held, p.left];
    assert.equal(parts.reduce((a, b) => a + b, 0n), p.printed, name);
    for (const part of parts) assert.ok(part >= 0n, name);
    for (const cut of p.cuts) assert.ok(cut.amount > 0n && cut.label, name);
  }
});

test('mọi hồ sơ: khoản nào cũng có ít nhất một sợi, còn tiền thì còn sợi, hết tiền thì hết sợi', () => {
  for (const name of Object.keys(all)) {
    const p = path(name);
    if (!p) continue;
    const gone = strands(p).reduce((sum, s) => sum + s.count, 0);
    assert.equal(strands(p).length, p.cuts.length, name);
    for (const s of strands(p)) assert.ok(s.count >= 1, name);
    if (p.held + p.left > 0n) assert.ok(gone < STRANDS, name);
    else assert.equal(gone, STRANDS, name);
  }
});

test('ba khoản rất nhỏ: ba sợi rời, 37 sợi ở lại', () => {
  const tiny = { printed: 1000n, left: 997n, held: 0n, cuts: [1, 2, 3].map((node) => ({ node, amount: 1n })) };
  assert.deepEqual(strands(tiny), [{ node: 1, count: 1 }, { node: 2, count: 1 }, { node: 3, count: 1 }]);
});

test('gần hết tiền vẫn còn một sợi, dù làm tròn ra 40', () => {
  const almost = { printed: 1000n, left: 1n, held: 0n, cuts: [{ node: 1, amount: 500n }, { node: 2, amount: 499n }] };
  assert.equal(strands(almost).reduce((sum, s) => sum + s.count, 0), 39);
});
