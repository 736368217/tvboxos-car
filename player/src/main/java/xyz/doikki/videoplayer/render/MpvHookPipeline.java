package xyz.doikki.videoplayer.render;

import android.content.Context;
import android.opengl.GLES20;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 运行 {@link MpvHookShaderCompiler} 转译出来的多 Pass 模型（方案 v2.0 §3.2）。
 *
 * <p>用途：超分 3 档「动漫神经网络」。把 {@code assets/shaders/acnet_f8b4_hdn.glsl}
 * （ACNetGLSL v3.2, MIT）这类单文件模型按 SAVE/BIND 链依次渲染，
 * 中间结果放在各 SAVE 名字对应的纹理里；最后一个 Pass 输出到调用方给的 FBO/屏幕。</p>
 *
 * <p>只支持 GPU 端纯卷积类模型；含 {@code //!WHEN 0} 之类的条件 Pass 一律按恒真处理，
 * 与本项目「只对 SDR 视频做超分、HDR 旁路」的前提一致。</p>
 */
public final class MpvHookPipeline {

    private static final String TAG = "MpvHook";
    private static final int MAX_TARGETS = 8;

    private final List<CompiledPass> passes;
    private final VideoShaders.RenderTargetCaps targetCaps;
    private final Map<String, Target> targets = new LinkedHashMap<>();
    private final Target finalTarget = new Target();
    private int finalFbo, finalTexture, finalW, finalH, finalFormat;
    private boolean released;
    private boolean loggedVram;
    private final FloatBuffer positions;
    private final FloatBuffer coordinates;

    private static final class Target {
        int fbo, texture, width, height, format;
    }

    private static final class CompiledBind {
        final String name;
        final boolean isSource;
        final int texLoc;
        final int ptLoc;
        final int sizeLoc;

        CompiledBind(String name, boolean isSource, int texLoc, int ptLoc, int sizeLoc) {
            this.name = name;
            this.isSource = isSource;
            this.texLoc = texLoc;
            this.ptLoc = ptLoc;
            this.sizeLoc = sizeLoc;
        }
    }

    private static final class CompiledPass {
        final MpvHookShaderCompiler.PassSpec spec;
        final int posLoc;
        final int texCoordLoc;
        final CompiledBind[] binds;

        CompiledPass(MpvHookShaderCompiler.PassSpec spec, int posLoc, int texCoordLoc, CompiledBind[] binds) {
            this.spec = spec;
            this.posLoc = posLoc;
            this.texCoordLoc = texCoordLoc;
            this.binds = binds;
        }
    }

    private MpvHookPipeline(List<CompiledPass> passes, VideoShaders.RenderTargetCaps targetCaps) {
        this.passes = passes;
        this.targetCaps = targetCaps != null ? targetCaps : VideoShaders.probeRenderTargetCaps();
        this.positions = buffer(-1, -1, 1, -1, -1, 1, 1, 1);
        this.coordinates = buffer(0, 0, 1, 0, 0, 1, 1, 1);
    }

    /** 从 assets 读取模型；失败返回 null（调用方回退到上一档）。 */
    public static MpvHookPipeline load(Context context, String assetName) {
        return load(context, assetName, null);
    }

    public static MpvHookPipeline load(Context context, String assetName,
                                       VideoShaders.RenderTargetCaps targetCaps) {
        if (context == null) return null;
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(context.getAssets().open(assetName), "UTF-8"))) {
            String line;
            while ((line = reader.readLine()) != null) sb.append(line).append('\n');
        } catch (Throwable error) {
            Log.w(TAG, "model not loaded: " + assetName, error);
            return null;
        }
        List<MpvHookShaderCompiler.PassSpec> parsed = MpvHookShaderCompiler.parse(sb.toString());
        List<CompiledPass> compiledPasses = new ArrayList<>(parsed.size());
        for (MpvHookShaderCompiler.PassSpec spec : parsed) {
            spec.program = VideoShaders.createProgram(VideoShaders.OUTPUT_VERTEX, spec.fragmentShaderSource);
            if (spec.program == 0) {
                Log.e(TAG, "pass failed: " + spec.desc);
                for (MpvHookShaderCompiler.PassSpec done : parsed) {
                    if (done.program != 0) GLES20.glDeleteProgram(done.program);
                }
                return null;
            }
            int posLoc = GLES20.glGetAttribLocation(spec.program, "aPosition");
            int texCoordLoc = GLES20.glGetAttribLocation(spec.program, "aTexCoord");
            CompiledBind[] binds = new CompiledBind[spec.binds.size()];
            for (int b = 0; b < spec.binds.size(); b++) {
                String bind = spec.binds.get(b);
                String safe = bind.replaceAll("[^A-Za-z0-9_]", "_");
                binds[b] = new CompiledBind(
                        bind,
                        isSourceBind(bind),
                        GLES20.glGetUniformLocation(spec.program, "uTex_" + safe),
                        GLES20.glGetUniformLocation(spec.program, "uPt_" + safe),
                        GLES20.glGetUniformLocation(spec.program, "uSize_" + safe));
            }
            compiledPasses.add(new CompiledPass(spec, posLoc, texCoordLoc, binds));
        }
        VideoShaders.RenderTargetCaps caps = targetCaps != null ? targetCaps : VideoShaders.probeRenderTargetCaps();
        Log.i(TAG, "model ready " + assetName + " passes=" + compiledPasses.size() + " " + caps.summary);
        return compiledPasses.isEmpty() ? null : new MpvHookPipeline(compiledPasses, caps);
    }

    public int passCount() {
        return passes.size();
    }

    public boolean isHalfFloatActive() {
        return targetCaps.hasHalfFloatRgba();
    }

    public String targetCapsSummary() {
        return targetCaps.summary;
    }

    /**
     * 依次执行所有 Pass。{@code srcTexture} 作为 LUMA/MAIN 输入，结果写入内部最终目标，
     * 返回该纹理 id；失败返回 0。
     */
    public int draw(int srcTexture, int srcW, int srcH, int outW, int outH) {
        return drawTo(srcTexture, srcW, srcH, outW, outH, 0, 0);
    }

    /**
     * 依次执行所有 Pass。若提供外部 {@code dstFbo}/{@code dstTexture}，最后一个 Pass 直接写入该目标，
     * 避免额外分配或覆盖内部最终纹理；否则写入内部 {@code finalFbo}。
     */
    public int drawTo(int srcTexture, int srcW, int srcH, int outW, int outH, int dstFbo, int dstTexture) {
        if (released || srcW <= 0 || srcH <= 0 || outW <= 0 || outH <= 0) return 0;
        boolean externalOut = dstFbo != 0 && dstTexture != 0;
        if (externalOut) {
            finalTarget.fbo = dstFbo;
            finalTarget.texture = dstTexture;
            finalTarget.width = outW;
            finalTarget.height = outH;
            finalTarget.format = targetCaps.formatForComponents(passes.get(passes.size() - 1).spec.components);
        } else {
            int finalComponents = passes.get(passes.size() - 1).spec.components;
            if (!ensureFinal(outW, outH, finalComponents)) return 0;
            finalTarget.fbo = finalFbo;
            finalTarget.texture = finalTexture;
            finalTarget.width = outW;
            finalTarget.height = outH;
            finalTarget.format = finalFormat;
        }
        for (int i = 0; i < passes.size(); i++) {
            CompiledPass compiled = passes.get(i);
            MpvHookShaderCompiler.PassSpec spec = compiled.spec;
            boolean last = i == passes.size() - 1;
            int dstW = Math.min(outW, srcW * spec.scaleX);
            int dstH = Math.min(outH, srcH * spec.scaleY);
            Target dst = last ? finalTarget : ensureTarget(spec.save, dstW, dstH, spec.components);
            if (dst == null) return 0;
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, dst.fbo);
            GLES20.glViewport(0, 0, dst.width, dst.height);
            GLES20.glUseProgram(spec.program);
            CompiledBind[] binds = compiled.binds;
            for (int unit = 0; unit < binds.length; unit++) {
                CompiledBind bind = binds[unit];
                Target src = bind.isSource ? null : targets.get(bind.name);
                int texture = src == null ? srcTexture : src.texture;
                int w = src == null ? srcW : src.width;
                int h = src == null ? srcH : src.height;
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
                if (bind.texLoc >= 0) GLES20.glUniform1i(bind.texLoc, unit);
                if (bind.ptLoc >= 0) GLES20.glUniform2f(bind.ptLoc, 1f / w, 1f / h);
                if (bind.sizeLoc >= 0) GLES20.glUniform2f(bind.sizeLoc, w, h);
            }
            drawQuad(compiled.posLoc, compiled.texCoordLoc);
            for (int u = 0; u < binds.length; u++) {
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + u);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
            }
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        if (!loggedVram) {
            loggedVram = true;
            long bytes = externalOut ? 0L
                    : (long) finalW * finalH * VideoShaders.RenderTargetCaps.bytesPerPixel(finalFormat);
            StringBuilder fmts = new StringBuilder();
            for (Target target : targets.values()) {
                bytes += (long) target.width * target.height * VideoShaders.RenderTargetCaps.bytesPerPixel(target.format);
                if (fmts.length() == 0) fmts.append(VideoShaders.RenderTargetCaps.formatName(target.format));
            }
            Log.i(TAG, "vram_alloc anime_model passes=" + passes.size() + " targets=" + targets.size()
                    + " interFmt=" + (fmts.length() > 0 ? fmts : "-")
                    + " finalFmt=" + (externalOut ? "EXTERNAL_RING" : VideoShaders.RenderTargetCaps.formatName(finalFormat))
                    + " = " + (bytes / 1048576f) + " MB");
        }
        return finalTarget.texture;
    }

    private static boolean isSourceBind(String bind) {
        return "LUMA".equals(bind) || "MAIN".equals(bind) || "HOOKED".equals(bind)
                || "OUTPUT".equals(bind) || "PREKERNEL".equals(bind) || "POSTKERNEL".equals(bind);
    }

    private Target ensureTarget(String name, int width, int height, int components) {
        if (name == null || name.isEmpty()) name = "TMP_" + targets.size();
        Target target = targets.get(name);
        if (target != null && target.width == width && target.height == height) return target;
        if (target == null) {
            if (targets.size() >= MAX_TARGETS) {
                Log.w(TAG, "too many SAVE targets");
                return null;
            }
            target = new Target();
            targets.put(name, target);
        } else {
            releaseTarget(target);
        }
        return allocate(target, width, height, targetCaps.formatForComponents(components)) ? target : null;
    }

    private boolean ensureFinal(int width, int height, int components) {
        if (finalFbo != 0 && finalW == width && finalH == height) return true;
        if (finalFbo != 0 || finalTexture != 0) {
            if (finalFbo != 0) {
                int[] f = {finalFbo};
                GLES20.glDeleteFramebuffers(1, f, 0);
            }
            if (finalTexture != 0) {
                int[] t = {finalTexture};
                GLES20.glDeleteTextures(1, t, 0);
            }
            finalFbo = 0;
            finalTexture = 0;
            finalW = 0;
            finalH = 0;
            finalFormat = VideoShaders.FBO_RGBA8;
        }
        int[] t = new int[1];
        int[] f = new int[1];
        GLES20.glGenTextures(1, t, 0);
        GLES20.glGenFramebuffers(1, f, 0);
        finalTexture = t[0];
        finalFbo = f[0];
        finalW = width;
        finalH = height;
        int allocatedFmt = allocateRawWithFallback(finalTexture, finalFbo, width, height,
                targetCaps.formatForComponents(components));
        if (allocatedFmt < 0) {
            if (finalFbo != 0) {
                GLES20.glDeleteFramebuffers(1, new int[]{finalFbo}, 0);
            }
            if (finalTexture != 0) {
                GLES20.glDeleteTextures(1, new int[]{finalTexture}, 0);
            }
            finalFbo = 0;
            finalTexture = 0;
            finalW = 0;
            finalH = 0;
            return false;
        }
        finalFormat = allocatedFmt;
        return true;
    }

    private boolean allocate(Target target, int width, int height, int preferredFormat) {
        int[] t = new int[1];
        int[] f = new int[1];
        GLES20.glGenTextures(1, t, 0);
        GLES20.glGenFramebuffers(1, f, 0);
        target.texture = t[0];
        target.fbo = f[0];
        target.width = width;
        target.height = height;
        int allocatedFmt = allocateRawWithFallback(target.texture, target.fbo, width, height, preferredFormat);
        if (allocatedFmt >= 0) {
            target.format = allocatedFmt;
            return true;
        }
        releaseTarget(target);
        return false;
    }

    private int allocateRawWithFallback(int texture, int fbo, int width, int height, int preferredFormat) {
        if (preferredFormat != VideoShaders.FBO_RGBA8) {
            if (VideoShaders.allocateColorTarget(texture, fbo, width, height, preferredFormat)) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                return preferredFormat;
            }
            if (preferredFormat == VideoShaders.FBO_GLES3_R16F && targetCaps.hasHalfFloatRgba()
                    && VideoShaders.allocateColorTarget(texture, fbo, width, height, targetCaps.rgbaFormat)) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                return targetCaps.rgbaFormat;
            }
            Log.w(TAG, "target " + width + "x" + height + " half-float "
                    + VideoShaders.RenderTargetCaps.formatName(preferredFormat) + " failed; falling back to RGBA8");
        }
        boolean ok = VideoShaders.allocateColorTarget(texture, fbo, width, height, VideoShaders.FBO_RGBA8);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        if (!ok) {
            Log.w(TAG, "target " + width + "x" + height + " RGBA8 allocation failed");
            return -1;
        }
        return VideoShaders.FBO_RGBA8;
    }

    private void releaseTarget(Target target) {
        if (target.fbo != 0) {
            int[] f = {target.fbo};
            GLES20.glDeleteFramebuffers(1, f, 0);
            target.fbo = 0;
        }
        if (target.texture != 0) {
            int[] t = {target.texture};
            GLES20.glDeleteTextures(1, t, 0);
            target.texture = 0;
        }
    }

    public void release() {
        if (released) return;
        released = true;
        for (Target target : new ArrayList<>(targets.values())) releaseTarget(target);
        targets.clear();
        if (finalFbo != 0) {
            int[] f = {finalFbo};
            GLES20.glDeleteFramebuffers(1, f, 0);
            finalFbo = 0;
        }
        if (finalTexture != 0) {
            int[] t = {finalTexture};
            GLES20.glDeleteTextures(1, t, 0);
            finalTexture = 0;
        }
        for (CompiledPass compiled : passes) {
            if (compiled.spec.program != 0) {
                GLES20.glDeleteProgram(compiled.spec.program);
                compiled.spec.program = 0;
            }
        }
    }

    private void drawQuad(int position, int coordinate) {
        positions.position(0);
        coordinates.position(0);
        GLES20.glEnableVertexAttribArray(position);
        GLES20.glEnableVertexAttribArray(coordinate);
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, positions);
        GLES20.glVertexAttribPointer(coordinate, 2, GLES20.GL_FLOAT, false, 0, coordinates);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(position);
        GLES20.glDisableVertexAttribArray(coordinate);
    }

    private static FloatBuffer buffer(float... values) {
        FloatBuffer buffer = ByteBuffer.allocateDirect(values.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        buffer.put(values).position(0);
        return buffer;
    }
}
