import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { all, derived, real } from './fixtures.mjs';

const golden = JSON.parse(readFileSync(new URL('../../../../../mock-data/claims/golden_cases.json', import.meta.url), 'utf8'));
const cases = Object.fromEntries((Array.isArray(golden) ? golden : golden.cases).map((c) => [c.case_id, c.expected]));

test('hồ sơ mẫu không chứa số CCCD, token hay cookie', () => {
  for (const [name, fixture] of Object.entries(all)) {
    const text = JSON.stringify(fixture);
    assert.doesNotMatch(text, /buyer_citizen_id/, name); // AI Service không trả khóa này ra ngoài nữa
    assert.doesNotMatch(text, /(?<![0-9a-f-])\d{12}(?![0-9a-f-])/i, name); // 12 số đứng riêng, không phải đuôi của UUID
    assert.doesNotMatch(text, /eyJ|SESSION|Bearer/, name);
  }
});

test('số tiền và quyết định của hồ sơ thật khớp golden_cases.json', () => {
  const number = (money) => (money === null ? null : Number(money.amount));
  for (const [name, { claim }] of Object.entries(real)) {
    const expected = cases[name.toUpperCase()];
    assert.equal(claim.assessment.decision, expected.decision, name);
    assert.equal(number(claim.assessment.claimedAmount), expected.claimed_amount, name);
    assert.equal(number(claim.assessment.approvedAmount), expected.approved_amount, name);
  }
});

test('mỗi biến thể ghi rõ dẫn xuất từ hồ sơ nào, vì sao, và có mã hồ sơ riêng', () => {
  for (const [name, fixture] of Object.entries(derived)) {
    assert.ok(real[fixture.from], name);
    assert.ok(fixture.why.length > 5, name);
  }
  const ids = Object.values(all).map((fixture) => fixture.claim.claimId);
  assert.equal(new Set(ids).size, ids.length);
  for (const id of ids) assert.match(id, /^CLM-\d{4}-[0-9A-F]{12}$/);
});
