precision mediump float;
varying vec2 vTextureCoord;
uniform sampler2D sTexture;
uniform float uProgress;

// Packed input: outgoing clip on the left, incoming clip on the right.
// A soft vertical reveal sweeps from left to right.
void main() {
    vec2 uv = clamp(vTextureCoord, 0.0, 1.0);
    vec4 fromColor = texture2D(sTexture, vec2(uv.x * 0.5, uv.y));
    vec4 toColor = texture2D(sTexture, vec2(0.5 + uv.x * 0.5, uv.y));
    float progress = clamp(uProgress, 0.0, 1.0);
    float edge = mix(-0.08, 1.08, progress);
    float reveal = 1.0 - smoothstep(edge - 0.035, edge + 0.035, uv.x);
    gl_FragColor = mix(fromColor, toColor, reveal);
}
