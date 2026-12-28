package xyz.doikki.videoplayer.render;

import android.opengl.GLES20;
import android.util.Log;

/** Production shaders, also compiled unchanged by the offscreen GPU acceptance probe.
 * SGSR1 kernel: Copyright (c) 2025 Qualcomm Innovation Center, Inc. BSD-3-Clause.
 * Adapted from snapdragon-gsr d926f074, sgsr/v1/include/glsl/sgsr1_shader_mobile_edge_direction.frag.
 * Full license is distributed in assets/licenses/snapdragon-gsr.txt and car/licenses/.
 */
public final class VideoShaders {
    private VideoShaders() {}
    public static final int FBO_RGBA8 = 0;
    public static final int FBO_OES_RGBA16F = 1;
    public static final int FBO_GLES3_RGBA16F = 2;
    public static final int FBO_GLES3_R16F = 3;

    private static final int GL_RGBA16F = 0x881A;
    private static final int GL_R16F = 0x822D;
    private static final int GL_RED = 0x1903;
    private static final int GL_HALF_FLOAT = 0x140B;
    private static final int GL_HALF_FLOAT_OES = 0x8D61;

    /** Probed FBO color-attachment capabilities for the active GL context. */
    public static final class RenderTargetCaps {
        public final int rgbaFormat;
        public final int lumaFormat;
        public final String summary;

        public RenderTargetCaps(int rgbaFormat, int lumaFormat) {
            this.rgbaFormat = rgbaFormat;
            this.lumaFormat = lumaFormat;
            this.summary = "rgba=" + formatName(rgbaFormat) + " luma=" + formatName(lumaFormat);
        }

        public boolean hasHalfFloatRgba() {
            return rgbaFormat != FBO_RGBA8;
        }

        public int formatForComponents(int components) {
            return components == 1 ? lumaFormat : rgbaFormat;
        }

        public static int bytesPerPixel(int format) {
            if (format == FBO_GLES3_R16F) return 2;
            if (format == FBO_GLES3_RGBA16F || format == FBO_OES_RGBA16F) return 8;
            return 4;
        }

        public static String formatName(int format) {
            switch (format) {
                case FBO_GLES3_RGBA16F: return "GLES3_RGBA16F";
                case FBO_OES_RGBA16F: return "OES_RGBA16F";
                case FBO_GLES3_R16F: return "GLES3_R16F";
                default: return "RGBA8";
            }
        }
    }

    public static int parseGlesMajorVersion(String version) {
        if (version == null) return 2;
        int idx = version.indexOf("ES ");
        if (idx >= 0 && idx + 3 < version.length()) {
            char c = version.charAt(idx + 3);
            if (c >= '0' && c <= '9') return c - '0';
        }
        return 2;
    }

    public static int selectPreferredRgbaFormat(int glesMajor, String extensions) {
        String ext = extensions == null ? "" : extensions;
        if (glesMajor >= 3
                && (ext.contains("GL_EXT_color_buffer_float")
                || ext.contains("GL_EXT_color_buffer_half_float"))) {
            return FBO_GLES3_RGBA16F;
        }
        if (ext.contains("GL_OES_texture_half_float")
                && ext.contains("GL_OES_texture_half_float_linear")
                && ext.contains("GL_EXT_color_buffer_half_float")) {
            return FBO_OES_RGBA16F;
        }
        return FBO_RGBA8;
    }

    public static int selectPreferredLumaFormat(int glesMajor, String extensions, int rgbaFormat) {
        String ext = extensions == null ? "" : extensions;
        if (glesMajor >= 3
                && (ext.contains("GL_EXT_color_buffer_float")
                || ext.contains("GL_EXT_color_buffer_half_float"))) {
            return FBO_GLES3_R16F;
        }
        return rgbaFormat;
    }

