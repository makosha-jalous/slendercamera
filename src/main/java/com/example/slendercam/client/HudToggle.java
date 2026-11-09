package com.example.slendercam.client;

import com.example.slendercam.SlenderCamMod;
import net.minecraft.client.KeyMapping;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RegisterKeyMappingsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.lwjgl.glfw.GLFW;

/** The key that brings back / hides the ordinary interface (hotbar, health, hunger...) while the camera viewfinder is on the screen. */
@Mod.EventBusSubscriber(modid = SlenderCamMod.ID, bus = Mod.EventBusSubscriber.Bus.MOD, value = Dist.CLIENT)
public final class HudToggle {
    private HudToggle() { }

    /** default key H (it can be changed in the controls menu, the "Slender Camera" group). */
    public static final KeyMapping KEY = new KeyMapping("Show / hide the ordinary interface (camera)",
            GLFW.GLFW_KEY_H, "Slender Camera");

    /** false = while the viewfinder is on, the ordinary interface is hidden (the default); true = it is shown. */
    static boolean showVanilla = false;

    @SubscribeEvent
    public static void register(RegisterKeyMappingsEvent e) {
        e.register(KEY);
    }
}
