package com.example.slendercam.client;

import net.minecraft.client.sounds.ChannelAccess;
import net.minecraft.client.sounds.SoundEngine;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.client.resources.sounds.SoundInstance;
import com.mojang.blaze3d.audio.Channel;
import org.lwjgl.openal.AL10;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Sets the volume of a playing sound at once (every 20 ms step of the glitch) instead of once per game tick (50 ms).
 * It goes around the sound engine of Minecraft: finds the OpenAL source of the sound and sets its gain on the sound thread.
 * Everything is found by the TYPE of the fields / methods (the names are scrambled in the game), and if anything is not found
 * or throws, the whole thing switches itself off for good and the normal per-tick volume goes on (nothing breaks).
 */
final class SoundFast {
    private SoundFast() { }

    private static boolean failed;
    private static Field engineField, mapField, sourceField;
    private static Method execute;
    private static final Map<SoundInstance, Float> SENT = new IdentityHashMap<>();

    static boolean working() { return !failed; }
    static void forget() { SENT.clear(); }

    /** gain 0..1 (already multiplied by everything). Does nothing if the sound is not playing (yet). */
    static void push(SoundManager sm, SoundInstance inst, float gain) {
        if (failed || inst == null) return;
        try {
            if (engineField == null) {
                for (Field f : SoundManager.class.getDeclaredFields()) {
                    if (f.getType() == SoundEngine.class) { f.setAccessible(true); engineField = f; break; }
                }
                if (engineField == null) throw new IllegalStateException("engine field");
                for (Method m : ChannelAccess.ChannelHandle.class.getDeclaredMethods()) {
                    if (m.getParameterCount() == 1 && m.getParameterTypes()[0] == Consumer.class) { m.setAccessible(true); execute = m; break; }
                }
                if (execute == null) throw new IllegalStateException("execute method");
                for (Field f : Channel.class.getDeclaredFields()) {
                    if (f.getType() == int.class && Modifier.isFinal(f.getModifiers()) && !Modifier.isStatic(f.getModifiers())) { f.setAccessible(true); sourceField = f; break; }
                }
                if (sourceField == null) throw new IllegalStateException("source field");
            }
            Object engine = engineField.get(sm);
            if (mapField == null) {
                for (Field f : SoundEngine.class.getDeclaredFields()) {
                    if (!Map.class.isAssignableFrom(f.getType())) continue;
                    f.setAccessible(true);
                    Map<?, ?> m = (Map<?, ?>) f.get(engine);
                    if (m == null) continue;
                    for (Object v : m.values()) {
                        if (v instanceof ChannelAccess.ChannelHandle) { mapField = f; break; }
                    }
                    if (mapField != null) break;
                }
                if (mapField == null) return;            // nothing is playing yet: look again later
            }
            Object handle = ((Map<?, ?>) mapField.get(engine)).get(inst);
            if (!(handle instanceof ChannelAccess.ChannelHandle)) return;
            float g = Math.max(0F, Math.min(1F, gain));
            Float last = SENT.get(inst);
            if (last != null && last == g) return;
            SENT.put(inst, g);
            final Field src = sourceField;
            Consumer<Channel> job = ch -> {
                try { AL10.alSourcef(src.getInt(ch), AL10.AL_GAIN, g); } catch (Throwable t) { failed = true; }
            };
            execute.invoke(handle, job);
        } catch (Throwable t) {
            failed = true;
            System.out.println("[slendercam] fast sound volume is off: " + t);
        }
    }
}
