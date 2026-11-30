precision mediump float;
varying vec2 vTextureCoord;
uniform sampler2D sTexture;
uniform float uProgress;
uniform float ratio;
#define progress uProgress

vec4 getFromColor(vec2 uv) {
    if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) return vec4(0.0);
    return texture2D(sTexture, vec2(uv.x * 0.5, uv.y));
}
vec4 getToColor(vec2 uv) {
    if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) return vec4(0.0);
    return texture2D(sTexture, vec2(0.5 + uv.x * 0.5, uv.y));
}







const int layers = 5;

const float colorful = 0.7;

const float shadow = 0.6;

const vec4 paper = vec4(0.97, 0.94, 0.88, 1.0);

const float MAX_LAYERS = 8.0;

const float STACKED = 0.74;
const float SLIDE = 0.2;

const float LIFT = 3.0;
const vec2 SHADOW = vec2(0.012, -0.018);

const float CUT = 0.012;
const float SHADOW_CUT = 0.05;


const float BLUR = 0.004;
const float SHADOW_BLUR = 0.01;
const float EDGE = 0.0015;

float luma(vec4 c) {
  return dot(c.rgb, vec3(0.299, 0.587, 0.114));
}

float plHash(vec2 p) {
  vec3 p3 = fract(vec3(p.xyx) * 0.1031);
  p3 += dot(p3, p3.yzx + 33.33);
  return fract((p3.x + p3.y) * p3.z);
}

float grain(vec2 p) {
  vec2 i = floor(p);
  vec2 f = fract(p);
  f = f * f * (3.0 - 2.0 * f);
  return mix(
    mix(plHash(i), plHash(i + vec2(1.0, 0.0)), f.x),
    mix(plHash(i + vec2(0.0, 1.0)), plHash(i + vec2(1.0, 1.0)), f.x),
    f.y
  );
}

vec2 mirror(vec2 v) {
  return 1.0 - abs(1.0 - mod(v, 2.0));
}

float softLuma(vec2 p, vec4 c, float radius, vec2 aspect) {
  vec2 r = radius / aspect;
  float l = luma(c);
  l += luma(getToColor(mirror(p + r * vec2(0.0, 1.0))));
  l += luma(getToColor(mirror(p + r * vec2(0.866, -0.5))));
  l += luma(getToColor(mirror(p + r * vec2(-0.866, -0.5))));
  return l / 4.0;
}

float cut(float k, float n, float l, float soft) {
  if (k < 0.5) return 1.0;
  float thr = k / n;
  return smoothstep(thr - soft, thr + soft, l);
}

vec4 transition(vec2 uv) {
  float n = clamp(float(layers), 2.0, MAX_LAYERS);
  float sh = clamp(shadow, 0.0, 1.0);
  vec2 aspect = vec2(ratio, 1.0);
  vec2 shadowOffset = SHADOW / aspect;
  float toPhoto = smoothstep(STACKED - 0.03, 1.0, progress);


  vec4 rest = getToColor(uv);
  float restLuma = 0.0;
  vec4 restShadowColor = vec4(0.0);
  float restShadow = 0.0;
  float n1 = n - 1.0;

  float slide = min(SLIDE, 2.0 * STACKED / (n1 + 2.0));
  float spacing = (STACKED - slide) / n1;
  if (progress >= slide) {
    restLuma = softLuma(uv, rest, BLUR, aspect);
    vec2 ps = uv - shadowOffset;
    restShadowColor = getToColor(mirror(ps));
    restShadow = softLuma(ps, restShadowColor, SHADOW_BLUR, aspect);
  }

  vec4 color = getFromColor(uv);
  // GLSL ES 1.00 requires a compile-time-bounded integer loop index.
  for (int layer = 0; layer < 8; layer++) {
    float k = float(layer);
    if (k < n) {
      float t = clamp((progress - k * spacing) / slide, 0.0, 1.0);
      if (t > 0.0) {
        float e = 1.0 - (1.0 - t) * (1.0 - t) * (1.0 - t);
        float lift = 1.0 - smoothstep(0.5, 1.0, t);
        vec2 q = (uv - 0.5) / (1.0 + 0.03 * lift) + 0.5;
        q.y -= (1.0 - e) * 1.15;
        vec2 so = shadowOffset * (1.0 + LIFT * lift);
        vec4 src = rest;
        float l = restLuma;
        float ls = restShadow;
        float shadowAlpha = restShadowColor.a;
        if (t < 1.0) {
          src = getToColor(mirror(q));
          l = softLuma(q, src, BLUR, aspect);
          vec4 cs = getToColor(mirror(q - so));
          ls = softLuma(q - so, cs, SHADOW_BLUR, aspect);
          shadowAlpha = cs.a;
        }
        float m = cut(k, n, l, CUT) * src.a * smoothstep(-EDGE, EDGE, q.y);
        float s = cut(k, n, ls, SHADOW_CUT) * shadowAlpha * smoothstep(-EDGE, EDGE, q.y - so.y);
        color.rgb *= 1.0 - sh * (1.0 - toPhoto) * (0.7 - 0.35 * lift) * s * (1.0 - m);


        float level = 0.25 + 0.75 * k / n1;
        vec3 plain = paper.rgb * level;
        vec3 tinted = clamp(level + 1.25 * (src.rgb - luma(src)), 0.0, 1.0);
        vec3 sheet = mix(plain, tinted, 0.9 * clamp(colorful, 0.0, 1.0));
        sheet *= 0.975 + 0.05 * grain(q * aspect * 160.0 + k * 37.0);
        color = mix(color, vec4(sheet, paper.a), m);
      }
    }
  }
  return mix(color, rest, toPhoto);
}


void main() {
    gl_FragColor = transition(vTextureCoord);
}
