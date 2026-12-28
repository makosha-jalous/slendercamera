package com.example.slendercam.client;

import com.example.slendercam.SlenderCamMod;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import org.joml.Matrix4f;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderGuiOverlayEvent;
import net.minecraftforge.client.event.RenderHandEvent;
import net.minecraftforge.client.gui.overlay.ForgeGui;
import net.minecraftforge.client.gui.overlay.VanillaGuiOverlay;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL30;

import java.util.Random;

/**
 * Slender: The Arrival style camcorder HUD, laid out on a 739x415 reference grid measured from the
 * reference screenshot and scaled to the current screen height. Shown while the camera item is in
 * either hand (the camera itself is invisible in the hand).
 *
 * The interface itself never shakes or trembles. It only BENDS and BLOATS: the frame is one closed,
 * smooth, anti-aliased line, and every other element (battery, zoom bar, REC, timer, cross) is
 * pushed through exactly the same bending of the frame, so they bend together with it.
 * The shaking of the picture is done in CameraEffects (the heroine's field of view).
 */
@Mod.EventBusSubscriber(modid = SlenderCamMod.ID, value = Dist.CLIENT)
public class CameraHud {

    // ---- tweakables
    /** Film grain strength when the monster is calm (aggression = 0): 40% lower than before (0.20 -> 0.12). */
    private static final float GRAIN_ALPHA_CALM = 0.12F;
    /** Film grain strength when the action starts: the grain smoothly returns to the original value. */
    private static final float GRAIN_ALPHA_MAX = 0.20F;
    private static final int GRAIN_PIXEL_SIZE = 1;       // 1 = one grain dot per screen pixel (finest)
    private static final int BLINK_MS = 1000;            // REC text blink interval (not used any more: the blink follows the seconds of the timer)
    private static final float CELL = 3F;                // bending mesh cell size in reference pixels

    private static final int GRAY_EDGE = 0xB0FFFFFF;   // outlines of battery and zoom bar (original: white, about 69% opaque)
    private static final int GRAY_LIT = 0xB8FFFFFF;    // lit pixels of the zoom marker, timer digits (original: about 72%)
    private static final int BATT_LIT = 0xB8E7E5E7;    // the checkerboard of the battery (the original picture is light grey 231,229,231)
    private static final int FRAME = 0x3AFFFFFF;        // the frame of the original is thin and faint (about 22%)
    private static final int FRAME_CLEAR = 0x00FFFFFF;
    private static final int RED = 0x96FF0000;         // REC and the dot: red 255 at about 59% (looks like 150,0,6 on a dark picture)

    private static final int REF_H = 415;
    private static final int TEX = 512;
    private static final Random RND = new Random();

    private static int recTicks = 0;
    private static DynamicTexture grain;
    private static ResourceLocation grainLoc;
    private static long lastNoise = 0;

    // ---- the deformed frame of the current render frame (reference pixels)
    private static float restL, restR, restT, restB;       // calm frame
    private static float defL, defR, defT, defB;           // deformed corners
    private static float vBend, hBend;                     // side / top-bottom bulge
    private static final float[] TMP_A = new float[2];
    private static final float[] TMP_B = new float[2];
    private static final float[] TMP_C = new float[2];

    // ---- one batch of coloured quads
    private static float curDpr = 1F;                       // screen pixels per reference pixel
    private static boolean snapVtx;                         // true while the pixel-art elements are drawn: every corner lands on a whole screen pixel
    private static BufferBuilder qb;
    private static Matrix4f qm;

    // ---- the pixel-art elements are drawn UNBENT into a bigger buffer first (capture), then that picture is bent by a net of quads with
    // smooth (linear) filtering: every cell keeps its proportions, the edges are soft, nothing is rounded to screen pixels after the bend.
    private static boolean capture;
    private static boolean overlayOk = true;
    private static RenderTarget overlay;
    private static final int OVERLAY_SS = 2;                 // the buffer is 2 x 2 times bigger than the screen (a clean 2:1 smoothing)
    private static final float OVERLAY_CELL = 6F;            // cell of the bending net, reference pixels

    // ---- frame outline points
    private static final int MAXP = 1400;
    private static final float[] FX = new float[MAXP], FY = new float[MAXP];
    private static final float[] OX = new float[MAXP], OY = new float[MAXP];

    static boolean active() {
        Minecraft mc = Minecraft.getInstance();
        return mc.player != null
                && mc.options.getCameraType().isFirstPerson()
                && (mc.player.getMainHandItem().is(SlenderCamMod.CAMERA.get())
                || mc.player.getOffhandItem().is(SlenderCamMod.CAMERA.get())
                || focusHidesCamera(mc));
    }

    /** the camera in the hand, or (switch) just a player in first person: the sanity effects are allowed. */
    static boolean fx() {
        if (active()) return true;
        Minecraft mc = Minecraft.getInstance();
        return CameraEffects.EFFECTS_WITHOUT_CAMERA && mc.player != null && mc.level != null
                && mc.options.getCameraType().isFirstPerson();
    }

    private static java.lang.reflect.Method savedOffM;
    private static boolean savedOffTried;

