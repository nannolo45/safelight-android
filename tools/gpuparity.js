// Renders FilmRenderer's FS with each case's uniforms in headless WebGL2 and compares with the CPU output.
// Usage: ./gradlew :app:testReleaseUnitTest --tests dev.spektracam.GpuParity137Test, then
// node tools/gpuparity.js app/src/main/java/dev/spektracam/FilmRenderer.kt app/build/gpuparity/cases.json [n]
// (needs Playwright; Chromium with --use-gl=swiftshader).
const fs = require('fs');
const { chromium } = require('/opt/node-tools/node_modules/playwright');
const kt = fs.readFileSync(process.argv[2], 'utf8');
const data = JSON.parse(fs.readFileSync(process.argv[3], 'utf8'));
const grab = (name) => { const m = kt.match(new RegExp('const val ' + name + ' = """([\\s\\S]*?)"""')); return m[1]; };
let FS = grab('FS').replace(/#extension GL_OES_EGL_image_external_essl3 : require\n/, '').replace('samplerExternalOES', 'sampler2D');
const VS = grab('VS');
(async () => {
  const b = await chromium.launch({ args: ['--use-gl=swiftshader', '--enable-unsafe-swiftshader', '--ignore-gpu-blocklist'] });
  const p = await b.newPage();
  p.on('console', m => console.log('page:', m.text()));
  // 1.3.13: compile the other preview shaders too (temporal NR, halation map, box blur).
  const others = {};
  for (const n of ['TNR_FS', 'NR_FS', 'HALO_FS', 'BOX_FS']) others[n] = grab(n).replace(/#extension GL_OES_EGL_image_external_essl3 : require\n/, '').replace('samplerExternalOES', 'sampler2D');
  const errs = await p.evaluate(({ VS, others }) => {
    const gl = document.createElement('canvas').getContext('webgl2'); const out = {};
    for (const [n, src] of Object.entries(others)) {
      const o = gl.createShader(gl.FRAGMENT_SHADER); gl.shaderSource(o, src); gl.compileShader(o);
      out[n] = gl.getShaderParameter(o, gl.COMPILE_STATUS) ? 'ok' : gl.getShaderInfoLog(o);
    }
    return out;
  }, { VS, others });
  console.log('other shaders:', JSON.stringify(errs));
  // GRAIN=<uGrain> renders with grain on and reports the RMS of GPU − CPU (the CPU cases have no grain).
  const GRAIN = process.env.GRAIN ? +process.env.GRAIN : 0;
  const res = await p.evaluate(({ VS, FS, data, GRAIN }) => {
    const gl = document.createElement('canvas').getContext('webgl2');
    const mk = (t, s) => { const o = gl.createShader(t); gl.shaderSource(o, s); gl.compileShader(o); if (!gl.getShaderParameter(o, gl.COMPILE_STATUS)) throw gl.getShaderInfoLog(o); return o; };
    const prog = gl.createProgram(); gl.attachShader(prog, mk(gl.VERTEX_SHADER, VS)); gl.attachShader(prog, mk(gl.FRAGMENT_SHADER, FS)); gl.linkProgram(prog);
    if (!gl.getProgramParameter(prog, gl.LINK_STATUS)) throw gl.getProgramInfoLog(prog);
    gl.useProgram(prog);
    const { w, h } = data;
    const buf = gl.createBuffer(); gl.bindBuffer(gl.ARRAY_BUFFER, buf);
    gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1,-1,0,0, 1,-1,1,0, -1,1,0,1, 1,1,1,1]), gl.STATIC_DRAW);
    const aPos = gl.getAttribLocation(prog, 'aPos'), aTex = gl.getAttribLocation(prog, 'aTex');
    gl.enableVertexAttribArray(aPos); gl.vertexAttribPointer(aPos, 2, gl.FLOAT, false, 16, 0);
    gl.enableVertexAttribArray(aTex); gl.vertexAttribPointer(aTex, 2, gl.FLOAT, false, 16, 8);
    // camera texture
    const src = new Uint8Array(w * h * 4);
    data.src.forEach((v, i) => { src[i*4] = (v >> 16) & 255; src[i*4+1] = (v >> 8) & 255; src[i*4+2] = v & 255; src[i*4+3] = 255; });
    const cam = gl.createTexture(); gl.activeTexture(gl.TEXTURE0); gl.bindTexture(gl.TEXTURE_2D, cam);
    gl.pixelStorei(gl.UNPACK_ALIGNMENT, 1);
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA8, w, h, 0, gl.RGBA, gl.UNSIGNED_BYTE, src);
    for (const [k, v] of [[gl.TEXTURE_MIN_FILTER, gl.NEAREST], [gl.TEXTURE_MAG_FILTER, gl.NEAREST], [gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE], [gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE]]) gl.texParameteri(gl.TEXTURE_2D, k, v);
    // halo (unused)
    const halo = gl.createTexture(); gl.activeTexture(gl.TEXTURE2); gl.bindTexture(gl.TEXTURE_2D, halo);
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA8, 1, 1, 0, gl.RGBA, gl.UNSIGNED_BYTE, new Uint8Array(4));
    // decode
    const decTex = {};
    for (const [k, enc] of Object.entries(data.dec)) {
      const v = new Float32Array(256 * 4); for (let i = 0; i < 256; i++) { v[i*4] = enc[0][i]; v[i*4+1] = enc[1][i]; v[i*4+2] = enc[2][i]; v[i*4+3] = 1; }
      const t = gl.createTexture(); gl.activeTexture(gl.TEXTURE3); gl.bindTexture(gl.TEXTURE_2D, t);
      gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA16F, 256, 1, 0, gl.RGBA, gl.FLOAT, v);
      for (const [a, c] of [[gl.TEXTURE_MIN_FILTER, gl.LINEAR], [gl.TEXTURE_MAG_FILTER, gl.LINEAR], [gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE], [gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE]]) gl.texParameteri(gl.TEXTURE_2D, a, c);
      decTex[k] = t;
    }
    const lutTex = {}, lut2Tex = {};
    const tex3d = (n, d) => {
      const t = gl.createTexture(); gl.activeTexture(gl.TEXTURE1); gl.bindTexture(gl.TEXTURE_3D, t);
      gl.texImage3D(gl.TEXTURE_3D, 0, gl.RGB16F, n, n, n, 0, gl.RGB, gl.FLOAT, new Float32Array(d));
      for (const [a, c] of [[gl.TEXTURE_MIN_FILTER, gl.LINEAR], [gl.TEXTURE_MAG_FILTER, gl.LINEAR], [gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE], [gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE], [gl.TEXTURE_WRAP_R, gl.CLAMP_TO_EDGE]]) gl.texParameteri(gl.TEXTURE_3D, a, c);
      return t;
    };
    const dummy3d = tex3d(1, [0, 0, 0]);
    for (const [k, l] of Object.entries(data.luts)) {
      lutTex[k] = tex3d(l.n, l.d);
      lut2Tex[k] = l.p ? tex3d(l.n, l.p) : dummy3d;   // 1.3.11: two-stage film LUT (print/scan stage)
    }
    const fb = gl.createFramebuffer(); const ot = gl.createTexture(); gl.activeTexture(gl.TEXTURE6); gl.bindTexture(gl.TEXTURE_2D, ot);
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA8, w, h, 0, gl.RGBA, gl.UNSIGNED_BYTE, null);
    gl.bindFramebuffer(gl.FRAMEBUFFER, fb); gl.framebufferTexture2D(gl.FRAMEBUFFER, gl.COLOR_ATTACHMENT0, gl.TEXTURE_2D, ot, 0);
    gl.viewport(0, 0, w, h);
    const U = (n) => gl.getUniformLocation(prog, n);
    gl.uniform1i(U('uCam'), 0); gl.uniform1i(U('uLut'), 1); gl.uniform1i(U('uHalo'), 2); gl.uniform1i(U('uDec'), 3); gl.uniform1i(U('uLut2'), 4);
    gl.uniformMatrix4fv(U('uTexMatrix'), false, [1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1]);
    gl.uniform1i(U('uNoDither'), 0); gl.uniform1i(U('uShowRaw'), 0); gl.uniform1i(U('uBypass'), 0);
    gl.uniform1f(U('uGrain'), 0); gl.uniform1f(U('uHal'), 0); gl.uniform1f(U('uSeed'), 0); gl.uniform1f(U('uAspect'), h / w);
    gl.uniform2f(U('uSize'), w, h); gl.uniform1f(U('uSharp'), 0); gl.uniform2f(U('uSharpStep'), 1 / w, 1 / h); gl.uniform1f(U('uGrainCell'), 1);
    gl.uniform1i(U('uPeak'), 0); gl.uniform1i(U('uClip'), 0); gl.uniform1f(U('uClipN'), 1); gl.uniform2f(U('uTexel'), 1 / w, 1 / h);
    const ints = new Set(['uMixOn', 'uToneOn', 'uHl', 'uDevOn', 'uBbOn']);
    const out = new Uint8Array(w * h * 4);
    const results = [];
    for (const c of data.cases) {
      gl.activeTexture(gl.TEXTURE1); gl.bindTexture(gl.TEXTURE_3D, lutTex[c.lut]);
      gl.activeTexture(gl.TEXTURE4); gl.bindTexture(gl.TEXTURE_3D, lut2Tex[c.lut]);
      gl.uniform1i(U('uTwo'), data.luts[c.lut].p ? 1 : 0);
      gl.activeTexture(gl.TEXTURE3); gl.bindTexture(gl.TEXTURE_2D, c.dec === 'srgb' ? null : decTex[c.dec]);
      gl.uniform1i(U('uDecOn'), c.dec === 'srgb' ? 0 : 1);
      for (const [k, v] of Object.entries(c.u)) {
        const loc = U(k); if (!loc) continue;
        if (ints.has(k)) gl.uniform1i(loc, v[0]);
        else if (k === 'uCal' || k === 'uRespM') gl.uniformMatrix3fv(loc, true, v);
        else if (k === 'uMix' || k === 'uMixHue' || k === 'uCalCurve') gl.uniform1fv(loc, v);
        else if (v.length === 1) gl.uniform1f(loc, v[0]);
        else if (v.length === 2) gl.uniform2fv(loc, v);
        else if (v.length === 4) gl.uniform4fv(loc, v);
        else gl.uniform3fv(loc, v);
      }
      if (GRAIN > 0) { gl.uniform1f(U('uGrain'), GRAIN); gl.uniform1f(U('uGrainCell'), 1); gl.uniform1f(U('uSeed'), 0.37); }
      gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
      gl.readPixels(0, 0, w, h, gl.RGBA, gl.UNSIGNED_BYTE, out);
      if (GRAIN > 0) {
        let s = 0, s2 = 0, n = 0;
        for (let i = 0; i < w * h; i++) { const v = c.cpu[i]; const g = out[i*4+1] - ((v >> 8) & 255); s += g; s2 += g * g; n++; }
        results.push({ name: c.name, mean: Math.sqrt(s2 / n - (s / n) ** 2), max: 0, over3: 0, worst: null, two: !!data.luts[c.lut].p });
        continue;
      }
      let sum = 0, max = 0, over3 = 0, worst = null; const rowMean = {};
      for (let i = 0; i < w * h; i++) {
        const v = c.cpu[i]; const cp = [(v >> 16) & 255, (v >> 8) & 255, v & 255];
        for (let ch = 0; ch < 3; ch++) {
          const d = Math.abs(out[i*4+ch] - cp[ch]); sum += d;
          if (d > 3) over3++;
          if (d > max) { max = d; worst = { x: i % w, y: Math.floor(i / w), ch, gpu: [out[i*4], out[i*4+1], out[i*4+2]], cpu: cp, src: [(data.src[i]>>16)&255, (data.src[i]>>8)&255, data.src[i]&255] }; }
        }
      }
      results.push({ name: c.name, mean: sum / (w * h * 3), max, over3, worst });
    }
    return results;
  }, { VS, FS, data, GRAIN });
  if (GRAIN > 0) {
    for (const two of [true, false]) { const r = res.filter(x => x.two === two); console.log(two ? 'two-stage' : 'single', 'cases', r.length, 'mean grain RMS', (r.reduce((a, x) => a + x.mean, 0) / r.length).toFixed(2)); }
    await b.close(); return;
  }
  let bad = 0;
  res.sort((a, b) => b.max - a.max);
  for (const r of res) { if (r.max > 3 || r.mean > 0.5) bad++; }
  console.log('cases', res.length, 'flagged (max>3 or mean>0.5):', bad);
  const meanAll = res.reduce((s, r) => s + r.mean, 0) / res.length;
  console.log('overall mean abs diff', meanAll.toFixed(3));
  for (const r of res.slice(0, +process.argv[4] || 25)) console.log(r.max.toString().padStart(3), r.mean.toFixed(3), String(r.over3).padStart(5), r.name, JSON.stringify(r.worst));
  await b.close();
})();
