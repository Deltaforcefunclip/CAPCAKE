precision mediump float;
varying vec2 vTextureCoord;
uniform sampler2D sTexture;
uniform float uProgress;

// Packed input: outgoing clip on the left, incoming clip on the right.
// Match the diagonal directional reveal used by the live GL preview.
void main() {
    vec2 uv = clamp(vTextureCoord, 0.0, 1.0);
    vec4 fromColor = texture2D(sTexture, vec2(uv.x * 0.5, uv.y));
    vec4 toColor = texture2D(sTexture, vec2(0.5 + uv.x * 0.5, uv.y));
    float p = clamp(uProgress, 0.0, 1.0);
    vec2 direction = normalize(vec2(1.0, -1.0));
    float edge = dot(direction, uv - vec2(0.5));
    float threshold = mix(-0.72, 0.72, p);
    float reveal = smoothstep(threshold - 0.035, threshold + 0.035, edge);
    gl_FragColor = mix(fromColor, toColor, reveal);
}
