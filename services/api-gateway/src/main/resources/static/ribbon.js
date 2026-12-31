/*
 * Dải tiền: 40 sợi, mỗi sợi là một phần bằng nhau của tổng hóa đơn. Sợi rời dải là phần không được chi.
 * Kiểu đan sinh từ mã hồ sơ, như hoa văn bảo an trên tiền giấy, nên mỗi hồ sơ một hình.
 * Đây chỉ là hình: mọi con số đều có chữ thật bên dưới, canvas ẩn với trình đọc màn hình.
 */
import { STRANDS } from './claim-view.js';

const FRAME_MS = 50;       // nhịp chấm sáng lúc chờ: 20 hình/giây
const SPARKS = 9;
const DROP = 150;          // độ dài đoạn sợi rơi, px
const MID = 0.43;          // trục của dải, theo chiều cao canvas

/** Sợi nào rời ở mốc nào. 7 nguyên tố cùng nhau với 40 nên bước 7 đi hết mọi sợi mà vẫn rải đều. */
export function strandOrder(cuts) {
  return cuts.flatMap(({ node, count }) => Array.from({ length: count }, (_, lane) => ({ node, lane, of: count })))
    .map((leave, i) => ({ strand: (i * 7) % STRANDS, ...leave }));
}

/** reach của claimView thành hoành độ. Mốc 4 là tiền đã tới nơi nên dải chạy hết bề ngang. */
export function headAt(reach, nodes, width) {
  if (reach >= 4) return width;
  const node = Math.floor(reach);
  return nodes[node] + (reach - node) * (nodes[node + 1] - nodes[node]);
}

const ease = (u) => { const t = Math.min(1, Math.max(0, u)); return t * t * (3 - 2 * t); };

export class Ribbon {
  #canvas; #ctx; #still = matchMedia('(prefers-reduced-motion: reduce)');
  #base = document.createElement('canvas');   // hình các sợi đứng yên, để xóa chấm sáng mà không vẽ lại cả dải
  #scene = null; #nodes = []; #leaves = new Map(); #weave = null;
  #head = 0; #phase = 0; #clock = 0; #lit = [];
  #wait = 0; #frame = 0; #last = 0; #width = 0; #height = 0;

  constructor(canvas) {
    this.#canvas = canvas;
    this.#ctx = canvas.getContext('2d');
    this.#still.addEventListener('change', () => { if (this.#scene) this.show(this.#scene, this.#nodes, { jump: true }); });
  }

  /**
   * @param ribbon phần ribbon của claimView
   * @param nodes  hoành độ năm mốc, px
   * @param jump   vẽ ngay trạng thái cuối, không chạy tới: lúc mở hồ sơ hay đổi kích thước
   */
  show(ribbon, nodes, { jump = false } = {}) {
    const another = this.#scene?.seed !== ribbon.seed;
    this.#scene = ribbon;
    this.#nodes = nodes;
    this.#leaves = new Map(strandOrder(ribbon.cuts).map((leave) => [leave.strand, leave]));
    if (another) this.#weave = weaveOf(ribbon.seed);
    this.#fit();
    if (jump || another || this.#still.matches) this.#head = this.#goal();
    this.#paint();
    this.#schedule();
  }

  #goal() { return headAt(this.#scene.reach, this.#nodes, this.#width); }

  #fit() {
    const scale = Math.min(devicePixelRatio || 1, 2);
    const { width, height } = this.#canvas.getBoundingClientRect();
    this.#width = width;
    this.#height = height;
    this.#canvas.width = this.#base.width = Math.round(width * scale);
    this.#canvas.height = this.#base.height = Math.round(height * scale);
    this.#ctx.setTransform(scale, 0, 0, scale, 0, 0);
  }