    /** While the long-range light of the flashlight is held, the flashlight mod parks a marker in the off hand; the camera is behind it. */
    private static boolean focusHidesCamera(Minecraft mc) {
        if (mc.player.getOffhandItem().isEmpty()) return false;
        try {
            if (!savedOffTried) {
                savedOffTried = true;
                try {
                    savedOffM = Class.forName("com.example.slenderflashlight.client.FlashlightFocus").getMethod("savedOffhand");
                } catch (Throwable ignored) { savedOffM = null; }
            }
            if (savedOffM == null) return false;
            Object o = savedOffM.invoke(null);
            return o instanceof net.minecraft.world.item.ItemStack st && st.is(SlenderCamMod.CAMERA.get());
        } catch (Throwable t) {
            return false;
        }
    }

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent e) {
        if (e.phase == TickEvent.Phase.END && active()) recTicks++;
    }

    @SubscribeEvent
    public static void hideCrosshair(RenderGuiOverlayEvent.Pre e) {
        if (active() && e.getOverlay().id().equals(VanillaGuiOverlay.CROSSHAIR.id())) {
            e.setCanceled(true);
        }
    }

    /** While the viewfinder is on, the ordinary bottom interface is hidden (the key H brings it back and hides it again). */
    @SubscribeEvent
    public static void hideVanillaHud(RenderGuiOverlayEvent.Pre e) {
        if (HudToggle.showVanilla || !active()) return;
        net.minecraft.resources.ResourceLocation id = e.getOverlay().id();
        if (id.equals(VanillaGuiOverlay.HOTBAR.id()) || id.equals(VanillaGuiOverlay.PLAYER_HEALTH.id())
                || id.equals(VanillaGuiOverlay.ARMOR_LEVEL.id()) || id.equals(VanillaGuiOverlay.FOOD_LEVEL.id())
                || id.equals(VanillaGuiOverlay.AIR_LEVEL.id()) || id.equals(VanillaGuiOverlay.EXPERIENCE_BAR.id())
                || id.equals(VanillaGuiOverlay.JUMP_BAR.id()) || id.equals(VanillaGuiOverlay.MOUNT_HEALTH.id())
                || id.equals(VanillaGuiOverlay.ITEM_NAME.id())) {
            e.setCanceled(true);
        }
    }

    /** The key works only while the viewfinder is on the screen. */
    @SubscribeEvent
    public static void onToggleKey(TickEvent.ClientTickEvent e) {
        if (e.phase != TickEvent.Phase.END) return;
        Minecraft mc = Minecraft.getInstance();
        while (HudToggle.KEY.consumeClick()) {
            if (mc.screen == null && active()) HudToggle.showVanilla = !HudToggle.showVanilla;
        }
    }

    /** The camera itself is invisible in the hand (like in Slender): only the interface is shown. */
    @SubscribeEvent
    public static void hideCameraInHand(RenderHandEvent e) {
        if (e.getItemStack().is(SlenderCamMod.CAMERA.get())) {
            e.setCanceled(true);
        }
    }

    public static void render(ForgeGui gui, GuiGraphics gg, float partialTick, int w, int h) {
        PoseStack ps = gg.pose();
        boolean real = active();
        if (!real && !(fx() && CameraEffects.visibleWithoutCamera())) return;
        Minecraft mc = Minecraft.getInstance();

        // New frame deformation values (fast twitches are computed here, once per rendered frame).
        CameraEffects.frameUpdate();

        float gi = CameraEffects.intensity();
        float tg = CameraEffects.teleportGlitch();
        float zoom = CameraEffects.zoom(partialTick);

        float s = h / (float) REF_H;
        int refW = Math.round(w / s);
        float dpr = s * (float) mc.getWindow().getGuiScale();   // device pixels per reference pixel
        boolean blinkOn = (recTicks / 20) % 2 == 0;        // like the original: one second REC is seen, the next second it is not, in step with the timer

        // motion blur of the strong shake: the picture is mixed with the previous one (before it is bent, so the history is the plain picture)
        drawMotionBlur(ps, w, h);

        // the picture of the game is bent together with the frame (first, so the grain, the vignette and the
        // interface are drawn on top of the bent picture)
        ps.pushPose();
        ps.scale(s, s, 1F);
        computeFrame(refW, tg);
        drawBentScene(ps, refW);
        ps.popPose();

        drawGrain(ps, w, h, gi, tg, real);
        if (!real) return;                                 // no camera: no vignette, no frame, no HUD
        drawVignette(ps, w, h);

        ps.pushPose();
        ps.scale(s, s, 1F);

        // Everything (frame, battery, zoom bar, REC, timer, cross) is made of small squares / lines,
        // so it all goes into one batch and every square follows the bending of the frame.
        curDpr = dpr;
        beginQuads(ps);
        snapVtx = false;
        drawFrameLine(dpr);
        endQuads();

        // the pixel-art elements (battery, bar, REC, timer, cross): drawn calm into a bigger buffer, then bent smoothly as one picture
        if (!drawPixelArt(ps, w, h, refW, zoom, blinkOn)) {
            // fallback (no extra buffer possible): the old way, every corner on a whole screen pixel
            beginQuads(ps);
            snapVtx = true;
            drawBattery();
            drawTopBar(refW, zoom);
            drawRec(refW, blinkOn);
            drawTimer(refW);
            drawCross(refW);
            snapVtx = false;
            endQuads();
        }

        ps.popPose();
    }

    // ------------------------------------------------------------------------------------------
    //  The picture of the game bends together with the frame
    // ------------------------------------------------------------------------------------------

    /** how much of the displacement of the frame the picture follows (1 = exactly as much as the frame). */
    private static final float SCENE_BEND = 0.75F;
    /**
     * FISHEYE of the original (Unity Fisheye image effect): the strengths come from the Glitch port (GlitchPort.strengthX/Y).
     * The shader of the original: offset.x = (1 - y*y) * strengthY * x * K, offset.y = (1 - x*x) * strengthX * aspect * K * y,
     * with x, y in -1..1 and K = 80/512. The picture is sampled at (uv - offset) and everything that is drawn before the effect
     * (the interface frame) is moved by +offset. FISHEYE_GAIN = 1 is the original, bigger = stronger.
     */
    private static final float FISHEYE_GAIN = 1.0F;
    private static final float FISH_K = 80F / 512F;
    /** the largest colour split (share of the half width at the edge of the picture; only the green channel moves, red and blue stay together = pink / magenta). */
    private static final float CA_MAX = 0.16F;
    /** a very light fish-eye of the frame, the cross and the other white elements only (the sides bow outwards). */
    private static final float LENS = 0.01F;
    /** the same lens for the HORIZONTAL lines of the frame (and everything else): 0 = straight (as before), > 0 = the top and bottom bow outwards, < 0 = inwards. */
    private static final float LENS_H = 0.01F;
    private static final int SCENE_COLS = 48, SCENE_ROWS = 28;
    private static RenderTarget sceneCopy;
    private static float caScale;
    private static int curRefW = 739;

    /**
     * Copies the finished picture of the game into a second buffer and draws it back as a net of small quads: every
     * corner of the net is moved by the same warp() that bends the frame, so the picture follows the frame.
     * Nothing is done while the frame is straight.
     */
    /** fisheye displacement (in reference pixels) of a source point (x, y): where it ends up on the screen is (x + dx, y + dy). */
    private static void fishOffset(float x, float y, int refW, float[] out) {
        float sx = GlitchPort.strengthX() * FISHEYE_GAIN, sy = GlitchPort.strengthY() * FISHEYE_GAIN;
        float gx = CameraEffects.distortX(), gy = CameraEffects.distortY();      // the strong random distortion of the flashes
        if (sx == 0F && sy == 0F && gx == 0F && gy == 0F) { out[0] = 0F; out[1] = 0F; return; }
        float cx = 2F * (x / refW) - 1F;
        float cy = 2F * (1F - y / REF_H) - 1F;                 // y up, like Unity
        float ar = refW / (float) REF_H;
        float offX = (1F - cy * cy) * (sy * FISH_K + gx) * cx;
        float offY = (1F - cx * cx) * (sx * ar * FISH_K + gy) * cy;
        out[0] = offX * refW;
        out[1] = -offY * REF_H;
    }

    // ------------------------------------------------------------------------------------------
    //  Motion blur: a strong shake (he is close, the sanity is almost gone) smears the picture
    // ------------------------------------------------------------------------------------------

    /** the longest "memory" of the blur in seconds (at full strength): the old picture fades out with this time constant, at any frame rate. */
    private static final float BLUR_TAU_MAX = 0.030F;
    /** the old picture never gets more than this share, so the new picture always shows through. */
    private static final float BLUR_KEEP_MAX = 0.80F;
    private static RenderTarget blurHistory;
    private static boolean blurHistoryValid;
    private static long blurLastNs;

    /**
     * Mixes the finished picture of the game with the picture of the previous frame (a feedback buffer): every frame
     * result = old * keep + new * (1 - keep), then the result is remembered. A fast shake leaves a smooth trail.
     * The strength comes from CameraEffects.motionBlur(); nothing is done (and nothing costs anything) when it is 0.
     */
    private static void drawMotionBlur(PoseStack ps, int w, int h) {
        long ns = System.nanoTime();
        float dt = blurLastNs == 0L ? 0.016F : (ns - blurLastNs) / 1e9F;
        blurLastNs = ns;
        float level = CameraEffects.motionBlur();
        if (level < 0.01F || dt > 0.25F) {          // off, or the camera was down for a while: the old picture is out of date
            blurHistoryValid = false;
            if (level < 0.01F) return;
        }
        try {
            Minecraft mc = Minecraft.getInstance();
            RenderTarget main = mc.getMainRenderTarget();
            int tw = main.width, th = main.height;
            if (blurHistory == null) {
                blurHistory = new TextureTarget(tw, th, false, Minecraft.ON_OSX);
                blurHistory.setFilterMode(GL11.GL_NEAREST);
                blurHistoryValid = false;
            } else if (blurHistory.width != tw || blurHistory.height != th) {
                blurHistory.resize(tw, th, Minecraft.ON_OSX);
                blurHistoryValid = false;
            }
            if (blurHistoryValid) {
                float tau = Math.max(0.001F, level * BLUR_TAU_MAX);
                float keep = Math.min(BLUR_KEEP_MAX, (float) Math.exp(-Math.min(dt, 0.1F) / tau));
                RenderSystem.enableBlend();
                // constant alpha: result = old * keep + new * (1 - keep), whatever the alpha channel of the picture holds
                RenderSystem.blendFuncSeparate(GL14.GL_CONSTANT_ALPHA, GL14.GL_ONE_MINUS_CONSTANT_ALPHA, GL11.GL_ONE, GL11.GL_ZERO);
                GL14.glBlendColor(0F, 0F, 0F, keep);
                RenderSystem.colorMask(true, true, true, false);
                RenderSystem.disableCull();
                RenderSystem.setShader(GameRenderer::getPositionTexShader);
                RenderSystem.setShaderColor(1F, 1F, 1F, 1F);
                RenderSystem.setShaderTexture(0, blurHistory.getColorTextureId());
                Matrix4f m = ps.last().pose();
                BufferBuilder b = Tesselator.getInstance().getBuilder();
                b.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX);
                b.vertex(m, 0F, 0F, 0F).uv(0F, 1F).endVertex();      // frame buffer textures are upside down
                b.vertex(m, 0F, h, 0F).uv(0F, 0F).endVertex();
                b.vertex(m, w, h, 0F).uv(1F, 0F).endVertex();
                b.vertex(m, w, 0F, 0F).uv(1F, 1F).endVertex();
                BufferUploader.drawWithShader(b.end());
                RenderSystem.colorMask(true, true, true, true);
                RenderSystem.defaultBlendFunc();
                RenderSystem.disableBlend();
            }
            // remember the picture (as it is now, mixed) for the next frame
            GlStateManager._glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, main.frameBufferId);
            GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, blurHistory.frameBufferId);
            GL30.glBlitFramebuffer(0, 0, tw, th, 0, 0, tw, th, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST);
            main.bindWrite(false);
            blurHistoryValid = true;
        } catch (Throwable ignored) {
            blurHistoryValid = false;     // never break the game because of a graphics detail
        } finally {
            RenderSystem.colorMask(true, true, true, true);
            RenderSystem.setShaderColor(1F, 1F, 1F, 1F);
        }
    }

    private static void drawBentScene(PoseStack ps, int refW) {
        curRefW = refW;
        float moved = Math.abs(defL - restL) + Math.abs(defR - restR) + Math.abs(defT - restT) + Math.abs(defB - restB)
                + Math.abs(vBend) + Math.abs(hBend);
        float ca = CameraEffects.chromatic();
        if (moved < 0.5F && !GlitchPort.fisheyeActive() && !CameraEffects.distortActive() && ca <= 0.002F) return;
        try {
            Minecraft mc = Minecraft.getInstance();
            RenderTarget main = mc.getMainRenderTarget();
            int tw = main.width, th = main.height;
            if (sceneCopy == null) {
                sceneCopy = new TextureTarget(tw, th, false, Minecraft.ON_OSX);
                sceneCopy.setFilterMode(GL11.GL_LINEAR);
            } else if (sceneCopy.width != tw || sceneCopy.height != th) {
                sceneCopy.resize(tw, th, Minecraft.ON_OSX);
            }
            // copy of the picture
            GlStateManager._glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, main.frameBufferId);
            GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, sceneCopy.frameBufferId);
            GL30.glBlitFramebuffer(0, 0, tw, th, 0, 0, tw, th, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST);
            main.bindWrite(false);

            // the net: it reaches a bit beyond the screen, the picture edge is stretched there (no gaps)
            RenderSystem.disableBlend();
            RenderSystem.disableCull();
            RenderSystem.setShader(GameRenderer::getPositionTexShader);
            RenderSystem.setShaderColor(1F, 1F, 1F, 1F);
            RenderSystem.setShaderTexture(0, sceneCopy.getColorTextureId());
            Matrix4f m = ps.last().pose();
            float x0 = -50F, x1 = refW + 50F, y0 = -35F, y1 = REF_H + 35F;
            // colour split: the red, green and blue channels are drawn one by one, a little bigger / same / smaller
            boolean split = ca > 0.002F;
            int passes = split ? 3 : 1;
            for (int pass = 0; pass < passes; pass++) {
                if (split) {
                    RenderSystem.colorMask(pass == 0, pass == 1, pass == 2, false);
                    caScale = (pass == 1 ? 1F : 0F) * ca * CA_MAX;     // only GREEN is shifted (like the original): the fringes are magenta and green
                } else {
                    RenderSystem.colorMask(true, true, true, false);
                    caScale = 0F;
                }
                BufferBuilder b = Tesselator.getInstance().getBuilder();
                b.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX);
                for (int j = 0; j < SCENE_ROWS; j++) {
                    float ya = y0 + (y1 - y0) * j / SCENE_ROWS;
                    float yb = y0 + (y1 - y0) * (j + 1) / SCENE_ROWS;
                    for (int i = 0; i < SCENE_COLS; i++) {
                        float xa = x0 + (x1 - x0) * i / SCENE_COLS;
                        float xb = x0 + (x1 - x0) * (i + 1) / SCENE_COLS;
                        sceneVertex(b, m, xa, ya, refW);
                        sceneVertex(b, m, xa, yb, refW);
                        sceneVertex(b, m, xb, yb, refW);
                        sceneVertex(b, m, xb, ya, refW);
                    }
                }
                BufferUploader.drawWithShader(b.end());
            }
            caScale = 0F;
        } catch (Throwable ignored) {
            // never break the game because of a graphics detail
        } finally {
            RenderSystem.colorMask(true, true, true, true);
        }
    }

    /**
     * The pixel-art elements are drawn WITHOUT any bending into a buffer twice as big as the screen, and then that picture is laid
     * over the screen as a net of small quads whose corners are moved by the same warp + lens + fisheye as everything else (linear
     * filtering). So the cells keep their proportions and their edges are smooth instead of jumping from pixel to pixel.
     * Returns false when it cannot be done (the caller then draws the old way).
     */
    private static boolean drawPixelArt(PoseStack ps, int w, int h, int refW, float zoom, boolean blinkOn) {
        if (!overlayOk) return false;
        Minecraft mc = Minecraft.getInstance();
        RenderTarget main = mc.getMainRenderTarget();
        try {
            int tw = main.width * OVERLAY_SS, th = main.height * OVERLAY_SS;
            if (overlay == null) {
                overlay = new TextureTarget(tw, th, false, Minecraft.ON_OSX);
                overlay.setFilterMode(GL11.GL_LINEAR);
                overlay.setClearColor(0F, 0F, 0F, 0F);
            } else if (overlay.width != tw || overlay.height != th) {
                overlay.resize(tw, th, Minecraft.ON_OSX);
            }
            overlay.setClearColor(0F, 0F, 0F, 0F);
            overlay.clear(Minecraft.ON_OSX);
            overlay.bindWrite(true);
            capture = true;
            snapVtx = false;
            try {
                beginQuads(ps);
                drawBattery();
                drawTopBar(refW, zoom);
                drawRec(refW, blinkOn);
                drawTimer(refW);
                drawCross(refW);
                endQuads();
            } finally {
                capture = false;
                main.bindWrite(true);
            }

            // the net: every corner goes through warp + lens + fisheye, the picture is read at the calm place of that corner
            RenderSystem.enableBlend();
            RenderSystem.blendFuncSeparate(GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                    GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);   // the buffer holds premultiplied colours
            RenderSystem.disableCull();
            RenderSystem.setShader(GameRenderer::getPositionTexShader);
            RenderSystem.setShaderColor(1F, 1F, 1F, 1F);
            RenderSystem.setShaderTexture(0, overlay.getColorTextureId());
            Matrix4f m = ps.last().pose();
            float s = h / (float) REF_H;
            int cols = Math.max(1, (int) Math.ceil(refW / OVERLAY_CELL));
            int rows = Math.max(1, (int) Math.ceil(REF_H / OVERLAY_CELL));
            BufferBuilder b = Tesselator.getInstance().getBuilder();
            b.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX);
            for (int j = 0; j < rows; j++) {
                float ya = REF_H * (float) j / rows, yb = REF_H * (float) (j + 1) / rows;
                for (int i = 0; i < cols; i++) {
                    float xa = refW * (float) i / cols, xb = refW * (float) (i + 1) / cols;
                    netVertex(b, m, xa, ya, s, w, h);
                    netVertex(b, m, xa, yb, s, w, h);
                    netVertex(b, m, xb, yb, s, w, h);
                    netVertex(b, m, xb, ya, s, w, h);
                }
            }
            BufferUploader.drawWithShader(b.end());
            RenderSystem.defaultBlendFunc();
            RenderSystem.disableBlend();
            return true;
        } catch (Throwable t) {
            // never break the game because of a graphics detail: from now on the old way is used
            overlayOk = false;
            capture = false;
            try { if (qb != null) qb.end(); } catch (Throwable ignored) { }
            qb = null;
            qm = null;
            try { main.bindWrite(true); } catch (Throwable ignored) { }
            RenderSystem.defaultBlendFunc();
            return false;
        }
    }

    private static void netVertex(BufferBuilder b, Matrix4f m, float rx, float ry, float s, int w, int h) {
        warp(rx, ry, TMP_A);
        bend(TMP_A[0], TMP_A[1], TMP_D);
        b.vertex(m, TMP_D[0], TMP_D[1], 0F).uv(rx * s / w, 1F - ry * s / h).endVertex();
    }

    private static void sceneVertex(BufferBuilder b, Matrix4f m, float rx, float ry, int refW) {
        warp(rx, ry, TMP_C);
        float px = rx + (TMP_C[0] - rx) * SCENE_BEND;
        float py = ry + (TMP_C[1] - ry) * SCENE_BEND;
        // chromatic aberration of the original: the shift grows with the CUBE of the distance from the middle
        // (Unity: uv - texel * chromaticAberration * coords * dot(coords, coords)); here only the green channel is moved (red + blue together look pink)
        float dxn = (px - refW * 0.5F) / (refW * 0.5F), dyn = (py - REF_H * 0.5F) / (REF_H * 0.5F);
        float fe = 1F + caScale * (dxn * dxn + dyn * dyn);
        px = refW * 0.5F + (px - refW * 0.5F) * fe;
        py = REF_H * 0.5F + (py - REF_H * 0.5F) * fe;
        // the picture is sampled at (uv - fisheye offset)
        fishOffset(rx, ry, refW, TMP_B);
        float u = Mth.clamp((rx + 0F) / refW - TMP_B[0] / refW, 0F, 1F);
        float vv = (1F - ry / REF_H) + TMP_B[1] / REF_H;      // frame buffer textures are upside down
        float v = Mth.clamp(vv, 0F, 1F);
        if (CameraEffects.flipped()) { px = refW - px; py = REF_H - py; }      // upside down: the whole bent picture is rotated by 180 degrees around the middle of the screen
        b.vertex(m, px, py, 0F).uv(u, v).endVertex();
    }

    // ------------------------------------------------------------------------------------------
    //  Frame deformation
    // ------------------------------------------------------------------------------------------

    private static void computeFrame(int refW, float tg) {
        restL = 19F;
        restR = refW - 24F;
        restT = 21F;
        restB = 383F;

        float teleportExtra = Math.round(tg * 18F);
        float v = CameraEffects.frameVertical() + teleportExtra * CameraEffects.teleportSignX();
        float hz = CameraEffects.frameHorizontal() + teleportExtra * CameraEffects.teleportSignY();
        vBend = CameraEffects.frameVerticalBend() + tg * 16F * CameraEffects.teleportSignX();
        hBend = CameraEffects.frameHorizontalBend() + tg * 14F * CameraEffects.teleportSignY();

        defL = restL + v;
        defR = restR - v;
        defT = restT + hz;
        defB = restB - hz;

        // Safety: never let the shape fold over itself.
        if (defR - defL < 40F) { float m = (defL + defR) * 0.5F; defL = m - 20F; defR = m + 20F; }
        if (defB - defT < 40F) { float m = (defT + defB) * 0.5F; defT = m - 20F; defB = m + 20F; }
    }

    /**
     * Maps a point of the calm HUD to its place in the deformed HUD. The four edges of the frame are
     * the boundary; everything inside is blended between them (Coons patch), so a point near the top
     * edge bends exactly like the top edge, a point near the left edge bends like the left edge, and
     * the middle of the screen stays calm. The result is written to out[0], out[1].
     */
    private static void warp(float x, float y, float[] out) {
        float u = (x - restL) / (restR - restL);
        float w = (y - restT) / (restB - restT);
        float su = (float) Math.sin(Math.PI * Math.min(1F, Math.max(0F, u)));
        float sw = (float) Math.sin(Math.PI * Math.min(1F, Math.max(0F, w)));
        float wPx = defR - defL;
        float hPx = defB - defT;

        // X: the left/right sides bulge by vBend, fading towards the middle column.
        out[0] = defL + u * wPx + vBend * sw * (1F - 2F * u);
        // Y: the top/bottom sides bulge by hBend, fading towards the middle row.
        out[1] = defT + w * hPx + hBend * su * (1F - 2F * w);
    }

    // ------------------------------------------------------------------------------------------
    //  Batch of coloured quads
    // ------------------------------------------------------------------------------------------

    private static void beginQuads(PoseStack ps) {
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.disableCull();
        RenderSystem.setShader(GameRenderer::getPositionColorShader);
        qb = Tesselator.getInstance().getBuilder();
        qb.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        qm = ps.last().pose();
    }

    private static void endQuads() {
        BufferUploader.drawWithShader(qb.end());
        RenderSystem.disableBlend();
        qb = null;
        qm = null;
    }

    /** the lens and the fisheye of a point that already went through warp(); the result is written to out. */
    private static void bend(float x, float y, float[] out) {
        if (LENS > 0F || LENS_H != 0F) {
            float cx = (restL + restR) * 0.5F, cy = (restT + restB) * 0.5F;
            float hx = Math.max(1F, (restR - restL) * 0.5F), hy = Math.max(1F, (restB - restT) * 0.5F);
            float dx = (x - cx) / hx, dy = (y - cy) / hy;
            // the vertical sides bow sideways (LENS); the horizontal sides bow up / down (LENS_H, 0 = they stay straight)
            x = cx + (x - cx) * (1F + LENS * (1F - dy * dy));
            y = cy + (y - cy) * (1F + LENS_H * (1F - dx * dx));
        }
        fishOffset(x, y, curRefW, TMP_B);
        out[0] = x + TMP_B[0];
        out[1] = y + TMP_B[1];
        if (CameraEffects.flipped()) {       // upside down: the camera interface is rotated by 180 degrees around the middle of the screen, like the picture
            out[0] = curRefW - out[0];
            out[1] = REF_H - out[1];
        }
    }

    private static final float[] TMP_D = new float[2];

    private static void vtx(float x, float y, int argb) {
        bend(x, y, TMP_D);
        x = TMP_D[0];
        y = TMP_D[1];
        if (snapVtx) {
            x = Math.round(x * curDpr) / curDpr;
            y = Math.round(y * curDpr) / curDpr;
        }
        qb.vertex(qm, x, y, 0F)
                .color((argb >> 16) & 255, (argb >> 8) & 255, argb & 255, (argb >>> 24) & 255)
                .endVertex();
    }

    /** A filled rectangle that is cut into small cells; every cell corner goes through warp(). */
    private static void wRect(float x0, float y0, float x1, float y1, int argb) {
        if (capture) {
            // not bent here: the whole picture of the elements is bent later, as one image
            int r = (argb >> 16) & 255, g = (argb >> 8) & 255, bl = argb & 255, a = (argb >>> 24) & 255;
            qb.vertex(qm, x0, y0, 0F).color(r, g, bl, a).endVertex();
            qb.vertex(qm, x0, y1, 0F).color(r, g, bl, a).endVertex();
            qb.vertex(qm, x1, y1, 0F).color(r, g, bl, a).endVertex();
            qb.vertex(qm, x1, y0, 0F).color(r, g, bl, a).endVertex();
            return;
        }
        int nx = Math.max(1, (int) Math.ceil((x1 - x0) / CELL));
        int ny = Math.max(1, (int) Math.ceil((y1 - y0) / CELL));
        for (int j = 0; j < ny; j++) {
            float ya = y0 + (y1 - y0) * j / ny;
            float yb = y0 + (y1 - y0) * (j + 1) / ny;
            for (int i = 0; i < nx; i++) {
                float xa = x0 + (x1 - x0) * i / nx;
                float xb = x0 + (x1 - x0) * (i + 1) / nx;
                warp(xa, ya, TMP_A);
                vtx(TMP_A[0], TMP_A[1], argb);
                warp(xa, yb, TMP_A);
                vtx(TMP_A[0], TMP_A[1], argb);
                warp(xb, yb, TMP_A);
                vtx(TMP_A[0], TMP_A[1], argb);
                warp(xb, ya, TMP_A);
                vtx(TMP_A[0], TMP_A[1], argb);
            }
        }
    }

    // ------------------------------------------------------------------------------------------
    //  The frame: ONE closed, smooth, anti-aliased line
    // ------------------------------------------------------------------------------------------

    /**
     * The four edges are sampled into one closed loop of points. Every point gets a normal (corners
     * get a mitred one), and the line is drawn as a strip: a solid core with soft, transparent
     * edges on both sides. No pixel rounding, so no stair-steps ("ribs") and no popping corners.
     */
    private static void drawFrameLine(float dpr) {
        float wPx = defR - defL;
        float hPx = defB - defT;
        int nx = Math.min(300, Math.max(8, (int) Math.ceil(wPx / 5F)));
        int ny = Math.min(120, Math.max(8, (int) Math.ceil(hPx / 5F)));

        int n = 0;
        for (int i = 0; i < nx; i++) {            // top, left -> right
            float t = i / (float) nx;
            FX[n] = defL + t * wPx;
            FY[n] = defT + hBend * (float) Math.sin(Math.PI * t);
            n++;
        }
        for (int i = 0; i < ny; i++) {            // right, top -> bottom
            float t = i / (float) ny;
            FX[n] = defR - vBend * (float) Math.sin(Math.PI * t);
            FY[n] = defT + t * hPx;
            n++;
        }
        for (int i = 0; i < nx; i++) {            // bottom, right -> left
            float t = 1F - i / (float) nx;
            FX[n] = defL + t * wPx;
            FY[n] = defB - hBend * (float) Math.sin(Math.PI * t);
            n++;
        }
        for (int i = 0; i < ny; i++) {            // left, bottom -> top
            float t = 1F - i / (float) ny;
            FX[n] = defL + vBend * (float) Math.sin(Math.PI * t);
            FY[n] = defT + t * hPx;
            n++;
        }

        // normals (mitred at the corners)
        for (int i = 0; i < n; i++) {
            int a = (i + n - 1) % n, b = (i + 1) % n;
            float d1x = FX[i] - FX[a], d1y = FY[i] - FY[a];
            float d2x = FX[b] - FX[i], d2y = FY[b] - FY[i];
            float l1 = (float) Math.sqrt(d1x * d1x + d1y * d1y);
            float l2 = (float) Math.sqrt(d2x * d2x + d2y * d2y);
            if (l1 < 1e-4F) { d1x = d2x; d1y = d2y; l1 = Math.max(l2, 1e-4F); }
            if (l2 < 1e-4F) { d2x = d1x; d2y = d1y; l2 = Math.max(l1, 1e-4F); }
            float n1x = -d1y / l1, n1y = d1x / l1;
            float n2x = -d2y / l2, n2y = d2x / l2;
            float mx = n1x + n2x, my = n1y + n2y;
            float ml = (float) Math.sqrt(mx * mx + my * my);
            if (ml < 1e-4F) { mx = n1x; my = n1y; ml = 1F; }
            mx /= ml;
            my /= ml;
            float miter = 1F / Math.max(0.4F, mx * n1x + my * n1y);
            OX[i] = mx * miter;
            OY[i] = my * miter;
        }

        float hw = Math.max(0.3F, 0.75F / dpr);     // half thickness of the solid core (the original line is 2 screen pixels)
        float feather = Math.max(0.25F, 0.4F / dpr); // soft edge
        float[] off = {-(hw + feather), -hw, hw, hw + feather};
        int[] col = {FRAME_CLEAR, FRAME, FRAME, FRAME_CLEAR};

        for (int i = 0; i < n; i++) {
            int j = (i + 1) % n;
            for (int band = 0; band < 3; band++) {
                float oa = off[band], ob = off[band + 1];
                vtx(FX[i] + OX[i] * oa, FY[i] + OY[i] * oa, col[band]);
                vtx(FX[j] + OX[j] * oa, FY[j] + OY[j] * oa, col[band]);
                vtx(FX[j] + OX[j] * ob, FY[j] + OY[j] * ob, col[band + 1]);
                vtx(FX[i] + OX[i] * ob, FY[i] + OY[i] * ob, col[band + 1]);
            }
        }
    }

    // ------------------------------------------------------------------------------------------
    //  HUD elements (all through warp())
    // ------------------------------------------------------------------------------------------

    // Pixel-art look of the original: every element is a grid of cells, 1 screen pixel apart. The sizes were measured on a
    // 1920x1080 screenshot of the original (1 reference pixel = 2.6 screen pixels); the cells of the original are not exactly square.
    private static final float BATT_CW = 2.49F, BATT_CH = 2.17F;   // 25 cells wide (23 + nub) x 11 high
    private static final float BAR_CW = 2.90F, BAR_CH = 2.18F;     // 55 x 5 cells
    private static final float REC_CW = 2.54F, REC_CH = 2.34F;     // letters: 17 x 7 cells
    private static final float DOT_CW = 2.57F, DOT_CH = 2.64F;     // 7 x 7 cells
    private static final float TIME_CELL = 1.88F;

    private static final String[] REC_R = {"XXXX.", "X...X", "X...X", "XXXX.", "X.X..", "X..X.", "X...X"};
    private static final String[] REC_E = {"XXXXX", "X....", "X....", "XXXX.", "X....", "X....", "XXXXX"};
    private static final String[] REC_C = {".XXX.", "X...X", "X....", "X....", "X....", "X...X", ".XXX."};
    private static final String[][] REC_LETTERS = {REC_R, REC_E, REC_C};
    private static final String[] REC_DOT = {"..XXX..", ".XXXXX.", "XXXXXXX", "XXXXXXX", "XXXXXXX", ".XXXXX.", "..XXX.."};

    // 3x5 pixel digits (0, 2 and 5 copied from the reference; the others drawn in the same style)
    private static final String[][] DIGITS = {
            {".X.", "X.X", "X.X", "X.X", ".X."},   // 0
            {".X.", "XX.", ".X.", ".X.", "XXX"},   // 1
            {"XXX", "..X", ".X.", "X..", "XXX"},   // 2
            {"XX.", "..X", ".X.", "..X", "XX."},   // 3 (rounded like the 0: the old one had extra cells and looked like an 8)
            {"X.X", "X.X", "XXX", "..X", "..X"},   // 4
            {"XXX", "X..", ".X.", "..X", "XX."},   // 5
            {".XX", "X..", "XX.", "X.X", ".X."},   // 6
            {"XXX", "..X", ".X.", ".X.", ".X."},   // 7
            {"XXX", "X.X", "XXX", "X.X", "XXX"},   // 8 (not seen in the photos: drawn so that it differs from 3)
            {".X.", "X.X", ".XX", "..X", "XX."}    // 9
    };

    /** a coordinate rounded to a whole screen pixel. */
    private static float snapPx(float v) {
        return Math.round(v * curDpr) / curDpr;
    }

    /** One pixel-art cell: grid origin (ox, oy), cell size (cw, ch), position/size in cells. 1 screen pixel is left free between cells. */
    private static void cell(float ox, float oy, float cw, float ch, float col, float row, float wc, float hc, int argb) {
        float seam = 1F / curDpr;
        float x0 = snapPx(ox + col * cw), x1 = snapPx(ox + (col + wc) * cw) - seam;
        float y0 = snapPx(oy + row * ch), y1 = snapPx(oy + (row + hc) * ch) - seam;
        if (x1 <= x0) x1 = x0 + seam;
        if (y1 <= y0) y1 = y0 + seam;
        wRect(x0, y0, x1, y1, argb);
    }

    private static void bitmap(float ox, float oy, float cw, float ch, float col0, String[] rows, int argb) {
        for (int r = 0; r < rows.length; r++) {
            for (int c = 0; c < rows[r].length(); c++) {
                if (rows[r].charAt(c) == 'X') cell(ox, oy, cw, ch, col0 + c, r, 1F, 1F, argb);
            }
        }
    }

    /** Battery: outline 23 x 11 cells, nub 2 x 5 cells, 21 x 9 checkerboard inside. */
    private static void drawBattery() {
        float x = 32.3F, y = 34.6F, cw = BATT_CW, ch = BATT_CH;
        int bodyW = 23, bodyH = 11;
        for (int c = 0; c < bodyW; c++) {
            cell(x, y, cw, ch, c, 0, 1, 1, GRAY_EDGE);
            cell(x, y, cw, ch, c, bodyH - 1, 1, 1, GRAY_EDGE);
        }
        for (int r = 1; r < bodyH - 1; r++) {
            cell(x, y, cw, ch, 0, r, 1, 1, GRAY_EDGE);
            cell(x, y, cw, ch, bodyW - 1, r, 1, 1, GRAY_EDGE);
        }
        for (int r = 3; r <= 7; r++) {
            cell(x, y, cw, ch, bodyW, r, 1, 1, GRAY_EDGE);
            cell(x, y, cw, ch, bodyW + 1, r, 1, 1, GRAY_EDGE);
        }
        for (int i = 0; i < bodyW - 2; i++) {
            for (int j = 0; j < bodyH - 2; j++) {
                if (((i + j) & 1) != 0) continue;
                cell(x, y, cw, ch, 1 + i, 1 + j, 1, 1, BATT_LIT);
            }
        }
    }

    /** Long bar at the top centre (55 x 5 cells); the small hollow marker slides along it as the zoom grows. */
    private static void drawTopBar(int refW, float zoom) {
        float cw = BAR_CW, ch = BAR_CH;
        int cols = 55;
        float x = refW * 0.5F - cols * cw * 0.5F + 1.1F, y = 32.7F;
        for (int c = 1; c < cols - 1; c++) {
            cell(x, y, cw, ch, c, 0, 1, 1, GRAY_EDGE);
            cell(x, y, cw, ch, c, 4, 1, 1, GRAY_EDGE);
        }
        for (int r = 1; r <= 3; r++) {
            cell(x, y, cw, ch, 0, r, 1, 1, GRAY_EDGE);
            cell(x, y, cw, ch, cols - 1, r, 1, 1, GRAY_EDGE);
        }
        int hc = 1 + Math.round(Mth.clamp(zoom, 0F, 1F) * (cols - 7));   // marker start column
        for (int c = 1; c <= 3; c++) {
            cell(x, y, cw, ch, hc + c, 1, 1, 1, GRAY_LIT);
            cell(x, y, cw, ch, hc + c, 3, 1, 1, GRAY_LIT);
        }
        cell(x, y, cw, ch, hc, 2, 1, 1, GRAY_LIT);
        cell(x, y, cw, ch, hc + 4, 2, 1, 1, GRAY_LIT);
    }

    /** The red dot (always on) and the pixel letters REC (blinking). */
    private static void drawRec(int refW, boolean blinkOn) {
        float pitch = 6F;
        float tx = refW - 77.6F, ty = 35.7F;
        float dx = refW - 100.3F, dy = 34.2F;
        bitmap(dx, dy, DOT_CW, DOT_CH, 0F, REC_DOT, RED);
        if (blinkOn) {
            for (int i = 0; i < 3; i++) bitmap(tx, ty, REC_CW, REC_CH, i * pitch, REC_LETTERS[i], RED);
        }
    }

    private static void drawTimer(int refW) {
        float right = refW - 36.7F;
        int secs = recTicks / 20;
        String time = String.format("%02d:%02d:%02d", secs / 3600, (secs / 60) % 60, secs % 60);
        float cs = TIME_CELL;

        int total = 0;
        for (int i = 0; i < time.length(); i++) total += time.charAt(i) == ':' ? 2 : 4;
        total -= 1;
        float x = right - total * cs, y = 56.9F;

        int col = 0;
        for (int i = 0; i < time.length(); i++) {
            char ch = time.charAt(i);
            if (ch == ':') {
                cell(x, y, cs, cs, col, 1, 1, 1, GRAY_LIT);
                cell(x, y, cs, cs, col, 4, 1, 1, GRAY_LIT);
                col += 2;
            } else {
                bitmap(x, y, cs, cs, col, DIGITS[ch - '0'], GRAY_LIT);
                col += 4;
            }
        }
    }

    /** ONE plus: 3 screen pixels thick, 93 long (the original picture is 31 pixels x 3), faint. The middle is drawn only once. */
    /** half-length of the plus in reference pixels (was 17.9 for both). The original: about 89 x 85 screen pixels at 1080p. */
    private static final float CROSS_HALF_X = 16.95F, CROSS_HALF_Y = 16.0F;

    private static void drawCross(int refW) {
        float mx = refW * 0.5F - 0.8F, my = REF_H * 0.5F - 2.7F;
        float halfX = CROSS_HALF_X, halfY = CROSS_HALF_Y, t = 1.15F;
        int c = 0x26FFFFFF;
        float cx0 = snapPx(mx - t * 0.5F), cx1 = snapPx(mx + t * 0.5F);
        float cy0 = snapPx(my - t * 0.5F), cy1 = snapPx(my + t * 0.5F);
        if (cx1 <= cx0) cx1 = cx0 + 1F / curDpr;
        if (cy1 <= cy0) cy1 = cy0 + 1F / curDpr;
        wRect(snapPx(mx - halfX), cy0, snapPx(mx + halfX), cy1, c);        // horizontal bar, full length
        wRect(cx0, snapPx(my - halfY), cx1, cy0, c);                       // vertical: above the middle
        wRect(cx0, cy1, cx1, snapPx(my + halfY), c);                       // vertical: below the middle
    }

    // ------------------------------------------------------------------------------------------
    //  Vignette and grain (unchanged)
    // ------------------------------------------------------------------------------------------

    /**
     * VIGNETTE of the original game (Unity "Hidden/VignetteShader"): colour * (1 - vignetteIntensity * dot(d, d)), where
     * d = (uv - 0.5) * 2, so it is 0 in the middle and 2 in the corners. Here it is a black layer with the alpha
     * vignetteIntensity * dot(d, d) over a fine net: the picture is multiplied by exactly the same factor.
     * VIGNETTE_INTENSITY: 0.30 = soft, 0.45 = like the original photos, 0.60 = heavy (corners almost black).
     */
    private static final float VIGNETTE_INTENSITY = 0.45F;
    private static final int VIG_COLS = 48, VIG_ROWS = 27;

    private static void drawVignette(PoseStack ps, int w, int h) {
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.disableCull();
        RenderSystem.setShader(GameRenderer::getPositionColorShader);
        Matrix4f m = ps.last().pose();
        BufferBuilder b = Tesselator.getInstance().getBuilder();
        b.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        for (int j = 0; j < VIG_ROWS; j++) {
            float ya = h * j / (float) VIG_ROWS, yb = h * (j + 1) / (float) VIG_ROWS;
            for (int i = 0; i < VIG_COLS; i++) {
                float xa = w * i / (float) VIG_COLS, xb = w * (i + 1) / (float) VIG_COLS;
                vigVertex(b, m, xa, ya, i, j);
                vigVertex(b, m, xa, yb, i, j + 1);
                vigVertex(b, m, xb, yb, i + 1, j + 1);
                vigVertex(b, m, xb, ya, i + 1, j);
            }
        }
        BufferUploader.drawWithShader(b.end());
        RenderSystem.disableBlend();
    }

    private static void vigVertex(BufferBuilder b, Matrix4f m, float x, float y, int gi, int gj) {
        float dx = (gi / (float) VIG_COLS - 0.5F) * 2F;
        float dy = (gj / (float) VIG_ROWS - 0.5F) * 2F;
        float a = Mth.clamp(VIGNETTE_INTENSITY * (dx * dx + dy * dy), 0F, 1F);
        b.vertex(m, x, y, 0F).color(0, 0, 0, Math.round(a * 255F)).endVertex();
    }

    /**
     * GRAIN AND SCRATCHES (the shader of the original, Unity "Hidden/Noise Shader RGB"):
     *     colour = picture + (grain * 2 - 1) * Intensity.x + (scratch * 2 - 1) * Intensity.y
     * The textures of the original are used. The signed part (grain * 2 - 1) is split into two ready textures: "_pos" holds
     * max(2t - 1, 0) and "_neg" holds max(1 - 2t, 0), so the sum is made by one additive and one subtracting pass without any
     * clamping error (no darkening, no black flashes, however strong the intensity is).
     * GRAIN: like before our textures - the whole picture, moved to a new random place EVERY frame (fast, "boiling"); the strength is the
     * original's dice (GlitchPort.grainMax: the calm cache value, rising with the sanity loss).
     * SCRATCHES: the scratch texture of the ORIGINAL, over the whole screen, added by the same formula. Our old technique decides
     * WHEN and HOW they move: they exist only while scratchMax is above its calm value (the dice of the original, from about 50% sanity
     * loss), they jump to a new place about 10 times a second, drift while they live and their opacity changes. They also show
     * during the teleport glitch, together with the grain burst.
     */
    private static final ResourceLocation GRAIN_POS = new ResourceLocation(SlenderCamMod.ID, "textures/gui/noise_grain_pos.png");
    private static final ResourceLocation GRAIN_NEG = new ResourceLocation(SlenderCamMod.ID, "textures/gui/noise_grain_neg.png");
    private static final ResourceLocation SCRATCH_POS = new ResourceLocation(SlenderCamMod.ID, "textures/gui/noise_scratch_pos.png");
    private static final ResourceLocation SCRATCH_NEG = new ResourceLocation(SlenderCamMod.ID, "textures/gui/noise_scratch_neg.png");
    private static final int GRAIN_TEX_SIZE = 256, SCRATCH_TEX_SIZE = 512;
    /** 1 = the strength of the original; 0.8 keeps the strength of our old grain. */
    private static final float GRAIN_GAIN = 0.80F;
    /** strength of the scratch lines (1 = the original's scratchMax as it is). */
    private static final float SCRATCH_GAIN = 1.0F;
    /** strength of the scratches during the teleport glitch (scratchMax is not lifted by the dice then). */
    private static final float TELEPORT_SCRATCH = 0.55F;
    /** the teleport burst: the old formula (an almost opaque static over the picture) with a texture made from the original grain (contrast stretched). */
    private static final ResourceLocation GRAIN_BURST = new ResourceLocation(SlenderCamMod.ID, "textures/gui/noise_grain_burst.png");

    private static int clamp255(int v) { return v < 0 ? 0 : Math.min(v, 255); }

    private static float scratchU, scratchV, scratchDU, scratchDV, scratchOp = 1F, scratchFlick = 1F;
    private static long scratchUntil, scratchLastMs;

    /**
     * The scratches (our technique, the texture of the original): while scratchMax is above its calm value they exist; every 40-240 ms
     * they jump to a new place, between the jumps they drift, and the opacity changes (a new level at every jump, a small flicker between).
     * Returns the strength (0 = no scratches).
     */
    private static float updateScratches() {
        float excess = GlitchPort.scratchMax() - GlitchPort.SCRATCH_CACHE;
        if (excess <= 0.003F) { scratchUntil = 0L; scratchLastMs = 0L; return 0F; }
        long now = System.currentTimeMillis();
        float dt = scratchLastMs == 0L ? 0F : Math.min(0.1F, (now - scratchLastMs) / 1000F);
        scratchLastMs = now;
        if (now >= scratchUntil) {
            scratchU = RND.nextInt(SCRATCH_TEX_SIZE);
            scratchV = RND.nextInt(SCRATCH_TEX_SIZE);
            scratchDU = (RND.nextFloat() - 0.5F) * 60F;           // drift, texels per second
            scratchDV = (RND.nextFloat() - 0.5F) * 200F;
            scratchOp = 0.45F + 0.55F * RND.nextFloat();          // opacity of this scratch
            scratchUntil = now + 40L + (long) (RND.nextFloat() * 200F);
        }
        scratchU += scratchDU * dt;
        scratchV += scratchDV * dt;
        scratchFlick = 0.75F + 0.25F * RND.nextFloat();           // the opacity flickers while it lives
        return SCRATCH_GAIN * GlitchPort.scratchMax() * scratchOp * scratchFlick;
    }

    private static void drawGrain(PoseStack ps, int w, int h, float gi, float fl, boolean real) {
        Minecraft mc = Minecraft.getInstance();
        double g = mc.getWindow().getGuiScale();
        int regionW = Math.max(1, (int) Math.round(w * g));

        if (fl > 0F) {
            // TELEPORT: the camera grain pushed to an almost opaque burst, a new random place every frame (as before) ...
            int rh = Math.max(1, (int) Math.round(h * g));
            RenderSystem.enableBlend();
            RenderSystem.defaultBlendFunc();
            RenderSystem.setShader(GameRenderer::getPositionTexShader);
            RenderSystem.setShaderTexture(0, GRAIN_BURST);
            RenderSystem.setShaderColor(1F, 1F, 1F, 0.90F + 0.07F * RND.nextFloat());
            GuiCompat.blit(ps, 0, 0, w, h, RND.nextInt(GRAIN_TEX_SIZE), RND.nextInt(GRAIN_TEX_SIZE), regionW, rh, GRAIN_TEX_SIZE, GRAIN_TEX_SIZE);
            RenderSystem.setShaderColor(1F, 1F, 1F, 1F);
            RenderSystem.disableBlend();
            // ... and the scratches of the original are seen together with it
            float tpScratch = TELEPORT_SCRATCH * (0.6F + 0.4F * RND.nextFloat());
            noiseLayer(ps, w, h, g, regionW, RND.nextInt(SCRATCH_TEX_SIZE), RND.nextInt(SCRATCH_TEX_SIZE), 0F, tpScratch, false);
            return;
        }

        float grainI = GRAIN_GAIN * (real ? GlitchPort.grainMax() : Math.max(0F, GlitchPort.grainMax() - GlitchPort.NOISE_CACHE));   // no camera: no calm grain, only what the sanity loss adds       // calm = the cache value, rises with the sanity loss
        float scratchI = updateScratches();
        if (grainI <= 0.002F && scratchI <= 0.002F) return;

        float gu = RND.nextInt(GRAIN_TEX_SIZE), gv = RND.nextInt(GRAIN_TEX_SIZE);   // a new place EVERY frame
        noiseLayer(ps, w, h, g, regionW, gu, gv, 0F, grainI, true);
        noiseLayer(ps, w, h, g, regionW, scratchU, scratchV, 0F, scratchI, false);
    }

    /** one full-screen signed pass: the grain textures (grain = true) or the scratch textures. */
    private static void noiseLayer(PoseStack ps, int w, int h, double g, int regionW, float u0, float v0, float unused, float intensity, boolean grain) {
        if (intensity <= 0.002F) return;
        try {
            RenderSystem.enableBlend();
            RenderSystem.blendFunc(GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE);
            RenderSystem.colorMask(true, true, true, false);
            RenderSystem.disableCull();
            if (grain) signedPass(ps, w, 0, h, g, GRAIN_POS, GRAIN_NEG, GRAIN_TEX_SIZE, u0, v0, regionW, intensity);
            else signedPass(ps, w, 0, h, g, SCRATCH_POS, SCRATCH_NEG, SCRATCH_TEX_SIZE, u0, v0, regionW, intensity);
        } finally {
            GL14.glBlendEquation(GL14.GL_FUNC_ADD);
            RenderSystem.colorMask(true, true, true, true);
            RenderSystem.setShaderColor(1F, 1F, 1F, 1F);
            RenderSystem.defaultBlendFunc();
            RenderSystem.disableBlend();
        }
    }

    /**
     * picture += (texture * 2 - 1) * intensity on the gui rows ya..yb: "+ intensity * pos" (add), then "- intensity * neg" (reverse subtract).
     * At every texel only one of the two is not zero, so there is no clamping error between the passes.
     */
    private static void signedPass(PoseStack ps, int w, int ya, int yb, double g, ResourceLocation pos, ResourceLocation neg,
                                   int texSize, float u0, float v0, int regionW, float intensity) {
        if (yb <= ya || intensity <= 0.002F) return;
        int regionH = Math.max(1, (int) Math.round((yb - ya) * g));
        float vv = v0 + (float) (ya * g);
        RenderSystem.setShader(GameRenderer::getPositionTexShader);
        RenderSystem.setShaderColor(intensity, intensity, intensity, 1F);
        GL14.glBlendEquation(GL14.GL_FUNC_ADD);
        RenderSystem.setShaderTexture(0, pos);
        GuiCompat.blit(ps, 0, ya, w, yb - ya, u0, vv, regionW, regionH, texSize, texSize);
        GL14.glBlendEquation(GL14.GL_FUNC_REVERSE_SUBTRACT);
        RenderSystem.setShaderTexture(0, neg);
        GuiCompat.blit(ps, 0, ya, w, yb - ya, u0, vv, regionW, regionH, texSize, texSize);
        GL14.glBlendEquation(GL14.GL_FUNC_ADD);
    }
}
