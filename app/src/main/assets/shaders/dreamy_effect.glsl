precision highp float;

varying vec2 vTextureCoord;
uniform sampler2D sTexture;
uniform float uIntensity;
uniform float uHasColorGrade;
uniform float uBlurRadius;
uniform float uWarmth;
uniform float uEffectMode;
uniform float uEffectTime;
uniform float uSoftFocus;
uniform float uPullInZoom;
uniform float uAnimationZoom;
uniform float uPullInBlur;
uniform float uPullInFade;
uniform float uExposure;
uniform float uContrast;
uniform float uHighlights;
uniform float uShadows;
uniform float uWhites;
uniform float uBlacks;
uniform float uTemperature;
uniform float uTint;
uniform float uVibrance;
uniform float uSaturation;
uniform float uTexture;
uniform float uClarity;
uniform float uDehaze;
uniform float uVignette;
uniform float uGrain;
uniform float uSharpening;
uniform float uNoiseReduction;
uniform float uRedHue;
uniform float uRedSaturation;
uniform float uRedLuminance;
uniform float uOrangeHue;
uniform float uOrangeSaturation;
uniform float uOrangeLuminance;
uniform float uYellowHue;
uniform float uYellowSaturation;
uniform float uYellowLuminance;
uniform float uGreenHue;
uniform float uGreenSaturation;
uniform float uGreenLuminance;
uniform float uAquaHue;
uniform float uAquaSaturation;
uniform float uAquaLuminance;
uniform float uBlueHue;
uniform float uBlueSaturation;
uniform float uBlueLuminance;
uniform float uPurpleHue;
uniform float uPurpleSaturation;
uniform float uPurpleLuminance;
uniform float uMagentaHue;
uniform float uMagentaSaturation;
uniform float uMagentaLuminance;

vec3 screenBlend(vec3 baseColor, vec3 glowColor) {
    return 1.0 - ((1.0 - baseColor) * (1.0 - glowColor));
}

float luminanceOf(vec3 color) {
    return dot(color, vec3(0.2126, 0.7152, 0.0722));
}


vec3 rgbToHsv(vec3 c) {
    vec4 K = vec4(0.0, -1.0 / 3.0, 2.0 / 3.0, -1.0);
    vec4 p = mix(vec4(c.bg, K.wz), vec4(c.gb, K.xy), step(c.b, c.g));
    vec4 q = mix(vec4(p.xyw, c.r), vec4(c.r, p.yzx), step(p.x, c.r));
    float d = q.x - min(q.w, q.y);
    float e = 1.0e-10;
    return vec3(abs(q.z + (q.w - q.y) / (6.0 * d + e)), d / (q.x + e), q.x);
}
vec3 hsvToRgb(vec3 c) {
    vec3 p = abs(fract(c.xxx + vec3(0.0, 2.0 / 3.0, 1.0 / 3.0)) * 6.0 - 3.0);
    return c.z * mix(vec3(1.0), clamp(p - 1.0, 0.0, 1.0), c.y);
}

vec3 rgbToHsl(vec3 c) {
    float maxC = max(c.r, max(c.g, c.b));
    float minC = min(c.r, min(c.g, c.b));
    float l = (maxC + minC) * 0.5;
    float d = maxC - minC;
    if (d < 0.00001) return vec3(0.0, 0.0, l);

    float sum = maxC + minC;
    float sat = l > 0.5 ? d / max(2.0 - sum, 0.00001)
                        : d / max(sum, 0.00001);
    float h;
    if (maxC == c.r) {
        h = (c.g - c.b) / d + (c.g < c.b ? 6.0 : 0.0);
    } else if (maxC == c.g) {
        h = (c.b - c.r) / d + 2.0;
    } else {
        h = (c.r - c.g) / d + 4.0;
    }
    return vec3(h / 6.0, sat, l);
}

float hslHueToRgb(float p, float q, float t) {
    if (t < 0.0) t += 1.0;
    if (t > 1.0) t -= 1.0;
    if (t < 1.0 / 6.0) return p + (q - p) * 6.0 * t;
    if (t < 1.0 / 2.0) return q;
    if (t < 2.0 / 3.0) return p + (q - p) * (2.0 / 3.0 - t) * 6.0;
    return p;
}

