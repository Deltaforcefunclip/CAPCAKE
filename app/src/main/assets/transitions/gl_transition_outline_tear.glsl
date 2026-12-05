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

// Procedural torn-paper edge. Unlike the original content-aware outline,
// this requires no repeated image sampling or nested per-pixel loops.
float tearEdge(float x) {
    return 0.5
        + 0.045 * sin(x * 7.5 + 0.4)
        + 0.018 * sin(x * 19.0 + 1.2)
        + 0.007 * sin(x * 43.0 + 0.7);
}

vec4 transition(vec2 uv) {
    float p = clamp(progress, 0.0, 1.0);
    float x = uv.x * ratio;
    float edge = tearEdge(x);
    float eased = p * p * (3.0 - 2.0 * p);
    float travel = 0.78 * eased;
    float signedDistance = uv.y - edge;
    float direction = signedDistance >= 0.0 ? 1.0 : -1.0;

    // One outgoing sample is enough: the two paper halves move away from
    // the tear line in opposite directions.
    vec2 sourceUv = vec2(uv.x, clamp(uv.y + direction * travel, 0.0, 1.0));
    vec4 tornSource = getFromColor(sourceUv);
    vec4 incoming = getToColor(uv);

    float distanceFromTear = abs(signedDistance);
    float gapHalfWidth = travel * 0.82;
    float gap = (1.0 - smoothstep(
        max(0.0, gapHalfWidth - 0.006),
        gapHalfWidth + 0.006,
        distanceFromTear
    )) * smoothstep(0.01, 0.22, p);

    float edgeDistance = abs(distanceFromTear - gapHalfWidth);
    float paperEdge = (1.0 - smoothstep(0.002, 0.014, edgeDistance))
        * smoothstep(0.02, 0.16, p);
    float shadowEdge = (1.0 - smoothstep(
        0.012, 0.055, abs(edgeDistance - 0.025)
    )) * smoothstep(0.02, 0.16, p);

    vec4 color = mix(tornSource, incoming, gap);
    color.rgb = mix(color.rgb, vec3(0.0), shadowEdge * 0.24);
    color.rgb = mix(color.rgb, vec3(1.0, 0.98, 0.94), paperEdge * 0.92);
    return mix(color, incoming, smoothstep(0.94, 1.0, p));
}

void main() {
    gl_FragColor = transition(vTextureCoord);
}