    /** Probe real 4x4 FBO completeness so half-float targets never surprise a driver at draw time. */
    public static RenderTargetCaps probeRenderTargetCaps() {
        drainGlErrors();
        String version = GLES20.glGetString(GLES20.GL_VERSION);
        String extensions = GLES20.glGetString(GLES20.GL_EXTENSIONS);
        int major = parseGlesMajorVersion(version);
        int preferredRgba = selectPreferredRgbaFormat(major, extensions);
        int rgba = FBO_RGBA8;
        if (preferredRgba == FBO_GLES3_RGBA16F && probeFormat(FBO_GLES3_RGBA16F)) {
            rgba = FBO_GLES3_RGBA16F;
        } else if ((preferredRgba == FBO_OES_RGBA16F || preferredRgba == FBO_GLES3_RGBA16F)
                && extensions != null
                && extensions.contains("GL_OES_texture_half_float")
                && extensions.contains("GL_OES_texture_half_float_linear")
                && extensions.contains("GL_EXT_color_buffer_half_float")
                && probeFormat(FBO_OES_RGBA16F)) {
            rgba = FBO_OES_RGBA16F;
        }
        int preferredLuma = selectPreferredLumaFormat(major, extensions, rgba);
        int luma = rgba;
        if (preferredLuma == FBO_GLES3_R16F && probeFormat(FBO_GLES3_R16F)) {
            luma = FBO_GLES3_R16F;
        }
        drainGlErrors();
        return new RenderTargetCaps(rgba, luma);
    }

    private static boolean probeFormat(int format) {
        int[] tex = new int[1];
        int[] fbo = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        GLES20.glGenFramebuffers(1, fbo, 0);
        boolean ok = allocateColorTarget(tex[0], fbo[0], 4, 4, format);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        GLES20.glDeleteFramebuffers(1, fbo, 0);
        GLES20.glDeleteTextures(1, tex, 0);
        drainGlErrors();
        return ok;
    }

    private static void drainGlErrors() {
        for (int i = 0; i < 8; i++) {
            if (GLES20.glGetError() == GLES20.GL_NO_ERROR) break;
        }
    }

