package com.yanyu.remote

/**
 * 1.5.58：GL 超分公共着色器源（Lanczos-2 上采样 + CAS 风格锐化，external OES 纹理）。 * 播放器 [PlayerUpscaleGl] 使用的顶点/片元源码。
 */
object UpscaleShaders {
    val VERT: String = """
            attribute vec4 aPos;
            attribute vec4 aTex;
            uniform vec2 uScale;
            varying vec2 vTex;
            void main() {
                gl_Position = vec4(aPos.x * uScale.x, aPos.y * uScale.y, 0.0, 1.0);
                vTex = aTex.xy;
            }
        """.trimIndent()

    val FRAG: String = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            varying vec2 vTex;
            uniform samplerExternalOES uTex;
            uniform mat4 uTexMatrix;
            uniform vec2 uTexel;
            uniform float uSharpen;
            uniform float uUseLanczos;
            float lanczos(float x, float a) {
                x = abs(x);
                if (x < 0.001) return 1.0;
                if (x >= a) return 0.0;
                float px = 3.14159265 * x;
                return (sin(px) / px) * (sin(px / a) / (px / a));
            }
            vec4 sampleLanczos(vec2 uv) {
                vec2 tc = uv / uTexel;
                vec2 f = fract(tc);
                vec2 base = tc - f;
                vec4 sum = vec4(0.0);
                float wsum = 0.0;
                for (int j = -1; j <= 2; j++) {
                    float wy = lanczos(float(j) + 0.5 - f.y, 2.0);
                    for (int i = -1; i <= 2; i++) {
                        float wx = lanczos(float(i) + 0.5 - f.x, 2.0);
                        float wgt = wx * wy;
                        vec2 suv = (base + vec2(float(i) + 0.5, float(j) + 0.5)) * uTexel;
                        sum += texture2D(uTex, suv) * wgt;
                        wsum += wgt;
                    }
                }
                return sum / max(wsum, 0.0001);
            }
            void main() {
                vec2 uv = (uTexMatrix * vec4(vTex, 0.0, 1.0)).xy;
                vec4 src;
                if (uUseLanczos > 0.5) {
                    src = sampleLanczos(uv);
                } else {
                    src = texture2D(uTex, uv);
                }
                if (uSharpen > 0.001) {
                    // CAS 风格锐化：对比度为非负的局部锐化（unsharp with clamp）
                    vec2 d = uTexel;
                    vec4 n = texture2D(uTex, uv + vec2(0.0, d.y));
                    vec4 s = texture2D(uTex, uv - vec2(0.0, d.y));
                    vec4 e = texture2D(uTex, uv + vec2(d.x, 0.0));
                    vec4 w = texture2D(uTex, uv - vec2(d.x, 0.0));
                    vec4 blur = (n + s + e + w) * 0.25;
                    vec3 sharp = src.rgb + (src.rgb - blur.rgb) * uSharpen;
                    src.rgb = clamp(sharp, 0.0, 1.0);
                }
                gl_FragColor = vec4(src.rgb, 1.0);
            }
        """.trimIndent()
}
