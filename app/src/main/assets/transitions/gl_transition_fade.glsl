precision mediump float;
varying vec2 vTextureCoord;
uniform sampler2D sTexture;
uniform float uProgress;

// Packed input: outgoing clip on the left, incoming clip on the right.
void main() {
    vec2 uv = clamp(vTextureCoord, 0.0, 1.0);
    vec4 fromColor = texture2D(sTexture, vec2(uv.x * 0.5, uv.y));
    vec4 toColor = texture2D(sTexture, vec2(0.5 + uv.x * 0.5, uv.y));
    gl_FragColor = mix(fromColor, toColor, clamp(uProgress, 0.0, 1.0));
}
