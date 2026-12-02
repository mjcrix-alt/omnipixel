package com.omnipixel.signatures

/**
 * GLSL for the still grader: one look core ([CORE]) used by every pass. All maths is in highp float; intermediate images
 * are RGBA16F.
 */
internal object Shaders {
    const val VERT = """#version 300 es
in vec2 aPos;
uniform mat4 uTex;
out vec2 vUv;
void main() {
  vec2 uv = aPos * 0.5 + 0.5;
  vUv = (uTex * vec4(uv, 0.0, 1.0)).xy;
  gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

    /** The look itself: LUT (encoded domain), HDR-aware LUT, grain, chroma noise, vignette. */
    const val CORE = """
precision highp float;
precision highp sampler3D;
uniform sampler3D uLut;
uniform float uLutN;
uniform float uMix;         // look strength: 0 = untouched, 1 = as designed, >1 = stronger
uniform float uSeedF;     // noise stream, 0..1023
uniform float uGrain;        // encoded units at mid-grey
uniform float uGrainScale;   // grain cell in pixels of this image
uniform float uChroma;       // RGB shadow noise
uniform float uChromaScale;
uniform float uChromaPivot;
uniform float uVig;
uniform float uVigRadius;
uniform float uVigSoft;
uniform vec2 uFull;          // full image size in pixels (vignette / grain coordinates)

vec3 eotf(vec3 c) {
  vec3 a = abs(c);
  vec3 lin = mix(a / 12.92, pow((a + 0.055) / 1.055, vec3(2.4)), step(vec3(0.04045), a));
  return sign(c) * lin;
}
vec3 oetf(vec3 c) {
  vec3 a = abs(c);
  vec3 enc = mix(a * 12.92, 1.055 * pow(a, vec3(1.0 / 2.4)) - 0.055, step(vec3(0.0031308), a));
  return sign(c) * enc;
}
vec3 lookLut(vec3 enc) {
  vec3 c = clamp(enc, 0.0, 1.0) * ((uLutN - 1.0) / uLutN) + 0.5 / uLutN;
  vec3 e = clamp(enc, 0.0, 1.0);
  return e + (texture(uLut, c).rgb - e) * uMix;
}
// HDR (linear, may exceed 1): grade the colour at its own brightness ratio, keep the headroom.
vec3 lookHdr(vec3 lin) {
  float k = max(1.0, max(lin.r, max(lin.g, lin.b)));
  return eotf(lookLut(oetf(lin / k))) * k;
}
// Float-only hash (Dave Hoskins' "hash without sine"). The earlier uint PCG hash was miscompiled by the
// 7a's Mali-G710 driver: the grain had a large negative mean (DirtyArse / Kodachrome stills ~0.25
// darker, navy skies) and, in the soften / sharpen pass, turned the whole photo black.
float h12(vec2 p) {
  vec3 p3 = fract(vec3(p.xyx) * 0.1031);
  p3 += dot(p3, p3.yzx + 33.33);
  return fract((p3.x + p3.y) * p3.z);
}
// ~N(0,1) from four uniforms at lattice cell [cell], stream [s]
float gauss(vec2 cell, float s) {
  return (h12(cell + vec2(s, 0.37)) + h12(cell + vec2(0.71, s + 17.0)) + h12(cell + vec2(s + 41.0, 29.3))
        + h12(cell + vec2(53.9, s + 71.0)) - 2.0) * 1.7320508;
}
// value noise on a lattice of [scale] pixels: film grain that scales with resolution
float grainAt(vec2 px, float scale, float seed) {
  vec2 q = px / max(scale, 0.5);
  vec2 i = floor(q);
  vec2 f = q - i;
  f = f * f * (3.0 - 2.0 * f);
  float a = gauss(i, seed), b1 = gauss(i + vec2(1.0, 0.0), seed);
  float c = gauss(i + vec2(0.0, 1.0), seed), d = gauss(i + vec2(1.0, 1.0), seed);
  // bilinear blending shrinks variance; rescale toward unit
  return mix(mix(a, b1, f.x), mix(c, d, f.x), f.y) * 1.35;
}
float vignetteAt(vec2 px) {
  vec2 d = (px / uFull - 0.5) * uFull / length(uFull) * 2.0;   // 1.0 at the corners
  float r = length(d);
  return 1.0 - uVig * smoothstep(uVigRadius - uVigSoft * 0.5, uVigRadius + uVigSoft * 0.5, r);
}
// Grain, chroma noise and vignette on graded encoded colour at full-image pixel px.
vec3 lookFinish(vec3 c, vec2 px) {
  float l = dot(c, vec3(0.2126, 0.7152, 0.0722));
  if (uGrain > 0.0) {
    float w = 0.3 + 0.7 * 4.0 * l * (1.0 - l);
    c += grainAt(px, uGrainScale, uSeedF) * uGrain * w;
  }
  if (uChroma > 0.0) {
    vec2 p = floor(px / max(uChromaScale, 1.0));
    vec3 n = vec3(gauss(p, uSeedF + 111.0), gauss(p, uSeedF + 223.0), gauss(p, uSeedF + 337.0));
    n -= dot(n, vec3(0.2126, 0.7152, 0.0722));      // chroma only
    c += n * uChroma * (1.0 - smoothstep(0.0, uChromaPivot, l));
  }
  if (uVig > 0.0) c = oetf(eotf(max(c, 0.0)) * vignetteAt(px));
  return clamp(c, 0.0, 1.0);
}
"""

    /** Still, pass A: LUT on the encoded source tile (no blur: finish here too). */
    const val STILL_A = """#version 300 es
#define FINISH %FINISH%
""" + CORE + """
uniform sampler2D uSrc;
uniform vec2 uOrigin;   // full-image pixel of this target's (0,0)
uniform float uCA;      // lateral chromatic aberration: red scaled out, blue in, by this x distance from centre
in vec2 vUv;
layout(location = 0) out vec4 o;
void main() {
  vec3 s = texture(uSrc, vUv).rgb;
  if (uCA > 0.0) {
    vec2 d = (uOrigin + gl_FragCoord.xy - 0.5 * uFull) * uCA / vec2(textureSize(uSrc, 0));
    s.r = texture(uSrc, vUv - d).r;   // red drawn from nearer the centre: red image magnified
    s.b = texture(uSrc, vUv + d).b;
  }
  vec3 c = lookLut(s);
#if FINISH
  c = lookFinish(c, uOrigin + gl_FragCoord.xy);
#endif
  o = vec4(c, 1.0);
}
"""

    /** Separable Gaussian (dir = (1,0) or (0,1)), radius from sigma. */
    const val BLUR = """#version 300 es
precision highp float;
uniform sampler2D uSrc;
uniform vec2 uDir;      // texel step
uniform float uSigma;
uniform float uMaxV;    // last valid v (rows beyond the strip hold stale data)
in vec2 vUv;
layout(location = 0) out vec4 o;
void main() {
  int r = int(ceil(uSigma * 3.0));
  r = min(r, 40);
  float s2 = 2.0 * uSigma * uSigma;
  vec3 acc = texture(uSrc, vUv).rgb;
  float wsum = 1.0;
  for (int i = 1; i <= r; i++) {
    float w = exp(-float(i * i) / s2);
    vec2 a = vUv + uDir * float(i), b = vUv - uDir * float(i);
    a.y = min(a.y, uMaxV); b.y = min(b.y, uMaxV);
    acc += w * (texture(uSrc, a).rgb + texture(uSrc, b).rgb);
    wsum += 2.0 * w;
  }
  o = vec4(acc / wsum, 1.0);
}
"""

    /** Still, last pass after blurring: soften (mix to blur) or unsharp mask, then finish. */
    const val STILL_C = """#version 300 es
""" + CORE + """
uniform sampler2D uSrc;    // graded (pass A)
uniform sampler2D uBlur;   // blurred graded
uniform float uSoften;     // mix toward blur
uniform float uSharpen;    // unsharp amount
uniform vec2 uOrigin;
in vec2 vUv;
layout(location = 0) out vec4 o;
void main() {
  vec3 a = texture(uSrc, vUv).rgb;
  vec3 b = texture(uBlur, vUv).rgb;
  vec3 c = mix(a, b, uSoften);
  c = c + uSharpen * (a - b);
  o = vec4(lookFinish(c, uOrigin + gl_FragCoord.xy), 1.0);
}
"""

    /**
     * Gainmap pass at gainmap resolution: rebuild the HDR rendition from Google's base and gainmap,
     * grade SDR and HDR with the same look, and encode the new gain between them with Google's
     * own metadata (log2 ratio range, gamma, offsets).
     */
    const val GAIN = """#version 300 es
""" + CORE + """
uniform sampler2D uBase;     // encoded SDR, downsampled to gainmap size
uniform sampler2D uGain;     // Google's gainmap
uniform int uGainAlpha;      // 1: single channel (grey)
uniform vec3 uLogMin;
uniform vec3 uLogMax;
uniform vec3 uGamma;
uniform vec3 uEpsSdr;
uniform vec3 uEpsHdr;
in vec2 vUv;
layout(location = 0) out vec4 o;
void main() {
  vec3 base = texture(uBase, vUv).rgb;
  vec4 gs = texture(uGain, vUv);
  vec3 g = uGainAlpha == 1 ? vec3(gs.r) : gs.rgb;
  vec3 sdr = eotf(base);
  vec3 gl = pow(max(g, 0.0), 1.0 / uGamma);
  vec3 hdr = max((sdr + uEpsSdr) * exp2(mix(uLogMin, uLogMax, gl)) - uEpsHdr, 0.0);
  vec3 sdr2 = eotf(lookLut(base));
  vec3 hdr2 = lookHdr(hdr);
  vec3 range = max(uLogMax - uLogMin, vec3(1e-5));
  if (uGainAlpha == 1) {
    vec3 W = vec3(0.2126, 0.7152, 0.0722);
    float r = (dot(hdr2, W) + uEpsHdr.g) / (dot(sdr2, W) + uEpsSdr.g);
    float e = clamp((log2(max(r, 1e-6)) - uLogMin.g) / range.g, 0.0, 1.0);
    e = pow(e, uGamma.g);
    o = vec4(e, e, e, e);
  } else {
    vec3 r = (hdr2 + uEpsHdr) / (sdr2 + uEpsSdr);
    vec3 e = clamp((log2(max(r, vec3(1e-6))) - uLogMin) / range, 0.0, 1.0);
    o = vec4(pow(e, uGamma), 1.0);
  }
}
"""
}
