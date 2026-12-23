// Writes motion.json: the exact motion of ../boot-animation-source/droiddeck-boot.html, sampled 8 times per 60 fps
// frame and split into parent (place, turn, squash) and child (turn, centre) so a 3D scene can follow it.
const fs = require('fs'), path = require('path');
const G = { L: -31.98, B: 223.72, slotL: 56.055, slotR: 71.885, cy: 111.86, dcx: 63.97, dR: 111.86, hcx: 63.98, hR: 71.81, ocx: 63.98, oR: 55.98 };
const inArch = (x, y) => x >= G.L && x <= G.slotL && y >= 0 && y <= G.B && Math.hypot(x - G.hcx, y - G.cy) >= G.hR;
const inDome = (x, y) => x >= G.slotR && Math.hypot(x - G.dcx, y - G.cy) <= G.dR && Math.hypot(x - G.hcx, y - G.cy) >= G.hR;
const cen = (f, a, b) => { let n = 0, s = 0; for (let x = a; x <= b; x += .5) for (let y = 0; y <= G.B; y += .5) if (f(x, y)) { n++; s += x; } return { x: s / n, y: G.cy }; };
globalThis.CEN0 = { arch: cen(inArch, G.L, G.slotL), dome: cen(inDome, G.slotR, 176) };

function engine() {
  const html = fs.readFileSync(path.join(__dirname, '../boot-animation-source/droiddeck-boot.html'), 'utf8');
  const from = html.indexOf('const DD = (() => {');
  let s = html.slice(from, html.indexOf('\n})();', from) + 6);
  const swap = (a, b) => { if (s.split(a).length !== 2) throw new Error('animation source changed near: ' + a); s = s.replace(a, () => b); };
  swap('const CEN = {', 'const CEN = globalThis.CEN0 || {');
  swap('return { arch: mA, ball: mB, dome: mD, O, hA };', `return { arch: mA, ball: mB, dome: mD, O, hA, parts: {
    arch: { x: A.x, y: A.y, r: phi, sx: sxA, sy: syA, b: 90*deg, ox: 0, oy: 0, cx: ANC.arch.x, cy: ANC.arch.y },
    ball: { x: cB.x, y: cB.y, r: phi, sx: sxB, sy: syB, b: 0, ox: 0, oy: 0, cx: ANC.ball.x, cy: ANC.ball.y },
    dome: { x: cD.x, y: cD.y, r: ang, sx: sxD, sy: syD, b: psi*ROLL + 90*deg, ox: 0, oy: -G.dR, cx: G.dcx, cy: G.cy } } };`);
  swap('const piece = (k, jsign, kq) => {', 'const PT = {}; const piece = (k, jsign, kq) => {');
  swap('return mul(G_, chain(T(C.x, C.y), S(1 + .6*q, 1 - q), R(th), T(-c.x, -c.y)));',
    `const gC = ap(G_, C); PT[k] = { x: gC.x, y: gC.y, r: 0, sx: gs*(1 + .6*q), sy: gs*(1 - q), b: th, ox: 0, oy: 0, cx: c.x, cy: c.y };
      return mul(G_, chain(T(C.x, C.y), S(1 + .6*q, 1 - q), R(th), T(-c.x, -c.y)));`);
  swap("return { arch: piece('arch', 1, .8), dome: piece('dome', -1, .8), ball, O, tau };",
    `PT.ball = { x: O.x, y: O.y, r: 0, sx: gs*(1 + .8*qb), sy: gs*(1 - qb), b: 0, ox: 0, oy: 0, cx: ORB_C.x, cy: ORB_C.y };
    return { arch: piece('arch', 1, .8), dome: piece('dome', -1, .8), ball, O, tau, parts: PT };`);
  swap('return { DUR, T_L,', 'return { chain, T, R, S, ap, DUR, T_L,');
  return new Function('Path2D', s + '\nreturn DD;')(class { moveTo() {} lineTo() {} arc() {} closePath() {} });
}

const DD = engine(), FPS = 60, SUB = 8, out = { fps: FPS, sub: SUB, frames: [] };
const N = Math.round(DD.DUR * FPS) * SUB;
let worst = 0;
for (let i = -4; i <= N + 4; i++) {
  const t = Math.max(0, Math.min(DD.DUR, i / SUB / FPS)), p = DD.pose(t);
  for (const k of ['arch', 'ball', 'dome']) {
    const q = p.parts[k];
    const m = DD.chain(DD.T(q.x, q.y), DD.R(q.r), DD.S(q.sx, q.sy), DD.T(q.ox, q.oy), DD.R(q.b), DD.T(-q.cx, -q.cy));
    for (const v of [[0, 0], [G.L, 0], [176, 200]]) {
      const a = DD.ap(m, { x: v[0], y: v[1] }), b = DD.ap(p[k], { x: v[0], y: v[1] });
      worst = Math.max(worst, Math.hypot(a.x - b.x, a.y - b.y));
    }
  }
  out.frames.push({ f: i / SUB, t, p: p.parts, O: [p.O.x, p.O.y], ring: p.ring, sC: p.sC });
}
if (worst > 1e-6) throw new Error('the split does not reproduce the original motion: ' + worst);
fs.writeFileSync(path.join(__dirname, 'motion.json'), JSON.stringify(out));
console.log(out.frames.length + ' samples');