vec3 hslToRgb(vec3 hsl) {
    float h = fract(hsl.x + 1.0);
    float sat = clamp(hsl.y, 0.0, 1.0);
    float light = clamp(hsl.z, 0.0, 1.0);
    if (sat < 0.00001) return vec3(light);
    float q = light < 0.5 ? light * (1.0 + sat)
                          : light + sat - light * sat;
    float p = 2.0 * light - q;
    return vec3(
        hslHueToRgb(p, q, h + 1.0 / 3.0),
        hslHueToRgb(p, q, h),
        hslHueToRgb(p, q, h - 1.0 / 3.0)
    );
}

float circularHueDistance(float a, float b) {
    float d = abs(a - b);
    return min(d, 1.0 - d);
}

float selectiveHueWeight(float hue, float center, float radius) {
    float d = circularHueDistance(hue, center);
    if (d >= radius) return 0.0;
    float t = clamp(d / radius, 0.0, 1.0);
    // Raised-cosine feather: smooth edge with no hard transition between bands.
    return 0.5 * (1.0 + cos(t * 3.14159265));
}

vec3 applyColorCorrection(vec3 color) {
    vec3 hsl = rgbToHsl(clamp(color, 0.0, 1.0));

    // Protect near-neutral pixels from codec chroma noise and color speckles.
    float satGate = smoothstep(0.03, 0.16, hsl.y);
    if (satGate <= 0.001) return color;

    float hueDelta = 0.0;
    float satDelta = 0.0;
    float lumDelta = 0.0;

    // All masks are evaluated from the ORIGINAL hue. This avoids the old
    // sequential in-place hue edits changing which later channel is selected.
    float w;
    w = selectiveHueWeight(hsl.x, 0.0000, 0.095);
    hueDelta += uRedHue * 0.001667 * w;
    satDelta += uRedSaturation * 0.01 * w;
    lumDelta += uRedLuminance * 0.01 * w;

    w = selectiveHueWeight(hsl.x, 0.0833, 0.085);
    hueDelta += uOrangeHue * 0.001667 * w;
    satDelta += uOrangeSaturation * 0.01 * w;
    lumDelta += uOrangeLuminance * 0.01 * w;

    w = selectiveHueWeight(hsl.x, 0.1667, 0.100);
    hueDelta += uYellowHue * 0.001667 * w;
    satDelta += uYellowSaturation * 0.01 * w;
    lumDelta += uYellowLuminance * 0.01 * w;

    w = selectiveHueWeight(hsl.x, 0.3333, 0.165);
    hueDelta += uGreenHue * 0.001667 * w;
    satDelta += uGreenSaturation * 0.01 * w;
    lumDelta += uGreenLuminance * 0.01 * w;

    w = selectiveHueWeight(hsl.x, 0.5000, 0.165);
    hueDelta += uAquaHue * 0.001667 * w;
    satDelta += uAquaSaturation * 0.01 * w;
    lumDelta += uAquaLuminance * 0.01 * w;

    w = selectiveHueWeight(hsl.x, 0.6667, 0.140);
    hueDelta += uBlueHue * 0.001667 * w;
    satDelta += uBlueSaturation * 0.01 * w;
    lumDelta += uBlueLuminance * 0.01 * w;

    w = selectiveHueWeight(hsl.x, 0.7778, 0.115);
    hueDelta += uPurpleHue * 0.001667 * w;
    satDelta += uPurpleSaturation * 0.01 * w;
    lumDelta += uPurpleLuminance * 0.01 * w;

    w = selectiveHueWeight(hsl.x, 0.9028, 0.110);
    hueDelta += uMagentaHue * 0.001667 * w;
    satDelta += uMagentaSaturation * 0.01 * w;
    lumDelta += uMagentaLuminance * 0.01 * w;

    hsl.x = fract(hsl.x + hueDelta * satGate + 1.0);
    hsl.y = clamp(hsl.y * (1.0 + satDelta * satGate), 0.0, 1.0);

    float lumFactor = lumDelta * 0.45 * satGate;
    if (lumFactor >= 0.0) {
        hsl.z += (1.0 - hsl.z) * lumFactor * hsl.z * 2.0;
    } else {
        hsl.z *= (1.0 + lumFactor);
    }
    hsl.z = clamp(hsl.z, 0.0, 1.0);

    return clamp(hslToRgb(hsl), 0.0, 1.0);
}

