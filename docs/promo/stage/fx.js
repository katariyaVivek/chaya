// Light: additive glow on a 2D canvas, and a WebGL field of warm light ribbons for the title cards.
import { W, H, el, clamp } from './engine.js';

export class Glow {
  constructor(parent, z = 30) {
    this.c = el('canvas', 'fx', parent);
    this.c.width = W; this.c.height = H;
    this.c.style.zIndex = z;
    this.g = this.c.getContext('2d');
  }
  clear() { this.g.clearRect(0, 0, W, H); }
  /** A horizontal filament of light from x0 to x1 at y, `a` bright, with a soft halo and a hot core. */
  line(x0, x1, y, a = 1, { core = 2.2, halo = 46, color = '242,178,90', wave = null } = {}) {
    const g = this.g;
    if (x1 - x0 < 1 || a <= 0) return;
    g.save();
    g.globalCompositeOperation = 'lighter';
    const path = () => {
      g.beginPath();
      if (!wave) { g.moveTo(x0, y); g.lineTo(x1, y); return; }
      for (let x = x0; x <= x1; x += 6) { const yy = y + wave(x); x === x0 ? g.moveTo(x, yy) : g.lineTo(x, yy); }
    };
    const fade = (alpha) => {
      const grad = g.createLinearGradient(x0, 0, x1, 0);
      grad.addColorStop(0, `rgba(${color},0)`);
      grad.addColorStop(0.12, `rgba(${color},${alpha})`);
      grad.addColorStop(0.88, `rgba(${color},${alpha})`);
      grad.addColorStop(1, `rgba(${color},0)`);
      return grad;
    };
    g.lineCap = 'round';
    // Halo: thin strokes whose shadows make a smooth falloff (wide strokes would show their edges)
    for (const [al, blur] of [[0.9, halo * 1.6], [0.9, halo * 0.7], [0.8, halo * 0.25], [0.7, 8]]) {
      g.shadowColor = `rgba(${color},${al * a})`; g.shadowBlur = blur;
      g.strokeStyle = fade(0.5 * al * a); g.lineWidth = core * 1.5; path(); g.stroke();
    }
    g.shadowBlur = 6; g.shadowColor = `rgba(255,236,200,${a})`;
    g.strokeStyle = `rgba(255,244,225,${0.95 * a})`; g.lineWidth = core; path(); g.stroke();
    g.restore();
  }
  /** A bright point with a starburst, for the head of a streak. */
  flare(x, y, r, a = 1, color = '255,214,150') {
    if (a <= 0) return;
    const g = this.g;
    g.save();
    g.globalCompositeOperation = 'lighter';
    const rad = g.createRadialGradient(x, y, 0, x, y, r);
    rad.addColorStop(0, `rgba(255,250,240,${a})`);
    rad.addColorStop(0.15, `rgba(${color},${0.6 * a})`);
    rad.addColorStop(1, `rgba(${color},0)`);
    g.fillStyle = rad; g.fillRect(x - r, y - r, r * 2, r * 2);
    const h = g.createLinearGradient(x - r * 4, 0, x + r * 4, 0);
    h.addColorStop(0, `rgba(${color},0)`); h.addColorStop(0.5, `rgba(255,240,215,${0.7 * a})`); h.addColorStop(1, `rgba(${color},0)`);
    g.fillStyle = h; g.fillRect(x - r * 4, y - 1.5, r * 8, 3);
    g.restore();
  }
  /** A soft pool of light. */
  pool(x, y, r, a = 1, color = '242,178,90') {
    if (a <= 0) return;
    const g = this.g;
    g.save();
    g.globalCompositeOperation = 'lighter';
    const rad = g.createRadialGradient(x, y, 0, x, y, r);
    rad.addColorStop(0, `rgba(${color},${0.5 * a})`);
    rad.addColorStop(0.4, `rgba(${color},${0.16 * a})`);
    rad.addColorStop(1, `rgba(${color},0)`);
    g.fillStyle = rad; g.fillRect(x - r, y - r, r * 2, r * 2);
    g.restore();
  }
}

