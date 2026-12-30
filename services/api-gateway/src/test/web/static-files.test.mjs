import assert from 'node:assert/strict';
import { readdir, readFile } from 'node:fs/promises';
import { test } from 'node:test';

const STATIC = new URL('../../main/resources/static/', import.meta.url);
const names = await readdir(STATIC, { recursive: true }).then((all) => all.map((name) => name.replaceAll('\\', '/')));
const texts = Object.fromEntries(await Promise.all(names.filter((name) => /\.(html|css|js)$/.test(name))
  .map(async (name) => [name, await readFile(new URL(name, STATIC), 'utf8')])));

/** Mỗi luật: loại file, mẫu cấm. Dữ liệu OCR và AI không tin cậy, và CSP của Gateway chặn mọi thứ inline hay từ nơi khác. */
const RULES = {
  'dữ liệu chỉ vào trang bằng textContent': [/\.js$/, /\b(innerHTML|outerHTML|insertAdjacentHTML|document\.write|createContextualFragment|setHTMLUnsafe|DOMParser)\b/],
  'không chạy chuỗi như code': [/\.js$/, /\beval\s*\(|\bnew\s+Function\b|\bset(?:Timeout|Interval)\s*\(\s*['"`]/],
  'không script inline': [/\.html$/, /<script(?![^>]*\bsrc=)[^>]*>/i],
  'không style inline': [/\.html$/, /<style\b|\sstyle\s*=/i],
  'không trình xử lý sự kiện inline': [/\.html$/, /<[^>]+\son[a-z]+\s*=/i],
  'không tải gì từ nơi khác': [/\.(html|css|js)$/, /(?:https?:)?\/\/[a-z0-9-]+(?:\.[a-z0-9-]+)+/i],
};
const broken = (files) => Object.entries(RULES).flatMap(([rule, [kind, banned]]) => Object.entries(files)
  .filter(([name, text]) => kind.test(name) && banned.test(text)).map(([name]) => `${name}: ${rule}`));

test('trang tĩnh giữ mọi luật an toàn', () => {
  assert.deepEqual(broken(texts), []);
});

test('mỗi luật bắt được một file cố ý vi phạm', () => {
  const bad = {
    'a.js': 'node.innerHTML = claim.note;', 'b.js': 'setTimeout("go()", 5)', 'c.html': '<script>go()</script>',
    'd.html': '<p style="color:red">', 'e.html': '<button type="button" onclick="go()">', 'f.css': '@import url(//cdn.example.com/x.css);',
  };
  assert.deepEqual(broken(bad).map((line) => line.split(':')[0]).sort(), Object.keys(bad));
  assert.deepEqual(broken({ 'ok.html': '<script type="module" src="/app.js"></script>', 'ok.js': 'setTimeout(resolve, ms); // không innerHtml' }), []);
});

test('mọi phần tử app.js tìm theo id đều có trong index.html, và không id nào lặp', () => {
  const ids = Array.from(texts['index.html'].matchAll(/\sid="([^"]+)"/g), (m) => m[1]);
  assert.equal(new Set(ids).size, ids.length);
  const made = new Set(Array.from(texts['app.js'].matchAll(/\bid: '([^']+)'/g), (m) => m[1]));
  const wanted = Array.from(texts['app.js'].matchAll(/\$\('([^']+)'\)/g), (m) => m[1]);
  assert.ok(wanted.length > 20);
  assert.deepEqual(wanted.filter((id) => !ids.includes(id) && !made.has(id)), []);
});

test('mọi file mà trang nhắc tới đều có, phông nào cũng có giấy phép', () => {
  const linked = [
    ...Array.from(texts['index.html'].matchAll(/(?:src|href)="\/([^"#]+)"/g), (m) => m[1]),
    ...Array.from(texts['app.css'].matchAll(/url\('\/([^']+)'\)/g), (m) => m[1]),
    ...Object.entries(texts).filter(([name]) => name.endsWith('.js')).flatMap(([, text]) => Array.from(text.matchAll(/from '\.\/([^']+)'/g), (m) => m[1])),
  ];
  assert.ok(linked.length >= 10);
  assert.deepEqual(linked.filter((name) => !names.includes(name)), []);

  const fonts = names.filter((name) => name.endsWith('.woff2'));
  assert.deepEqual(fonts.filter((name) => !linked.includes(name)), [], 'phông không dùng thì bỏ');
  for (const font of fonts) {
    const family = /^fonts\/(.+)-\d+-(?:latin|vietnamese)\.woff2$/.exec(font)?.[1];
    assert.ok(names.includes(`fonts/OFL-${family}.txt`), font);
  }
});
