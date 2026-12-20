package com.danzku.m5framegen

/**
 * Pipeline Shader GLSL ES 3.0 "Zero-Waste" khusus Mali-G57 MC2 (POCO M5):
 *  - Pass 1: Blit OES -> RGBA8 + Luma langsung di channel Alpha (.a)
 *  - Pass 2: Block Matching SAD 8x8 membaca .a langsung (tanpa FBO luma terpisah)
 *  - Pass 3: Interpolasi FP16 (mediump) + Smooth MV Blending + UI/HUD Static Guard
 *  - Pass 4: Presentasi frame asli (alpha = 1.0, tanpa blending)
 */
object FgShaders {

    const val VS_FULLSCREEN = """#version 300 es
out vec2 vUv;
void main() {
    vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
    vUv = p;
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}
"""

    const val FS_OES_BLIT_LUMA = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES uTex;
uniform mat4 uTexMatrix;
in vec2 vUv;
out vec4 o;
void main() {
    vec2 uv = (uTexMatrix * vec4(vUv, 0.0, 1.0)).xy;
    vec3 rgb = texture(uTex, uv).rgb;
    float luma = dot(rgb, vec3(0.299, 0.587, 0.114));
    o = vec4(rgb, luma);
}
"""

    const val FS_MV_SAD = """#version 300 es
precision mediump float;
precision mediump int;
uniform sampler2D uCur;
uniform sampler2D uPrev;
uniform vec2 uMvGrid;
uniform vec2 uTexelStep;
out vec4 o;

const float R = 6.0;

float sadAt(vec2 baseUv, vec2 offUv) {
    float s = 0.0;
    for (int j = 0; j < 3; j++) {
        for (int i = 0; i < 3; i++) {
            vec2 sp = baseUv + vec2(float(i - 1), float(j - 1)) * uTexelStep;
            s += abs(texture(uCur, sp).a - texture(uPrev, sp + offUv).a);
        }
    }
    return s;
}

void main() {
    vec2 baseUv = gl_FragCoord.xy / uMvGrid;
    float best = 10.0;
    vec2 bestD = vec2(0.0);

    for (float dy = -R; dy <= R; dy += 2.0) {
        for (float dx = -R; dx <= R; dx += 2.0) {
            float s = sadAt(baseUv, vec2(dx, dy) * uTexelStep) + 0.008 * (abs(dx) + abs(dy));
            if (s < best) { best = s; bestD = vec2(dx, dy); }
        }
    }

    vec2 ct = bestD;
    for (float dy = -1.0; dy <= 1.0; dy += 1.0) {
        for (float dx = -1.0; dx <= 1.0; dx += 1.0) {
            if (dx == 0.0 && dy == 0.0) continue;
            vec2 d = clamp(ct + vec2(dx, dy), vec2(-R), vec2(R));
            float s = sadAt(baseUv, d * uTexelStep) + 0.008 * (abs(d.x) + abs(d.y));
            if (s < best) { best = s; bestD = d; }
        }
    }

    o = vec4((bestD.x + R) / (2.0 * R), (bestD.y + R) / (2.0 * R), clamp(best / 3.0, 0.0, 1.0), 1.0);
}
"""

    const val FS_INTERP = """#version 300 es
precision mediump float;
uniform sampler2D uPrev;
uniform sampler2D uCur;
uniform sampler2D uMv;
uniform vec2 uTexelStep;
uniform float uT;
uniform float uUiGuard;
in vec2 vUv;
out vec4 o;

const float R = 6.0;

vec2 decodeMv(vec2 raw) {
    return (raw * 2.0 * R - R) * uTexelStep;
}

void main() {
    vec3 rawPrev = texture(uPrev, vUv).rgb;
    vec3 rawCur  = texture(uCur, vUv).rgb;

    if (uUiGuard > 0.5) {
        vec3 sdiff = abs(rawPrev - rawCur);
        if (sdiff.r + sdiff.g + sdiff.b < 0.042) {
            o = vec4(mix(rawPrev, rawCur, uT), 1.0);
            return;
        }
    }

    vec2 mvSmooth = decodeMv(texture(uMv, vUv).rg);
    vec3 a = texture(uPrev, clamp(vUv + mvSmooth * uT, 0.0, 1.0)).rgb;
    vec3 c = texture(uCur,  clamp(vUv - mvSmooth * (1.0 - uT), 0.0, 1.0)).rgb;

    vec3 dfMv = abs(a - c);
    float errMv = dfMv.r + dfMv.g + dfMv.b;
    vec3 dfZero = abs(rawPrev - rawCur);
    float errZero = dfZero.r + dfZero.g + dfZero.b + 0.02;

    vec3 warped = (errMv <= errZero) ? mix(a, c, uT) : mix(rawPrev, rawCur, uT);
    float bestE = min(errMv, errZero);
    vec3 fb = (uT < 0.5) ? rawPrev : rawCur;
    o = vec4(mix(warped, fb, smoothstep(0.26, 0.80, bestE)), 1.0);
}
"""

    const val FS_PRESENT = """#version 300 es
precision mediump float;
uniform sampler2D uTex;
in vec2 vUv;
out vec4 o;
void main() {
    o = vec4(texture(uTex, vUv).rgb, 1.0);
}
"""
}