// sRGB transfer functions: light controls are calculated in linear light,
 // while the rest of the existing color pipeline continues to use sRGB.
vec3 gradingSrgbToLinear(vec3 c) {
    vec3 low = c / 12.92;
    vec3 high = pow((c + 0.055) / 1.055, vec3(2.4));
    // GLSL ES 1.00 compatibility: mix() requires a float selector,
    // so build an explicit per-channel mask instead of passing bvec3.
    vec3 lowMask = 1.0 - step(vec3(0.04045), c);
    return mix(high, low, lowMask);
}
vec3 gradingLinearToSrgb(vec3 c) {
    vec3 low = c * 12.92;
    vec3 high = 1.055 * pow(max(c, vec3(0.0)), vec3(1.0 / 2.4)) - 0.055;
    vec3 lowMask = 1.0 - step(vec3(0.0031308), c);
    return mix(high, low, lowMask);
}

vec3 applyColorGrading(vec3 color) {
    // Work in linear light for white balance and tonal controls.
    vec3 c = gradingSrgbToLinear(clamp(color, 0.0, 1.0));

    // 1. Temperature & Tint white balance.
    // Balanced channel gains are followed by luminance compensation so
    // neutral exposure does not drift as the white balance is adjusted.
    float initialLuma = max(dot(c, vec3(0.2126, 0.7152, 0.0722)), 0.00001);
    float temp = clamp(uTemperature / 100.0, -1.0, 1.0);
    float tint = clamp(uTint / 100.0, -1.0, 1.0);
    vec3 wbGain = vec3(
        1.0 + temp * 0.32 + tint * 0.10,
        1.0 - tint * 0.24,
        1.0 - temp * 0.36 + tint * 0.10
    );
    c *= max(wbGain, vec3(0.1));
    float wbLuma = max(dot(c, vec3(0.2126, 0.7152, 0.0722)), 0.00001);
    c *= mix(1.0, initialLuma / wbLuma, 0.85);

    // 2. Exposure is measured in EV stops: +1 EV doubles linear light.
    c *= exp2(clamp(uExposure, -2.0, 2.0));

    // 3. Independent tonal masks for Shadows, Highlights, Whites and Blacks.
    float luma = max(dot(c, vec3(0.2126, 0.7152, 0.0722)), 0.00001);
    float shadowMask = 1.0 - smoothstep(0.025, 0.48, luma);
    float highlightMask = smoothstep(0.32, 0.92, luma);
    float whiteMask = smoothstep(0.58, 1.12, luma);
    float blackMask = 1.0 - smoothstep(0.015, 0.34, luma);

    float targetLuma = luma;
    float shadowAmount = clamp(uShadows / 100.0, -1.0, 1.0);
    float highlightAmount = clamp(uHighlights / 100.0, -1.0, 1.0);
    float whiteAmount = clamp(uWhites / 100.0, -1.0, 1.0);
    float blackAmount = clamp(uBlacks / 100.0, -1.0, 1.0);

    targetLuma += shadowAmount * 0.62 * shadowMask *
        (shadowAmount >= 0.0 ? (1.0 - luma) : luma);
    targetLuma += highlightAmount * 0.48 * highlightMask *
        (highlightAmount >= 0.0 ? (1.0 - luma) : luma);
    targetLuma += whiteAmount * 0.38 * whiteMask *
        (whiteAmount >= 0.0 ? (1.0 - targetLuma) : targetLuma);
    targetLuma += blackAmount * 0.32 * blackMask *
        (blackAmount >= 0.0 ? (1.0 - targetLuma) : targetLuma);
    targetLuma = max(targetLuma, 0.0);

    // 4. Contrast pivots around middle gray in linear-light space.
    float contrastAmount = clamp(uContrast / 100.0, -1.0, 1.0);
    float contrastFactor = contrastAmount >= 0.0
        ? 1.0 + contrastAmount * 1.45
        : 1.0 / (1.0 + abs(contrastAmount) * 1.45);
    targetLuma = max((targetLuma - 0.18) * contrastFactor + 0.18, 0.0);

    float ratio = clamp(targetLuma / luma, 0.0, 8.0);
    c *= ratio;

    // Soft highlight shoulder; preserve headroom for the later gamut stage.
    c = max(c, vec3(0.0));
    c = c / (1.0 + max(c - vec3(1.0), vec3(0.0)) * 0.65);
    c = gradingLinearToSrgb(c);

    // 5. Vibrance: favor muted colors and gently protect warm skin-like hues.
    float maxC = max(c.r, max(c.g, c.b));
    float minC = min(c.r, min(c.g, c.b));
    float currentSat = maxC > 0.0001 ? (maxC - minC) / maxC : 0.0;
    vec3 hsv = rgbToHsv(c);
    float hueDistance = abs(fract(hsv.x - 0.075 + 0.5) - 0.5);
    float warmHueMask = 1.0 - smoothstep(0.035, 0.105, hueDistance);
    float skinSatMask = smoothstep(0.12, 0.28, hsv.y) *
        (1.0 - smoothstep(0.72, 0.90, hsv.y));
    float skinLumaMask = smoothstep(0.08, 0.22, luminanceOf(c)) *
        (1.0 - smoothstep(0.88, 0.99, luminanceOf(c)));
    float skinProtect = warmHueMask * skinSatMask * skinLumaMask;
    float vibrance = clamp(uVibrance / 100.0, -1.0, 1.0);
    float vibranceMask = (1.0 - clamp(currentSat, 0.0, 1.0)) *
        (1.0 - skinProtect * 0.55);
    float vibranceMultiplier = vibrance >= 0.0
        ? 1.0 + vibrance * 1.15 * vibranceMask
        : 1.0 + vibrance * 0.75;
    float colorLuma = luminanceOf(c);
    c = mix(vec3(colorLuma), c, max(vibranceMultiplier, 0.0));

    // 6. Global saturation: restrained boost, full desaturation at -100.
    float saturation = clamp(uSaturation / 100.0, -1.0, 1.0);
    float saturationLuma = luminanceOf(c);
    float saturationMultiplier = saturation >= 0.0
        ? 1.0 + saturation * 0.85
        : 1.0 + saturation;
    c = mix(vec3(saturationLuma), c, max(saturationMultiplier, 0.0));

    // 7. Chroma compression: bring out-of-gamut colors back toward their
    // luminance instead of independently clipping RGB channels.
    float gamutLuma = luminanceOf(c);
    vec3 chroma = c - vec3(gamutLuma);
    float gamutScale = 1.0;
    if (chroma.r > 0.00001) gamutScale = min(gamutScale, (1.0 - gamutLuma) / chroma.r);
    else if (chroma.r < -0.00001) gamutScale = min(gamutScale, (0.0 - gamutLuma) / chroma.r);
    if (chroma.g > 0.00001) gamutScale = min(gamutScale, (1.0 - gamutLuma) / chroma.g);
    else if (chroma.g < -0.00001) gamutScale = min(gamutScale, (0.0 - gamutLuma) / chroma.g);
    if (chroma.b > 0.00001) gamutScale = min(gamutScale, (1.0 - gamutLuma) / chroma.b);
    else if (chroma.b < -0.00001) gamutScale = min(gamutScale, (0.0 - gamutLuma) / chroma.b);
    c = vec3(gamutLuma) + chroma * clamp(gamutScale, 0.0, 1.0);

    // Existing dehaze behavior remains after the color controls.
    c = (c - vec3(0.5)) * (1.0 + uDehaze * 0.005) + vec3(0.5);
    return clamp(c, 0.0, 1.0);
}

