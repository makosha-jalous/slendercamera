package com.example.slendercam.client;

import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RegisterClientCommandsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/** /camaudio original | old  - switches the sound layers between the original's logic and our previous setting. */
@Mod.EventBusSubscriber(modid = com.example.slendercam.SlenderCamMod.ID, value = Dist.CLIENT)
public final class AudioCommand {
    private AudioCommand() { }

    @SubscribeEvent
    public static void register(RegisterClientCommandsEvent e) {
        e.getDispatcher().register(Commands.literal("camaudio")
            .then(Commands.argument("mode", StringArgumentType.word())
                .suggests((c, b) -> { b.suggest("original"); b.suggest("old"); b.suggest("fast"); b.suggest("tick"); return b.buildFuture(); })
                .executes(c -> {
                    String m = StringArgumentType.getString(c, "mode");
                    if (m.equalsIgnoreCase("fast") || m.equalsIgnoreCase("tick")) {
                        boolean f = m.equalsIgnoreCase("fast");
                        GlitchPort.setFastAudio(f);
                        c.getSource().sendSuccess(Component.literal("camera sound volume: " + (f ? "every 20 ms" + (SoundFast.working() ? "" : " (NOT WORKING - per tick)") : "per game tick (50 ms)")), false);
                        return 1;
                    }
                    boolean on = m.equalsIgnoreCase("original");
                    if (!on && !m.equalsIgnoreCase("old")) {
                        c.getSource().sendFailure(Component.literal("/camaudio original | old | fast | tick"));
                        return 0;
                    }
                    GlitchPort.setOriginalAudio(on);
                    c.getSource().sendSuccess(Component.literal("camera sounds: " + (on ? "ORIGINAL" : "OLD (previous setting)")), false);
                    return 1;
                }))
            .executes(c -> {
                c.getSource().sendSuccess(Component.literal("camera sounds: " + (GlitchPort.ORIGINAL_AUDIO ? "ORIGINAL" : "OLD") + "  (/camaudio original | old)"), false);
                return 1;
            }));
    }
}
