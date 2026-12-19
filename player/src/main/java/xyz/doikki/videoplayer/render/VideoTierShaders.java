package xyz.doikki.videoplayer.render;

/**
 * 多档位视效管线着色器（SR / MEMC 分档）。
 *
 * <p>与第一版单 Pass SGSR 相比，这里把管线拆成两步，避免在 4 帧时域采样上再叠 12 抽头超分：
 * 先在源分辨率把 4 帧合成一张（{@link #MEMC_FRAGMENT}），再在输出分辨率做超分
 * （{@link #SR_SGSR_FRAGMENT} / {@link #SR_FSR_FRAGMENT} / {@link #SR_ANIME_FRAGMENT}）。
 * 这样每帧的纹理采样次数是可控的，60Hz 下不会因为档位提高而爆掉。</p>
 *
 * <p>GLSL ES 1.00（GLES20），与现有 GlEnhanceRenderView 的 attribute/varying 约定一致。</p>
 */
public final class VideoTierShaders {

    private VideoTierShaders() {
    }

    private static final String HEADER =
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\nprecision highp float;\n#else\nprecision mediump float;\n#endif\n"
                    + "varying highp vec2 vTexCoord;\n";

    private static String tex(String name) {
        return "uniform sampler2D " + name + ";\n";
    }

    /** 4 帧时域合成：1=两帧自适应混合，2=4 帧 Catmull-Rom，3=保守运动补偿（失败回退 2 档）。 */
    public static final String MEMC_FRAGMENT = HEADER
            + tex("uF0") + tex("uF1") + tex("uF2") + tex("uF3")
            + "uniform highp vec2 uTexel;\n"
            + "uniform float uAlpha;\n"
            + "uniform int uTier;\n"
            + "float luma(vec3 c){return dot(c, vec3(0.299,0.587,0.114));}\n"
            + "vec4 cubic4(vec2 uv){\n"
            + "  vec4 c0=texture2D(uF1,uv); vec4 c1=texture2D(uF2,uv);\n"
            + "  vec4 cm1=texture2D(uF0,uv); vec4 c2=texture2D(uF3,uv);\n"
            + "  float a=uAlpha, a2=a*a, a3=a2*a;\n"
            + "  float wm1=-0.5*a+a2-0.5*a3;\n"
            + "  float w0=1.0-2.5*a2+1.5*a3;\n"
            + "  float w1=0.5*a+2.0*a2-1.5*a3;\n"
            + "  float w2=-0.5*a2+0.5*a3;\n"
            + "  vec4 r=cm1*wm1+c0*w0+c1*w1+c2*w2;\n"
            + "  return clamp(r, min(c0,c1)-vec4(0.015), max(c0,c1)+vec4(0.015));\n"
            + "}\n"
            + "void main(){\n"
            + "  vec4 c1=texture2D(uF2,vTexCoord);\n"
            + "  if(uTier<=0 || uAlpha<=0.002){gl_FragColor=c1;return;}\n"
            + "  if(uAlpha>=0.998){gl_FragColor=c1;return;}\n"
            + "  vec4 c0=texture2D(uF1,vTexCoord);\n"
            + "  float diff=abs(luma(c1.rgb)-luma(c0.rgb));\n"
            + "  if(diff>0.32){gl_FragColor=(uAlpha<0.5)?c0:c1;return;}\n"
            + "  if(uTier==1){\n"
            + "    float a=uAlpha*(1.0-smoothstep(0.015,0.10,abs(c1.g-c0.g)));\n"
            + "    gl_FragColor=mix(c0,c1,a);return;\n"
            + "  }\n"
            + "  if(uTier==2){gl_FragColor=cubic4(vTexCoord);return;}\n"
            // 3 档：五点块匹配 + 双向重投影一致性，置信度低就直接用 2 档结果
            + "  float e0=luma(c0.rgb);\n"
            + "  float best=1.0; vec2 bv=vec2(0.0);\n"
            + "  for(int i=0;i<5;i++){\n"
            + "    vec2 o=vec2(0.0);\n"
            + "    if(i==1)o=vec2(2.0,0.0); else if(i==2)o=vec2(-2.0,0.0);\n"
            + "    else if(i==3)o=vec2(0.0,2.0); else if(i==4)o=vec2(0.0,-2.0);\n"
            + "    float e1=luma(texture2D(uF2,vTexCoord+o*uTexel).rgb);\n"
            + "    float err=abs(e0-e1);\n"
            + "    if(err<best){best=err;bv=o*uTexel;}\n"
            + "  }\n"
            + "  vec4 fallback=cubic4(vTexCoord);\n"
            + "  if(best>0.18){gl_FragColor=fallback;return;}\n"
            + "  vec2 uv0=clamp(vTexCoord-uAlpha*bv,vec2(0.001),vec2(0.999));\n"
            + "  vec2 uv1=clamp(vTexCoord+(1.0-uAlpha)*bv,vec2(0.001),vec2(0.999));\n"
            + "  vec4 w0=texture2D(uF1,uv0); vec4 w1=texture2D(uF2,uv1);\n"
            + "  float err=abs(luma(w0.rgb)-luma(w1.rgb));\n"
            + "  float trust=smoothstep(0.12,0.02,err);\n"
            + "  float guard=(vTexCoord.y>0.84)?0.25:1.0;\n"
            + "  gl_FragColor=mix(fallback, mix(w0,w1,uAlpha), trust*guard);\n"
            + "}\n";

    /** 超分 1 档：现有 SGSR v1 等价的轻量边缘重建（保持基线观感）。 */
}
