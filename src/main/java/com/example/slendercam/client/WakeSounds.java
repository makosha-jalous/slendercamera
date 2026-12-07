package com.example.slendercam.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.AbstractTickableSoundInstance;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;

/** The sounds of the waking up after the finale (assets/slendercamwake): the wind and the foley of the camera. Stereo files, not tied to any place. */
final class WakeSounds {
    static final String NS = "slendercamwake";
    private static WindLoop wind;

    private WakeSounds() {}

    /** the wind: plays (endless, quietly) until stopWind. */
    static void startWind(float volume) {
        stopWind();
        wind = new WindLoop(volume);
        Minecraft.getInstance().getSoundManager().play(wind);
    }

    /** the wind dies away in a fifth of a second and stops. */
    static void stopWind() {
        if (wind != null) wind.fadeOut();
        wind = null;
    }

    /** one piece of the foley of the camera (foley_1, foley_2 or foley_5), once. */
    static void playFoley(String name) {
        Minecraft.getInstance().getSoundManager().play(SimpleSoundInstance.forUI(
                net.minecraft.sounds.SoundEvent.createVariableRangeEvent(new ResourceLocation(NS, name)), 1.0F, 1.0F));
    }

    private static final class WindLoop extends AbstractTickableSoundInstance {
        private final float full;
        private boolean fading;

        WindLoop(float volume) {
            super(net.minecraft.sounds.SoundEvent.createVariableRangeEvent(new ResourceLocation(NS, "wake_wind")), SoundSource.MASTER, SoundInstance.createUnseededRandom());
            this.full = volume;
            this.looping = true;
            this.delay = 0;
            this.relative = true;
            this.attenuation = SoundInstance.Attenuation.NONE;
            this.x = 0.0D;
            this.y = 0.0D;
            this.z = 0.0D;
            this.volume = volume;
        }

        void fadeOut() {
            this.fading = true;
        }

        @Override
        public void tick() {
            if (this.fading) {
                this.volume -= this.full / 4.0F;          // 4 ticks = 0.2 s
                if (this.volume <= 0.0F) {
                    this.volume = 0.0F;
                    this.stop();
                }
            }
        }
    }
}