const FRAG = `
precision highp float;
uniform vec2 res; uniform float t; uniform float k; uniform float seed; uniform float angle; uniform float spread;
float band(vec2 p, float off, float w, float amp) {
  float y = p.y - amp * (0.34 * sin(p.x * 1.25 + t * 0.42 + off) + 0.13 * sin(p.x * 2.6 - t * 0.55 + off * 2.3) + 0.05 * sin(p.x * 5.1 + t * 0.9 + off));
  return exp(-y * y / w);
}
void main() {
  vec2 uv = (gl_FragCoord.xy - 0.5 * res) / res.y;
  float a = angle;
  uv = mat2(cos(a), -sin(a), sin(a), cos(a)) * uv;
  vec3 col = vec3(0.0);
  // The glass body: a wide soft ribbon with bright edges
  for (int j = 0; j < 3; j++) {
    float fj = float(j);
    float off = seed + fj * 2.1;
    float y = uv.y + (fj - 1.0) * spread - (0.30 * sin(uv.x * 1.05 + t * 0.32 + off) + 0.08 * sin(uv.x * 2.3 - t * 0.4 + off));
    float w = 0.10 + 0.04 * sin(uv.x * 0.8 + off + t * 0.2);
    float body = exp(-y * y / (w * w * 0.9));
    float edge = exp(-pow(abs(y) - w, 2.0) / 0.00035);
    float inner = exp(-pow(y + w * 0.45, 2.0) / 0.0009);
    float sheen = 0.55 + 0.45 * sin(uv.x * 2.2 - t * 0.8 + off * 3.0);
    vec3 amber = vec3(0.95, 0.56, 0.18);
    vec3 gold = vec3(1.0, 0.80, 0.52);
    col += amber * body * 0.22 * (0.6 + 0.4 * sheen);
    col += gold * edge * 0.9 * sheen;
    col += vec3(1.0, 0.93, 0.82) * inner * 0.55 * sheen;
    // a faint cool fringe on one edge, like light through glass
    col += vec3(0.35, 0.45, 0.9) * exp(-pow(y - w - 0.012, 2.0) / 0.0002) * 0.10 * sheen;
  }
  // Thin threads of light
  for (int i = 0; i < 6; i++) {
    float fi = float(i);
    float b = band(uv + vec2(0.0, (fi - 2.5) * 0.06), seed + fi * 1.37, 0.00012 + 0.00008 * fi, 1.0 + 0.1 * fi);
    col += mix(vec3(1.0, 0.64, 0.25), vec3(1.0, 0.88, 0.7), fract(fi * 0.37)) * b * (0.35 + 0.3 * sin(uv.x * 3.0 + t * 1.1 + fi));
  }
  vec2 q = gl_FragCoord.xy / res - 0.5;
  col *= 1.0 - dot(q, q) * 1.1;
  col = 1.0 - exp(-col * 1.5);
  gl_FragColor = vec4(col * k, 1.0);
}`;

export class Ribbons {
  constructor(parent, z = 1) {
    this.c = el('canvas', 'fx', parent);
    this.c.width = W; this.c.height = H; this.c.style.zIndex = z;
    const gl = this.c.getContext('webgl', { preserveDrawingBuffer: true, antialias: false });
    this.gl = gl;
    const sh = (type, src) => { const s = gl.createShader(type); gl.shaderSource(s, src); gl.compileShader(s); if (!gl.getShaderParameter(s, gl.COMPILE_STATUS)) console.log(gl.getShaderInfoLog(s)); return s; };
    const p = gl.createProgram();
    this.p = p;
    gl.attachShader(p, sh(gl.VERTEX_SHADER, 'attribute vec2 a; void main(){ gl_Position = vec4(a, 0.0, 1.0); }'));
    gl.attachShader(p, sh(gl.FRAGMENT_SHADER, FRAG));
    gl.linkProgram(p); gl.useProgram(p);
    const b = gl.createBuffer(); gl.bindBuffer(gl.ARRAY_BUFFER, b);
    gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1, -1, 1, -1, -1, 1, 1, 1]), gl.STATIC_DRAW);
    const loc = gl.getAttribLocation(p, 'a'); gl.enableVertexAttribArray(loc); gl.vertexAttribPointer(loc, 2, gl.FLOAT, false, 0, 0);
    this.u = Object.fromEntries(['res', 't', 'k', 'seed', 'angle', 'spread'].map((n) => [n, gl.getUniformLocation(p, n)]));
  }
  draw(t, { k = 1, seed = 0, angle = -0.35, spread = 0.16 } = {}) {
    const gl = this.gl, u = this.u;
    gl.viewport(0, 0, W, H);
    gl.uniform2f(u.res, W, H); gl.uniform1f(u.t, t); gl.uniform1f(u.k, clamp(k, 0, 2));
    gl.uniform1f(u.seed, seed); gl.uniform1f(u.angle, angle); gl.uniform1f(u.spread, spread);
    gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
  }
}
