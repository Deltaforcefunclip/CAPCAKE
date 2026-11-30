precision mediump float;
varying vec2 vTextureCoord;
uniform sampler2D sTexture;
uniform float uProgress;

void main() {
    vec2 uv = clamp(vTextureCoord, 0.0, 1.0);
    float p = clamp(uProgress, 0.0, 1.0);
    float peak = 1.0 - abs(2.0 * p - 1.0);
    float blockSize = mix(1.0 / 240.0, 1.0 / 22.0, peak);
    vec2 pixelUv = (floor(uv / blockSize) + 0.5) * blockSize;
    pixelUv = clamp(pixelUv, vec2(0.0), vec2(1.0));
    vec4 fromColor = texture2D(sTexture, vec2(pixelUv.x * 0.5, pixelUv.y));
    vec4 toColor = texture2D(sTexture, vec2(0.5 + pixelUv.x * 0.5, pixelUv.y));
    gl_FragColor = mix(fromColor, toColor, p);
}