  /** Không có gì đang chạy thì không hẹn hình nào nữa. Tab bị ẩn thì trình duyệt tự dừng requestAnimationFrame. */
  #schedule() {
    clearTimeout(this.#wait);
    cancelAnimationFrame(this.#frame);
    const moving = Math.abs(this.#goal() - this.#head) > 0.5;
    if (this.#still.matches || (!moving && !this.#scene.active)) {
      this.#last = 0;
      return;
    }
    this.#last ||= performance.now();
    const next = () => { this.#frame = requestAnimationFrame((now) => this.#tick(now)); };
    if (moving) next();
    else this.#wait = setTimeout(next, FRAME_MS);
  }

  #tick(now) {
    const dt = Math.min(0.1, (now - this.#last) / 1000);
    this.#last = now;
    const gap = this.#goal() - this.#head;
    if (Math.abs(gap) > 0.5) {
      this.#head += Math.sign(gap) * Math.min(Math.abs(gap), Math.max(90, Math.abs(gap) * 1.1) * dt);
      this.#phase += dt;
      this.#paint();
    } else {
      // Đọc một ảnh mất khoảng 10 phút và AI chạy bằng CPU của chính máy này: sợi đứng yên, chỉ vẽ lại vài chấm sáng
      this.#clock += dt;
      this.#glow();
    }
    this.#schedule();
  }

  /** Bề dày dải tại x: theo số sợi còn lại, thắt lại ở mỗi mốc. */
  #radius(x) {
    const nodes = this.#nodes;
    let left = STRANDS;
    for (const { node, count } of this.#scene.cuts) left -= count * ease((x - nodes[node]) / 90);
    let from = nodes[0];
    let to = this.#width;
    nodes.forEach((node, i) => { if (x >= node) { from = node; to = nodes[i + 1] ?? this.#width + 60; } });
    const beads = Math.max(1, Math.round((to - from) / 210));
    const swell = Math.abs(Math.sin(Math.PI * beads * ((x - from) / (to - from))));
    return this.#height * 0.31 * (0.22 + 0.78 * (left / STRANDS)) * (0.34 + 0.66 * swell ** 0.72);
  }

  #y(strand, x) {
    const angle = (2 * Math.PI * strand) / STRANDS;
    const { turns, inner, twist } = this.#weave;
    const s = (x / 210) * turns * Math.PI + this.#phase * 1.1;
    return this.#height * MID
      + this.#radius(x) * ((1 - twist) * Math.sin(angle + s) + twist * Math.sin(inner * angle - s * 0.8));
  }

  #paint() {
    const ctx = this.#ctx;
    const nodes = this.#nodes;
    const { active, gate } = this.#scene;
    ctx.clearRect(0, 0, this.#width, this.#height);
    if (!this.#width) return;
    this.#road();

    const ink = ctx.createLinearGradient(nodes[0], 0, nodes[4], 0);
    ink.addColorStop(0, '#f7a8b8');
    ink.addColorStop(0.42, '#f5c26b');
    ink.addColorStop(0.8, '#8fe3c0');
    ink.addColorStop(1, '#5fe0b7');
    ctx.lineWidth = 1.05;
    for (let strand = 0; strand < STRANDS; strand++) {
      const leave = this.#leaves.get(strand);
      const exit = leave ? nodes[leave.node] : this.#width + 4;
      const end = Math.min(this.#head === this.#width ? this.#width + 4 : this.#head, exit);
      if (end > nodes[0]) {
        ctx.strokeStyle = ink;
        ctx.globalAlpha = 0.86;
        ctx.beginPath();
        for (let x = nodes[0]; x < end; x += 4) ctx.lineTo(x, this.#y(strand, x));
        ctx.lineTo(end, this.#y(strand, end));
        ctx.stroke();
      }
      if (leave && this.#head > exit) this.#drop(leave, Math.min(1, (this.#head - exit) / DROP));
    }
    ctx.globalAlpha = 1;

    if (active) this.#fadeHead();
    if (gate !== 'none' && this.#head >= nodes[3] - 1) this.#gate(nodes[3], gate);
    this.#lit = [];
    const still = this.#base.getContext('2d');
    still.clearRect(0, 0, this.#base.width, this.#base.height);
    still.drawImage(this.#canvas, 0, 0);
  }

  /** Đoạn chưa tới. */
  #road() {
    if (this.#head >= this.#width) return;
    const ctx = this.#ctx;
    ctx.strokeStyle = 'rgba(214, 236, 236, .28)';
    ctx.lineWidth = 1;
    ctx.setLineDash([2, 6]);
    ctx.beginPath();
    ctx.moveTo(Math.max(this.#head, this.#nodes[0]), this.#height * MID);
    ctx.lineTo(this.#width, this.#height * MID);
    ctx.stroke();
    ctx.setLineDash([]);
  }

  #drop({ strand, node, lane, of }, grown) {
    const ctx = this.#ctx;
    const x0 = this.#nodes[node];
    const y0 = this.#y(strand, x0);
    const y1 = this.#height * (0.84 + 0.12 * (lane / Math.max(1, of - 1)));
    const fade = ctx.createLinearGradient(x0, 0, x0 + DROP, 0);
    fade.addColorStop(0, 'rgba(247, 168, 184, .85)');
    fade.addColorStop(0.6, 'rgba(240, 120, 130, .8)');
    fade.addColorStop(1, 'rgba(240, 120, 130, 0)');
    ctx.strokeStyle = fade;
    ctx.globalAlpha = 1;
    ctx.beginPath();
    for (let d = 0; d <= DROP * grown; d += 4) ctx.lineTo(x0 + d, y0 + (y1 - y0) * ease(d / 95));
    ctx.stroke();
  }

  /** Đầu dải mờ dần khi còn đang chạy: chưa có kết quả thì không vẽ một mép dứt khoát. */
  #fadeHead() {
    const ctx = this.#ctx;
    const veil = ctx.createLinearGradient(this.#head - 70, 0, this.#head, 0);
    veil.addColorStop(0, 'rgba(0, 0, 0, 0)');
    veil.addColorStop(1, 'rgba(0, 0, 0, 1)');
    ctx.globalCompositeOperation = 'destination-out';
    ctx.fillStyle = veil;
    ctx.fillRect(this.#head - 70, 0, 71, this.#height);
    ctx.globalCompositeOperation = 'source-over';
  }

  #gate(x, kind) {
    const ctx = this.#ctx;
    const mid = this.#height * MID;
    const reach = this.#height * 0.33;
    ctx.strokeStyle = { wait: '#f2a93b', closed: '#ff7a6b', open: '#5fe0b7' }[kind];
    ctx.lineWidth = 4;
    ctx.lineCap = 'round';
    ctx.beginPath();
    ctx.moveTo(x, mid - reach);
    if (kind === 'open') {
      ctx.lineTo(x, mid - reach * 0.66);
      ctx.moveTo(x, mid + reach * 0.66);
    }
    ctx.lineTo(x, mid + reach);
    ctx.stroke();
    ctx.lineCap = 'butt';
  }

  #glow() {
    const ctx = this.#ctx;
    const scale = this.#canvas.width / this.#width;
    const r = 4;
    for (const [x, y] of this.#lit) {
      ctx.clearRect(x - r, y - r, 2 * r, 2 * r);
      ctx.drawImage(this.#base, (x - r) * scale, (y - r) * scale, 2 * r * scale, 2 * r * scale, x - r, y - r, 2 * r, 2 * r);
    }
    this.#lit = [];
    const start = this.#nodes[0];
    const span = this.#head - start - 30;
    if (span <= 0) return;
    ctx.fillStyle = '#fff';
    for (let k = 0; k < SPARKS; k++) {
      const strand = (k * 11 + 3) % STRANDS;
      const x = start + ((this.#clock * 0.16 + k / SPARKS) % 1) * span;
      const leave = this.#leaves.get(strand);
      if (leave && x > this.#nodes[leave.node]) continue;
      const y = this.#y(strand, x);
      ctx.beginPath();
      ctx.arc(x, y, 2.2, 0, 2 * Math.PI);
      ctx.fill();
      this.#lit.push([Math.round(x), Math.round(y)]);
    }
  }
}

/** Kiểu đan của một mã hồ sơ (băm FNV-1a). */
function weaveOf(seed) {
  let hash = 2166136261;
  for (const char of seed) hash = Math.imul(hash ^ char.charCodeAt(0), 16777619) >>> 0;
  return { turns: 1.6 + (hash % 7) * 0.12, inner: 2 + ((hash >>> 4) % 3), twist: 0.16 + ((hash >>> 8) % 6) * 0.035 };
}
