package com.example.slendercam.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.GameRenderer;
import org.joml.Matrix4f;

/**
 * 1.20: the old static GuiComponent.fill / GuiComponent.blit (they took a PoseStack) do not exist any more. These two do the same with the
 * same arguments, so the drawing code of the 1.19.2 version stays as it was: blit uses the texture bound with RenderSystem.setShaderTexture(0, ...).
 */
final class GuiCompat {
    private GuiCompat() { }

    static void blit(PoseStack ps, int x, int y, int w, int h, float u, float v, int uw, int vh, int texW, int texH) {
        Matrix4f m = ps.last().pose();
        float u0 = u / texW, u1 = (u + uw) / texW, v0 = v / texH, v1 = (v + vh) / texH;
        RenderSystem.setShader(GameRenderer::getPositionTexShader);
        BufferBuilder b = Tesselator.getInstance().getBuilder();
        b.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX);
        b.vertex(m, x, y + h, 0F).uv(u0, v1).endVertex();
        b.vertex(m, x + w, y + h, 0F).uv(u1, v1).endVertex();
        b.vertex(m, x + w, y, 0F).uv(u1, v0).endVertex();
        b.vertex(m, x, y, 0F).uv(u0, v0).endVertex();
        BufferUploader.drawWithShader(b.end());
    }

    static void fill(PoseStack ps, int x0, int y0, int x1, int y1, int argb) {
        if (x0 > x1) { int t = x0; x0 = x1; x1 = t; }
        if (y0 > y1) { int t = y0; y0 = y1; y1 = t; }
        float a = (argb >> 24 & 255) / 255.0F, r = (argb >> 16 & 255) / 255.0F, g = (argb >> 8 & 255) / 255.0F, bl = (argb & 255) / 255.0F;
        Matrix4f m = ps.last().pose();
        RenderSystem.enableBlend();
        RenderSystem.setShader(GameRenderer::getPositionColorShader);
        BufferBuilder b = Tesselator.getInstance().getBuilder();
        b.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        b.vertex(m, x0, y1, 0F).color(r, g, bl, a).endVertex();
        b.vertex(m, x1, y1, 0F).color(r, g, bl, a).endVertex();
        b.vertex(m, x1, y0, 0F).color(r, g, bl, a).endVertex();
        b.vertex(m, x0, y0, 0F).color(r, g, bl, a).endVertex();
        BufferUploader.drawWithShader(b.end());
        RenderSystem.disableBlend();
    }
}
