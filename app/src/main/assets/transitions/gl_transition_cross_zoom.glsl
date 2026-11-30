precision mediump float;
varying vec2 vTextureCoord;
uniform sampler2D sTexture;
uniform float uProgress;

void main() {
    vec2 uv = clamp(vTextureCoord, 0.0, 1.0);
    float p = clamp(uProgress, 0.0, 1.0);
    vec2 center = vec2(0.5);
    float zoomFrom = 1.0 + 0.22 * p;
    float zoomTo = 1.22 - 0.22 * p;
    vec2 fromUv = (uv - center) / zoomFrom + center;
    vec2 toUv = (uv - center) / zoomTo + center;
    vec4 fromColor = texture2D(sTexture, vec2(clamp(fromUv.x, 0.0, 1.0) * 0.5, clamp(fromUv.y, 0.0, 1.0)));
    vec4 toColor = texture2D(sTexture, vec2(0.5 + clamp(toUv.x, 0.0, 1.0) * 0.5, clamp(toUv.y, 0.0, 1.0)));
    float blend = smoothstep(0.0, 1.0, p);
    gl_FragColor = mix(fromColor, toColor, blend);
}