void main() {
    float combinedZoom = max(uPullInZoom * uAnimationZoom, 0.01);
    vec2 rawSampleCoord = (vTextureCoord - vec2(0.5)) / combinedZoom + vec2(0.5);
    if (uEffectMode > 2.5 && uEffectMode < 3.5 && uIntensity > 0.001) {
        float t = uEffectTime;
        float amount = clamp(uIntensity, 0.0, 1.0);
        rawSampleCoord += vec2(sin(t * 37.0) * 0.010 + sin(t * 61.0) * 0.004,
            cos(t * 43.0) * 0.009 + sin(t * 71.0) * 0.003) * amount;
    }
    float zoomInside = step(0.0, rawSampleCoord.x) * step(rawSampleCoord.x, 1.0) *
        step(0.0, rawSampleCoord.y) * step(rawSampleCoord.y, 1.0);
    vec2 sampleCoord = clamp(rawSampleCoord, 0.0, 1.0);
    vec4 sharpSample = texture2D(sTexture, sampleCoord) * zoomInside;

    // Jalur normal tanpa efek: hentikan sebelum 8 texture sample tambahan.
    // Sebelumnya shader baru melakukan early-out setelah menghitung pullBlurred,
    // padahal seluruh sampel itu tidak dipakai saat semua parameter efek nol.
    if (uIntensity <= 0.001 && uHasColorGrade < 0.5 &&
        uPullInBlur <= 0.001 && uPullInFade <= 0.001 &&
        abs(uPullInZoom - 1.0) <= 0.001 && abs(uAnimationZoom - 1.0) <= 0.001) {
        gl_FragColor = sharpSample;
        return;
    }

    vec2 pullStep = vec2(0.003 + uPullInBlur * 0.012);
    vec3 pullBlurred = sharpSample.rgb * 0.20;
    pullBlurred += texture2D(sTexture, clamp(sampleCoord + vec2(pullStep.x, 0.0), 0.0, 1.0)).rgb * 0.12;
    pullBlurred += texture2D(sTexture, clamp(sampleCoord - vec2(pullStep.x, 0.0), 0.0, 1.0)).rgb * 0.12;
    pullBlurred += texture2D(sTexture, clamp(sampleCoord + vec2(0.0, pullStep.y), 0.0, 1.0)).rgb * 0.12;
    pullBlurred += texture2D(sTexture, clamp(sampleCoord - vec2(0.0, pullStep.y), 0.0, 1.0)).rgb * 0.12;
    pullBlurred += texture2D(sTexture, clamp(sampleCoord + pullStep, 0.0, 1.0)).rgb * 0.08;
    pullBlurred += texture2D(sTexture, clamp(sampleCoord - pullStep, 0.0, 1.0)).rgb * 0.08;
    pullBlurred += texture2D(sTexture, clamp(sampleCoord + vec2(pullStep.x, -pullStep.y), 0.0, 1.0)).rgb * 0.08;
    pullBlurred += texture2D(sTexture, clamp(sampleCoord + vec2(-pullStep.x, pullStep.y), 0.0, 1.0)).rgb * 0.08;
    vec4 sampled = vec4(mix(sharpSample.rgb, pullBlurred, clamp(uPullInBlur, 0.0, 1.0)), sharpSample.a);
    // Fade transisi diarahkan ke hitam agar preview dan hasil export konsisten.
    sampled.rgb *= 1.0 - clamp(uPullInFade, 0.0, 1.0);

    vec3 graded = applyColorCorrection(applyColorGrading(sampled.rgb));

    // Local contrast/detail controls use a compact neighborhood kernel.
    vec2 detailStep = vec2(0.0015);
    vec3 neighbor = (
        texture2D(sTexture, clamp(sampleCoord + vec2(detailStep.x, 0.0), 0.0, 1.0)).rgb +
        texture2D(sTexture, clamp(sampleCoord - vec2(detailStep.x, 0.0), 0.0, 1.0)).rgb +
        texture2D(sTexture, clamp(sampleCoord + vec2(0.0, detailStep.y), 0.0, 1.0)).rgb +
        texture2D(sTexture, clamp(sampleCoord - vec2(0.0, detailStep.y), 0.0, 1.0)).rgb
    ) * 0.25;
    vec3 detail = sampled.rgb - neighbor;
    graded += detail * (uTexture * 0.012 + uClarity * 0.018 + uSharpening * 0.022);
    graded = mix(graded, neighbor, clamp(uNoiseReduction * 0.01, 0.0, 0.85));

    vec2 gradeCenter = sampleCoord - vec2(0.5);
    float vignetteMask = clamp(dot(gradeCenter, gradeCenter) * 2.0, 0.0, 1.0);
    graded *= 1.0 - uVignette * 0.006 * vignetteMask;

    float noise = fract(sin(dot(gl_FragCoord.xy, vec2(12.9898, 78.233))) * 43758.5453) - 0.5;
    graded += noise * uGrain * 0.0015;
    vec4 original = vec4(clamp(graded, 0.0, 1.0), sampled.a);

    // Mode 1: Black & White — dipertahankan seperti versi stabil.
    if (uEffectMode > 0.5 && uEffectMode < 1.5) {
        float luminance = dot(original.rgb, vec3(0.2126, 0.7152, 0.0722));
        float monochrome = clamp((luminance - 0.5) * 1.12 + 0.5, 0.0, 1.0);
        gl_FragColor = vec4(mix(original.rgb, vec3(monochrome), clamp(uIntensity, 0.0, 1.0)), original.a);
        return;
    }

    // Shake hanya menggeser frame; jangan jatuh ke jalur Dreamy/blur.
    if (uEffectMode > 2.5 && uEffectMode < 3.5) {
        gl_FragColor = original;
        return;
    }

    vec2 r = vec2(max(uBlurRadius, 0.0005));
    vec3 blurred = original.rgb * 0.25;
    blurred += texture2D(sTexture, clamp(sampleCoord + vec2( r.x, 0.0), 0.0, 1.0)).rgb * 0.125;
    blurred += texture2D(sTexture, clamp(sampleCoord + vec2(-r.x, 0.0), 0.0, 1.0)).rgb * 0.125;
    blurred += texture2D(sTexture, clamp(sampleCoord + vec2(0.0,  r.y), 0.0, 1.0)).rgb * 0.125;
    blurred += texture2D(sTexture, clamp(sampleCoord + vec2(0.0, -r.y), 0.0, 1.0)).rgb * 0.125;
    blurred += texture2D(sTexture, clamp(sampleCoord + r, 0.0, 1.0)).rgb * 0.0625;
    blurred += texture2D(sTexture, clamp(sampleCoord - r, 0.0, 1.0)).rgb * 0.0625;
    blurred += texture2D(sTexture, clamp(sampleCoord + vec2(r.x, -r.y), 0.0, 1.0)).rgb * 0.0625;
    blurred += texture2D(sTexture, clamp(sampleCoord + vec2(-r.x, r.y), 0.0, 1.0)).rgb * 0.0625;

    float strength = clamp(uIntensity, 0.0, 1.0);
    float focus = clamp(uSoftFocus, 0.0, 1.0);

    if (uEffectMode > 3.5 && uEffectMode < 4.5) {
        // Chromatic Radial Zoom Blur:
        // pusat tetap relatif tajam, sedangkan blur dan pecahan RGB
        // memanjang mengikuti arah radial menuju/menjauhi tepi frame.
        vec2 radial = vTextureCoord - vec2(0.5);
        float radius = length(radial);
        vec2 direction = radius > 0.0001 ? radial / radius : vec2(0.0, 0.0);
        float edgeMask = smoothstep(0.04, 0.72, radius);
        // Skala diperbesar agar efek tetap terbaca pada layar ponsel.
        float zoomAmount = strength * (0.018 + focus * 0.065) * edgeMask;

        // Tarikan radial ringan membuat tepi terasa seperti zoom cepat.
        vec2 radialCoord = clamp(sampleCoord - direction * zoomAmount, 0.0, 1.0);
        float blurAmount = clamp(focus, 0.0, 1.0) * strength * edgeMask;
        vec2 blurStep = direction * (0.008 + focus * 0.075) * strength;

        vec3 radialBlur = texture2D(sTexture, radialCoord).rgb * 0.24;
        radialBlur += texture2D(sTexture, clamp(radialCoord - blurStep * 0.35, 0.0, 1.0)).rgb * 0.18;
        radialBlur += texture2D(sTexture, clamp(radialCoord - blurStep * 0.70, 0.0, 1.0)).rgb * 0.16;
        radialBlur += texture2D(sTexture, clamp(radialCoord - blurStep, 0.0, 1.0)).rgb * 0.14;
        radialBlur += texture2D(sTexture, clamp(radialCoord - blurStep * 1.35, 0.0, 1.0)).rgb * 0.12;
        radialBlur += texture2D(sTexture, clamp(radialCoord + blurStep * 0.45, 0.0, 1.0)).rgb * 0.10;
        radialBlur += texture2D(sTexture, clamp(radialCoord + blurStep * 0.90, 0.0, 1.0)).rgb * 0.06;

        // RGB split mengikuti arah radial; makin kuat di pinggir frame.
        float chromaAmount = (0.004 + uBlurRadius * 2.4) * edgeMask;
        vec2 chromaOffset = direction * chromaAmount;
        float red = texture2D(sTexture, clamp(radialCoord + chromaOffset, 0.0, 1.0)).r;
        float green = texture2D(sTexture, radialCoord).g;
        float blue = texture2D(sTexture, clamp(radialCoord - chromaOffset, 0.0, 1.0)).b;
        vec3 chromatic = vec3(red, green, blue);

        vec3 result = mix(original.rgb, radialBlur, blurAmount * 0.82);
        result = mix(result, chromatic, strength * (0.35 + edgeMask * 0.55));
        gl_FragColor = vec4(clamp(result, 0.0, 1.0), original.a);
        return;
    }

    // Mode 5: Jantung Bergetar — sapuan radial yang kuat dan kontinu.
    // Semua sampel membaca frame yang sama (spatial blur), bukan frame waktu berbeda.
    if (uEffectMode > 4.5 && uEffectMode < 5.5) {
        vec2 radial = vTextureCoord - vec2(0.5);
        float radius = length(radial);
        vec2 inward = radius > 0.0001 ? -radial / radius : vec2(0.0);
        float power = clamp(uIntensity, 0.0, 1.0);
        float lengthControl = clamp(uSoftFocus, 0.0, 1.0);
        float speedControl = clamp(uWarmth, 0.0, 1.0);
        float focusControl = clamp((uBlurRadius - 0.001) / 0.014, 0.0, 1.0);

        // Slider Area Fokus: nilai tinggi menjaga area tengah lebih luas dan tegas.
        float focusRadius = mix(0.30, 0.68, focusControl);
        float edge = smoothstep(0.025, focusRadius, radius);

        // Denyut mengatur panjang sapuan dengan gerakan halus, tanpa menggeser frame.
        float beatRate = mix(1.2, 5.8, speedControl);
        float beat = 0.5 + 0.5 * sin(uEffectTime * beatRate * 6.2831853);
        float pulse = 0.72 + 0.28 * beat;

        // Panjang sapuan lebih besar dan tetap responsif pada intensitas.
        float streakLength = (0.035 + lengthControl * 0.235) * (0.22 + power * 0.78) * pulse * edge;

        // 24 tap rapat dari titik tepi menuju pusat; akumulasi rata-rata menghindari siluet ganda.
        vec3 streak = vec3(0.0);
        float totalWeight = 0.0;
        for (int i = 0; i < 24; i++) {
            float t = (float(i) + 0.5) / 24.0;
            float weight = 0.72 + 0.28 * (1.0 - t);
            vec2 tapCoord = clamp(sampleCoord + inward * streakLength * t, 0.0, 1.0);
            streak += texture2D(sTexture, tapCoord).rgb * weight;
            totalWeight += weight;
        }
        streak /= max(totalWeight, 0.0001);

        // Slider Kekuatan mengendalikan intensitas sapuan secara langsung.
        float streakMix = edge * power * (0.72 + lengthControl * 0.25);
        vec3 result = mix(original.rgb, streak, clamp(streakMix, 0.0, 0.98));
        gl_FragColor = vec4(clamp(result, 0.0, 1.0), original.a);
        return;
    }

    // Mode 2: Cahaya Lembut. Diffusion veil yang menyatukan cahaya
    // dengan detail asli, bukan sekadar memberi tint warna.
    if (uEffectMode > 1.5 && uEffectMode < 2.5) {
        vec3 softBase = mix(original.rgb, blurred, focus * 0.72);
        vec3 brightSource = max(blurred - vec3(0.28), vec3(0.0));
        brightSource = brightSource * brightSource * 2.0;
        vec3 halo = screenBlend(softBase, brightSource * (0.45 + strength * 1.8));

        // Lapisan cahaya putih lembut, dengan sedikit kendali suhu warna.
        vec3 lightTint = mix(vec3(1.0, 0.91, 0.78), vec3(0.86, 0.93, 1.0), 1.0 - uWarmth);
        vec3 veil = mix(blurred, lightTint, 0.28 + focus * 0.18);
        vec3 result = mix(softBase, halo, 0.25 + strength * 0.48);
        result = screenBlend(result, veil * (0.10 + strength * 0.24));
        result = mix(result, vec3(1.0), strength * focus * 0.055);
        gl_FragColor = vec4(clamp(mix(original.rgb, result, strength), 0.0, 1.0), original.a);
        return;
    }

    // Mode 0: Dreamy berbasis pengurangan detail.
    // Blur dihitung dari sampel frame yang sama; tidak ada frame/objek tambahan.
    // Radius diperbesar agar perubahan detail benar-benar terlihat di preview dan export.
    vec2 dreamyStep = r * (2.2 + focus * 2.8);
    vec3 dreamyBlur = original.rgb * 0.24;
    dreamyBlur += texture2D(sTexture, clamp(sampleCoord + vec2(dreamyStep.x, 0.0), 0.0, 1.0)).rgb * 0.12;
    dreamyBlur += texture2D(sTexture, clamp(sampleCoord - vec2(dreamyStep.x, 0.0), 0.0, 1.0)).rgb * 0.12;
    dreamyBlur += texture2D(sTexture, clamp(sampleCoord + vec2(0.0, dreamyStep.y), 0.0, 1.0)).rgb * 0.12;
    dreamyBlur += texture2D(sTexture, clamp(sampleCoord - vec2(0.0, dreamyStep.y), 0.0, 1.0)).rgb * 0.12;
    dreamyBlur += texture2D(sTexture, clamp(sampleCoord + dreamyStep, 0.0, 1.0)).rgb * 0.07;
    dreamyBlur += texture2D(sTexture, clamp(sampleCoord - dreamyStep, 0.0, 1.0)).rgb * 0.07;
    dreamyBlur += texture2D(sTexture, clamp(sampleCoord + vec2(dreamyStep.x, -dreamyStep.y), 0.0, 1.0)).rgb * 0.07;
    dreamyBlur += texture2D(sTexture, clamp(sampleCoord + vec2(-dreamyStep.x, dreamyStep.y), 0.0, 1.0)).rgb * 0.07;

    // Intensity mengatur seberapa kuat detail asli dilembutkan.
    // Soft Focus menambah tingkat pengurangan detail secara terpisah.
    float detailReduction = clamp(strength * (0.28 + focus * 0.62), 0.0, 0.88);
    vec3 dreamy = mix(original.rgb, dreamyBlur, detailReduction);

    // Sedikit angkat midtone dari frame yang sama untuk karakter dreamy,
    // tanpa menambahkan sumber cahaya atau warna yang tidak ada di clip.
    float midtone = smoothstep(0.12, 0.82, luminanceOf(dreamy));
    dreamy = mix(dreamy, min(dreamy + vec3(0.035), vec3(1.0)), midtone * strength * 0.12);
    dreamy.r += uWarmth * 0.012 * strength;
    dreamy.b += (1.0 - uWarmth) * 0.008 * strength;

    gl_FragColor = vec4(clamp(dreamy, 0.0, 1.0), original.a);
}