    public static boolean allocateColorTarget(int texture, int fbo, int width, int height, int format) {
        drainGlErrors();
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        int internalFormat;
        int pixelFormat;
        int pixelType;
        switch (format) {
            case FBO_GLES3_RGBA16F:
                internalFormat = GL_RGBA16F;
                pixelFormat = GLES20.GL_RGBA;
                pixelType = GL_HALF_FLOAT;
                break;
            case FBO_OES_RGBA16F:
                internalFormat = GLES20.GL_RGBA;
                pixelFormat = GLES20.GL_RGBA;
                pixelType = GL_HALF_FLOAT_OES;
                break;
            case FBO_GLES3_R16F:
                internalFormat = GL_R16F;
                pixelFormat = GL_RED;
                pixelType = GL_HALF_FLOAT;
                break;
            default:
                internalFormat = GLES20.GL_RGBA;
                pixelFormat = GLES20.GL_RGBA;
                pixelType = GLES20.GL_UNSIGNED_BYTE;
                break;
        }
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, internalFormat, width, height, 0,
                pixelFormat, pixelType, null);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, texture, 0);
        int status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
        int error = GLES20.glGetError();
        return status == GLES20.GL_FRAMEBUFFER_COMPLETE && error == GLES20.GL_NO_ERROR;
    }

    /**
     * Computes valid decoded-video UV bounds (for OES MediaCodec crop safety) and deband sampling radii.
     * outBounds: [minX, minY, maxX, maxY]; outDeband: [texelU, texelV, radius1Px, radius2Px].
     */
    public static void computeDebandUniforms(float[] texMatrix, int srcW, int srcH,
                                             float[] outBounds, float[] outDeband) {
        float minX = 0f, minY = 0f, maxX = 1f, maxY = 1f;
        if (texMatrix != null && texMatrix.length >= 16) {
            minX = Float.POSITIVE_INFINITY;
            minY = Float.POSITIVE_INFINITY;
            maxX = Float.NEGATIVE_INFINITY;
            maxY = Float.NEGATIVE_INFINITY;
            for (int c = 0; c < 4; c++) {
                float u = (c & 1) != 0 ? 1f : 0f;
                float v = (c & 2) != 0 ? 1f : 0f;
                float tx = texMatrix[0] * u + texMatrix[4] * v + texMatrix[12];
                float ty = texMatrix[1] * u + texMatrix[5] * v + texMatrix[13];
                if (tx < minX) minX = tx;
                if (tx > maxX) maxX = tx;
                if (ty < minY) minY = ty;
                if (ty > maxY) maxY = ty;
            }
            if (!(maxX > minX) || !(maxY > minY)) {
                minX = 0f; minY = 0f; maxX = 1f; maxY = 1f;
            }
        }
        if (srcW >= 64 && srcH >= 64) {
            float texelU = (maxX - minX) / (float) srcW;
            float texelV = (maxY - minY) / (float) srcH;
            float insetU = Math.min(texelU * 0.5f, (maxX - minX) * 0.25f);
            float insetV = Math.min(texelV * 0.5f, (maxY - minY) * 0.25f);
            outBounds[0] = minX + insetU;
            outBounds[1] = minY + insetV;
            outBounds[2] = maxX - insetU;
            outBounds[3] = maxY - insetV;
            float r1 = Math.max(8f, Math.min(22f, srcW * 0.011f));
            float r2 = Math.max(16f, Math.min(46f, srcW * 0.023f));
            outDeband[0] = texelU;
            outDeband[1] = texelV;
            outDeband[2] = r1;
            outDeband[3] = r2;
        } else {
            outBounds[0] = minX;
            outBounds[1] = minY;
            outBounds[2] = maxX;
            outBounds[3] = maxY;
            outDeband[0] = 0f;
            outDeband[1] = 0f;
            outDeband[2] = 0f;
            outDeband[3] = 0f;
        }
    }

    public static final String OES_VERTEX =
            "attribute vec4 aPosition;\nattribute vec4 aTexCoord;\nuniform mat4 uTexMatrix;\n"
            + "varying highp vec2 vTexCoord;\nvoid main(){gl_Position=aPosition;vTexCoord=(uTexMatrix*aTexCoord).xy;}\n";
    public static final String OUTPUT_VERTEX =
            "attribute vec4 aPosition;\nattribute vec2 aTexCoord;\nvarying highp vec2 vTexCoord;\n"
            + "void main(){gl_Position=aPosition;vTexCoord=aTexCoord;}\n";
    private static final String PRECISION =
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\nprecision highp float;\n#else\nprecision mediump float;\n#endif\n";
    static final String DITHER_HELPER =
            "float ign(vec2 p){return fract(52.9829189*fract(dot(p,vec2(0.06711056,0.00583715))));}\n"
            + "vec4 ditherOut(vec3 rgb){float mx=max(rgb.r,max(rgb.g,rgb.b));"
            + "float gate=smoothstep(0.0,0.004,mx);"
            + "float d=(ign(gl_FragCoord.xy)-ign(gl_FragCoord.xy+vec2(13.0,29.0)))*(gate/255.0);"
            + "return vec4(clamp(rgb+vec3(d),0.0,1.0),1.0);}\n";
    private static final String COLOUR_BODY =
            "uniform float uSat;uniform float uCon;uniform float uBri;uniform vec3 uRgb;\n"
            + "uniform highp vec4 uUvBounds;uniform highp vec4 uDeband;uniform float uDither;\n"
            + "varying highp vec2 vTexCoord;\n"
            + DITHER_HELPER
            + "float max3(vec3 v){return max(v.r,max(v.g,v.b));}\n"
            + "vec3 sampleClamped(vec2 uv){return texture2D(uTexture,clamp(uv,uUvBounds.xy,uUvBounds.zw)).rgb;}\n"
            + "vec3 debandRing(vec3 col,vec2 uv,float ang,float dist,float midThr,float endThr){\n"
            + "  vec2 dp=vec2(cos(ang),sin(ang))*dist;\n"
            + "  vec2 o1=dp*uDeband.xy;vec2 o2=vec2(-dp.y,dp.x)*uDeband.xy;\n"
            + "  vec3 p1a=sampleClamped(uv+o1);vec3 p1b=sampleClamped(uv-o1);\n"
            + "  vec3 p2a=sampleClamped(uv+o2);vec3 p2b=sampleClamped(uv-o2);\n"
            + "  vec3 m1=0.5*(p1a+p1b);vec3 m2=0.5*(p2a+p2b);\n"
            + "  float e1=max(max3(abs(col-p1a)),max3(abs(col-p1b)));\n"
            + "  float d1=max3(abs(col-m1));\n"
            + "  float w1=smoothstep(endThr,endThr*0.45,e1)*smoothstep(midThr,midThr*0.45,d1);\n"
            + "  float e2=max(max3(abs(col-p2a)),max3(abs(col-p2b)));\n"
            + "  float d2=max3(abs(col-m2));\n"
            + "  float w2=smoothstep(endThr,endThr*0.45,e2)*smoothstep(midThr,midThr*0.45,d2);\n"
            + "  float ws=w1+w2;\n"
            + "  vec3 avg=(m1*w1+m2*w2)/max(ws,1e-5);\n"
            + "  return mix(col,avg,min(1.0,ws*0.85));\n"
            + "}\n"
            + "void main(){vec3 c=texture2D(uTexture,vTexCoord).rgb;\n"
            + "if(uDeband.z>0.5){\n"
            + "  float h1=ign(gl_FragCoord.xy);float h2=ign(gl_FragCoord.xy+vec2(17.0,31.0));\n"
            + "  float h3=ign(gl_FragCoord.xy+vec2(43.0,11.0));float h4=ign(gl_FragCoord.xy+vec2(71.0,53.0));\n"
            + "  c=debandRing(c,vTexCoord,h1*6.2831853,(0.30+0.70*h2)*uDeband.z,0.036,0.080);\n"
            + "  c=debandRing(c,vTexCoord,h3*6.2831853,(0.30+0.70*h4)*uDeband.w,0.031,0.100);\n"
            + "}\n"
            + "c=c*uRgb;c=(c-0.5)*uCon+0.5+uBri;float y=dot(c,vec3(0.2126,0.7152,0.0722));\n"
            + "vec3 outRgb=clamp(mix(vec3(y),c,uSat),0.0,1.0);\n"
            + "gl_FragColor=(uDither>0.5)?ditherOut(outRgb):vec4(outRgb,1.0);}\n";

    public static String colourFragment(boolean externalOes) {
        return (externalOes ? "#extension GL_OES_EGL_image_external : require\n" : "") + PRECISION
                + (externalOes ? "uniform samplerExternalOES uTexture;\n" : "uniform sampler2D uTexture;\n") + COLOUR_BODY;
    }

    public static final String OUTPUT_FRAGMENT = PRECISION
            + "varying highp vec2 vTexCoord;\n"
            + "uniform sampler2D uCurrFrameTex;uniform sampler2D uPrevFrameTex;\n"
            + "uniform highp vec4 uViewportInfo;uniform vec3 uParams;\n"
            + DITHER_HELPER
            + "vec4 blended(vec2 uv){vec4 c=texture2D(uCurrFrameTex,uv);"
            + "if(uParams.z<=0.001)return c;vec4 p=texture2D(uPrevFrameTex,uv);"
            + "float a=uParams.z*(1.0-smoothstep(0.015,0.10,abs(c.g-p.g)));return mix(c,p,a);}\n"
            // Exact OpenGL gather component order: x=(i0,j1),y=(i1,j1),z=(i1,j0),w=(i0,j0).
            + "vec4 gatherGreen(highp vec2 uv){highp vec2 b=floor(uv*uViewportInfo.zw-0.5);"
            + "return vec4(blended((b+vec2(0.5,1.5))*uViewportInfo.xy).g,"
            + "blended((b+vec2(1.5,1.5))*uViewportInfo.xy).g,"
            + "blended((b+vec2(1.5,0.5))*uViewportInfo.xy).g,"
            + "blended((b+vec2(0.5,0.5))*uViewportInfo.xy).g);}\n"
            + "float fastLanczos2(float x){float a=x-4.0;float b=x*a-a;a*=a;return b*a;}\n"
            + "vec2 weightY(float dx,float dy,float c,vec3 data){float e=dx*data.z+dy*data.y;"
            + "float x=dx*dx+dy*dy+e*e*(clamp(c*c*data.x,0.0,1.0)*0.7-1.0);"
            + "float w=fastLanczos2(x);return vec2(w,w*c);}\n"
            + "vec2 edgeDirection(vec4 l,vec4 r){float a=r.x-l.z;float b=r.w-l.y;"
            + "vec2 d=vec2(a+b,a-b);return d*inversesqrt(dot(d,d)+3.075740e-05);}\n"
            + "void main(){vec4 base=blended(vTexCoord);"
            + "if(uParams.x>0.5){vec4 n=texture2D(uCurrFrameTex,vTexCoord+vec2(0.0,uViewportInfo.y));"
            + "vec4 s=texture2D(uCurrFrameTex,vTexCoord-vec2(0.0,uViewportInfo.y));"
            + "vec4 e=texture2D(uCurrFrameTex,vTexCoord+vec2(uViewportInfo.x,0.0));"
            + "vec4 w=texture2D(uCurrFrameTex,vTexCoord-vec2(uViewportInfo.x,0.0));"
            + "vec3 detail=base.rgb*4.0-n.rgb-s.rgb-e.rgb-w.rgb;"
            + "base.rgb=clamp(base.rgb+detail*0.35,0.0,1.0);}"
            + "if(uParams.x<0.5){gl_FragColor=ditherOut(base.rgb);return;}"
            + "highp vec2 q=vTexCoord*uViewportInfo.zw+vec2(-0.5,0.5);"
            + "highp vec2 pixel=floor(q);highp vec2 coord=pixel*uViewportInfo.xy;vec2 pl=q-pixel;"
            + "vec4 l=gatherGreen(coord);float vote=abs(l.z-l.y)+abs(base.g-l.y)+abs(base.g-l.z);"
            + "if(vote<=6.0/255.0){gl_FragColor=ditherOut(base.rgb);return;}"
            + "coord.x+=uViewportInfo.x;vec4 r=gatherGreen(coord+vec2(uViewportInfo.x,0.0));vec4 ud;"
            + "ud.xy=gatherGreen(coord+vec2(0.0,-uViewportInfo.y)).wz;"
            + "ud.zw=gatherGreen(coord+vec2(0.0,uViewportInfo.y)).yx;"
            + "float mean=(l.y+l.z+r.x+r.w)*0.25;l-=mean;r-=mean;ud-=mean;"
            + "float centre=base.g-mean;float sum=dot(abs(l)+abs(r)+abs(ud),vec4(1.0));"
            + "float inv=10.14185/max(sum,0.0001);vec3 data=vec3(inv*inv,edgeDirection(l,r));"
            + "vec2 w=weightY(pl.x,pl.y+1.0,ud.x,data);"
            + "w+=weightY(pl.x-1.0,pl.y+1.0,ud.y,data);w+=weightY(pl.x-1.0,pl.y-2.0,ud.z,data);"
            + "w+=weightY(pl.x,pl.y-2.0,ud.w,data);w+=weightY(pl.x+1.0,pl.y-1.0,l.x,data);"
            + "w+=weightY(pl.x,pl.y-1.0,l.y,data);w+=weightY(pl.x,pl.y,l.z,data);"
            + "w+=weightY(pl.x+1.0,pl.y,l.w,data);w+=weightY(pl.x-1.0,pl.y-1.0,r.x,data);"
            + "w+=weightY(pl.x-2.0,pl.y-1.0,r.y,data);w+=weightY(pl.x-2.0,pl.y,r.z,data);"
            + "w+=weightY(pl.x-1.0,pl.y,r.w,data);"
            + "if(abs(w.x)<0.0001){gl_FragColor=ditherOut(base.rgb);return;}"
            + "float hi=max(max(l.y,l.z),max(r.x,r.w));float lo=min(min(l.y,l.z),min(r.x,r.w));"
            + "float delta=clamp(uParams.y*1.8*w.y/w.x,lo,hi)-centre;delta=clamp(delta,-40.0/255.0,40.0/255.0);"
            + "gl_FragColor=ditherOut(clamp(base.rgb+delta,0.0,1.0));}\n";

    public static int createProgram(String vertexSource, String fragmentSource) {
        int vertex=compile(GLES20.GL_VERTEX_SHADER,vertexSource);
        int fragment=compile(GLES20.GL_FRAGMENT_SHADER,fragmentSource);
        if(vertex==0 || fragment==0){if(vertex!=0)GLES20.glDeleteShader(vertex);if(fragment!=0)GLES20.glDeleteShader(fragment);return 0;}
        int program=GLES20.glCreateProgram();
        GLES20.glAttachShader(program,vertex);GLES20.glAttachShader(program,fragment);GLES20.glLinkProgram(program);
        GLES20.glDeleteShader(vertex);GLES20.glDeleteShader(fragment);
        int[] ok=new int[1];GLES20.glGetProgramiv(program,GLES20.GL_LINK_STATUS,ok,0);
        if(ok[0]==0){Log.e("GlEnhance","shader link: "+GLES20.glGetProgramInfoLog(program));GLES20.glDeleteProgram(program);return 0;}
        return program;
    }
    private static int compile(int type,String source) {
        int shader=GLES20.glCreateShader(type);GLES20.glShaderSource(shader,source);GLES20.glCompileShader(shader);
        int[] ok=new int[1];GLES20.glGetShaderiv(shader,GLES20.GL_COMPILE_STATUS,ok,0);
        if(ok[0]==0){Log.e("GlEnhance","shader compile: "+GLES20.glGetShaderInfoLog(shader));GLES20.glDeleteShader(shader);return 0;}
        return shader;
    }
}
