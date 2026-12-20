package com.danzku.m5framegen

/**
 * Shader GLSL ES 3.0 yang dioptimalkan khusus untuk Mali-G57 MC2 (POCO M5 / Helio G99).
 * Pipeline 4-pass:
 *  1) OES -> 2D RGB texture
 *  2) 4-tap Box Downsample -> Luma (menghemat bandwidth memori Mali)
 *  3) Block Matching SAD 8x8 coarse-to-fine -> RG8 motion vector + B8 error
 *  4) Motion-Compensated Interpolation + Occlusion Fallback + Static UI Guard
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

    const val FS_OES_BLIT = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES uTex;
uniform mat4 uTexMatrix;
in vec2 vUv;
out vec4 o;
void main() {
    vec2 uv = (uTexMatrix * vec4(vUv, 0.0, 1.0)).xy;
    o = vec4(texture(uTex, uv).rgb, 1.0);
}
"""

    const val FS_LUMA_DOWN = """#version 300 es
precision mediump float;
uniform sampler2D uTex;
uniform vec2 uTexel;
in vec2 vUv;
out vec4 o;
float luma(vec2 uv) {
    return dot(texture(uTex, uv).rgb, vec3(0.299, 0.587, 0.114));
}
void main() {
    float s = luma(vUv + vec2(-1.0, -1.0) * uTexel)
            + luma(vUv + vec2( 1.0, -1.0) * uTexel)
            + luma(vUv + vec2(-1.0,  1.0) * uTexel)
            + luma(vUv + vec2( 1.0,  1.0) * uTexel);
    o = vec4(s * 0.25, 0.0, 0.0, 1.0);
}
"""

    const val FS_MV_SAD = """#version 300 es
precision highp float;
precision highp int;
precision highp sampler2D;

uniform sampler2D uCur;
uniform sampler2D uPrev;
uniform ivec2 uSize;
out vec4 o;

const int B = 8;
const int R = 8;

ivec2 cl(ivec2 p) {
    return clamp(p, ivec2(0), uSize - ivec2(1));
}

float sad(float c[16], ivec2 ob, ivec2 d) {
    float s = 0.0;
    for (int j = 0; j < 4; j++) {
        for (int i = 0; i < 4; i++) {
            s += abs(c[j * 4 + i] - texelFetch(uPrev, cl(ob + ivec2(i * 2, j * 2) + d), 0).r);
        }
    }
    return s + 0.014 * float(abs(d.x) + abs(d.y));
}

void main() {
    ivec2 ob = ivec2(gl_FragCoord.xy) * B;
    float c[16];
    for (int j = 0; j < 4; j++) {
        for (int i = 0; i < 4; i++) {
            c[j * 4 + i] = texelFetch(uCur, cl(ob + ivec2(i * 2, j * 2)), 0).r;
        }
    }

    float best = 1e9;
    ivec2 bv = ivec2(0);

    // Coarse search (step 2)
    for (int dy = -R; dy <= R; dy += 2) {
        for (int dx = -R; dx <= R; dx += 2) {
            float s = sad(c, ob, ivec2(dx, dy));
            if (s < best) {
                best = s;
                bv = ivec2(dx, dy);
            }
        }
    }

    // Fine refinement (+-1)
    ivec2 ct = bv;
    for (int dy = -1; dy <= 1; dy++) {
        for (int dx = -1; dx <= 1; dx++) {
            if (dx == 0 && dy == 0) continue;
            ivec2 d = clamp(ct + ivec2(dx, dy), ivec2(-R), ivec2(R));
            float s = sad(c, ob, d);
            if (s < best) {
                best = s;
                bv = d;
            }
        }
    }

    o = vec4(
        float(bv.x + R) / 255.0,
        float(bv.y + R) / 255.0,
        clamp(best / 4.0, 0.0, 1.0),
        1.0
    );
}
"""

    const val FS_INTERP = """#version 300 es
precision highp float;

uniform sampler2D uPrev;
uniform sampler2D uCur;
uniform sampler2D uMv;
uniform vec2 uLS;
uniform ivec2 uBN;
uniform float uT;
uniform float uUiGuard;

in vec2 vUv;
out vec4 o;

const float R = 8.0;
const float B = 8.0;

vec2 mvAt(ivec2 b) {
    b = clamp(b, ivec2(0), uBN - ivec2(1));
    vec4 m = texelFetch(uMv, b, 0);
    return (floor(m.rg * 255.0 + 0.5) - R) / uLS;
}

void main() {
    // Cek cepat piksel statis (UI / HUD / teks) agar tidak ikut berbayang
    vec3 rawPrev = texture(uPrev, vUv).rgb;
    vec3 rawCur = texture(uCur, vUv).rgb;
    if (uUiGuard > 0.5) {
        vec3 sdiff = abs(rawPrev - rawCur);
        float sd = sdiff.r + sdiff.g + sdiff.b;
        if (sd < 0.045) {
            o = vec4(mix(rawPrev, rawCur, uT), 1.0);
            return;
        }
    }

    ivec2 b = ivec2(floor(vUv * uLS / B));
    vec2 fr = fract(vUv * uLS / B);

    vec2 cand[4];
    cand[0] = mvAt(b);
    cand[1] = vec2(0.0);
    cand[2] = mvAt(b + ivec2(fr.x < 0.5 ? -1 : 1, 0));
    cand[3] = mvAt(b + ivec2(0, fr.y < 0.5 ? -1 : 1));

    vec3 bestA = rawPrev;
    vec3 bestC = rawCur;
    float bestE = 1e9;

    for (int k = 0; k < 4; k++) {
        vec2 d = cand[k];
        if (k > 1 && d == cand[0]) continue;
        vec3 a = texture(uPrev, clamp(vUv + d * uT, 0.0, 1.0)).rgb;
        vec3 c = texture(uCur,  clamp(vUv - d * (1.0 - uT), 0.0, 1.0)).rgb;
        vec3 df = abs(a - c);
        float penalty = (k == 0) ? 0.0 : ((k == 1) ? 0.025 : 0.045);
        float e = df.r + df.g + df.b + penalty;
        if (e < bestE) {
            bestE = e;
            bestA = a;
            bestC = c;
        }
    }

    vec3 warped = mix(bestA, bestC, uT);
    vec3 fallback = (uT < 0.5) ? rawPrev : rawCur;
    float occlusion = smoothstep(0.28, 0.85, bestE);
    o = vec4(mix(warped, fallback, occlusion), 1.0);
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
