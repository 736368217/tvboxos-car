import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import xyz.doikki.videoplayer.render.MpvHookShaderCompiler;
import xyz.doikki.videoplayer.render.VideoDocShaders;
import xyz.doikki.videoplayer.render.VideoShaders;

/**
 * Host regression gate for r126 GL half-float precision, GPU debanding, YUV anime composite, and final dithering.
 */
public final class VideoDebandPrecisionHostTest {

    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    public static void main(String[] args) throws Exception {
        Path root = Paths.get(args.length > 0 ? args[0] : ".");

        // 1. GLES version parsing & half-float FBO format selection
        check(VideoShaders.parseGlesMajorVersion("OpenGL ES 3.2 V@0649.0") == 3, "Adreno 690 ES 3.2 -> 3");
        check(VideoShaders.parseGlesMajorVersion("OpenGL ES 3.0 SwiftShader") == 3, "ES 3.0 -> 3");
        check(VideoShaders.parseGlesMajorVersion("OpenGL ES 2.0 ANGLE") == 2, "ES 2.0 -> 2");
        check(VideoShaders.parseGlesMajorVersion(null) == 2, "null -> 2");

        String adrenoExt = "GL_OES_EGL_image_external GL_EXT_color_buffer_float GL_EXT_color_buffer_half_float";
        int rgba3 = VideoShaders.selectPreferredRgbaFormat(3, adrenoExt);
        int luma3 = VideoShaders.selectPreferredLumaFormat(3, adrenoExt, rgba3);
        check(rgba3 == VideoShaders.FBO_GLES3_RGBA16F, "ES 3.2 selects GLES3_RGBA16F");
        check(luma3 == VideoShaders.FBO_GLES3_R16F, "ES 3.2 selects GLES3_R16F for single-channel luma");

        String es2HalfFloatExt = "GL_OES_texture_half_float GL_OES_texture_half_float_linear GL_EXT_color_buffer_half_float";
        int rgba2 = VideoShaders.selectPreferredRgbaFormat(2, es2HalfFloatExt);
        int luma2 = VideoShaders.selectPreferredLumaFormat(2, es2HalfFloatExt, rgba2);
        check(rgba2 == VideoShaders.FBO_OES_RGBA16F, "ES 2.0 with OES half-float + linear + renderable selects OES_RGBA16F");
        check(luma2 == VideoShaders.FBO_OES_RGBA16F, "ES 2.0 luma falls back to OES_RGBA16F");

        check(VideoShaders.selectPreferredRgbaFormat(2, "GL_OES_texture_half_float") == VideoShaders.FBO_RGBA8,
                "ES 2.0 without linear & renderable falls back to RGBA8");
        check(VideoShaders.RenderTargetCaps.bytesPerPixel(VideoShaders.FBO_GLES3_R16F) == 2, "R16F is 2 B/px");
        check(VideoShaders.RenderTargetCaps.bytesPerPixel(VideoShaders.FBO_RGBA8) == 4, "RGBA8 is 4 B/px");
        check(VideoShaders.RenderTargetCaps.bytesPerPixel(VideoShaders.FBO_GLES3_RGBA16F) == 8, "RGBA16F is 8 B/px");

        // 2. OES SurfaceTexture UV bounds & deband radii (MediaCodec 1080/1088 crop safety)
        float[] bounds = new float[4];
        float[] deband = new float[4];
        float[] croppedYFlip = new float[] {
                1f, 0f, 0f, 0f,
                0f, -0.9926f, 0f, 0f,
                0f, 0f, 1f, 0f,
                0f, 0.9963f, 0f, 1f
        };
        VideoShaders.computeDebandUniforms(croppedYFlip, 1920, 1080, bounds, deband);
        check(bounds[0] > 0f && bounds[0] < 0.001f, "minX inset half texel");
        check(bounds[2] < 1f && bounds[2] > 0.999f, "maxX inset half texel");
        check(bounds[1] > 0.0037f && bounds[3] < 0.9963f, "Y bounds strictly inside MediaCodec 1088 crop rect");
        check(deband[2] >= 18f && deband[2] <= 22f, "1080p ring-1 radius ~21px: " + deband[2]);
        check(deband[3] >= 40f && deband[3] <= 46f, "1080p ring-2 radius ~44px: " + deband[3]);

        // Small / uninitialized video size disables deband cleanly
        VideoShaders.computeDebandUniforms(croppedYFlip, 0, 0, bounds, deband);
        check(deband[2] == 0f && deband[3] == 0f, "Zero video size disables deband");

        // 3. MpvHookShaderCompiler parses //!COMPONENTS from acnet_f8b4_hdn.glsl
        String acnet = new String(Files.readAllBytes(root.resolve("app/src/main/assets/shaders/acnet_f8b4_hdn.glsl")),
                StandardCharsets.UTF_8);
        List<MpvHookShaderCompiler.PassSpec> passes = MpvHookShaderCompiler.parse(acnet);
        check(passes.size() == 12, "ACNet has 12 passes, got " + passes.size());
        for (int i = 0; i < 11; i++) {
            check(passes.get(i).components == 4, "ACNet conv pass " + i + " must request 4 components");
        }
        MpvHookShaderCompiler.PassSpec last = passes.get(11);
        check(last.components == 1 && last.scaleX == 2 && last.scaleY == 2,
                "ACNet final pixelshuffle pass must be 1-component 2x upscale");

        // 4. Shader contracts: deband in colourFragment, YUV additive composite, dithering on all screen outputs
        String oesColour = VideoShaders.colourFragment(true);
        check(oesColour.contains("samplerExternalOES uTexture"), "OES colour uses external sampler");
        check(oesColour.contains("debandRing") && oesColour.contains("uUvBounds")
                && oesColour.contains("uDeband") && oesColour.contains("uDither")
                && oesColour.contains("ditherOut"), "Colour shader wires deband + crop bounds + optional dither");
        check(VideoShaders.OUTPUT_FRAGMENT.contains("ditherOut"), "SGSR/baseline output applies TPDF dither");
        check(VideoDocShaders.FSR_RCAS.contains("ditherOut"), "FSR RCAS output applies TPDF dither");
        check(VideoDocShaders.ANIME_COMPOSITE.contains("ditherOut"), "ANIME_COMPOSITE output applies TPDF dither");
        check(VideoDocShaders.ANIME_COMPOSITE.contains("chroma=s-vec3(sy)")
                && !VideoDocShaders.ANIME_COMPOSITE.contains("ny/max(sy,0.004)"),
                "ANIME_COMPOSITE must use YUV additive luma replacement instead of dark-amplifying ratio");

        // 5. GlEnhanceRenderView & MpvHookPipeline integration contracts
        String renderView = new String(Files.readAllBytes(
                root.resolve("player/src/main/java/xyz/doikki/videoplayer/render/GlEnhanceRenderView.java")),
                StandardCharsets.UTF_8);
        check(renderView.contains("new int[]{0x3098, 3, EGL10.EGL_NONE}"), "EGL context requests ES 3.0 first");
        check(renderView.contains("VideoShaders.probeRenderTargetCaps()"), "GL init probes half-float caps");
        check(renderView.contains("createLumaTarget("), "mSrcLumaFbo uses single-channel luma target");

        String mpvPipe = new String(Files.readAllBytes(
                root.resolve("player/src/main/java/xyz/doikki/videoplayer/render/MpvHookPipeline.java")),
                StandardCharsets.UTF_8);
        check(mpvPipe.contains("targetCaps.formatForComponents(") && mpvPipe.contains("allocateColorTarget("),
                "MpvHookPipeline allocates half-float targets per component count with fallback");

        System.out.println("PASS: GL half-float caps, MediaCodec UV crop bounds, ACNet components, GPU deband, YUV composite and TPDF dither");
    }
}
