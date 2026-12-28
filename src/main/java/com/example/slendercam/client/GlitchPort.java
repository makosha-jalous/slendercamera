package com.example.slendercam.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.AbstractTickableSoundInstance;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;


/**
 * Port of the class "Glitch" of Slender: The Arrival (FixedUpdate / Apply / Revert / Visuals / SoundVolume / Mixer).
 *
 * The original runs FixedUpdate 50 times a second (0.02 s). This class runs the same step 50 times a second too
 * (a fixed time step that is advanced from the render tick), so the dice, the flicker and the "scared" breathing have the
 * original timing. One dice per step decides for EVERYTHING at once: the chromatic aberration, the grain, the scratches,
 * the fisheye (picture + interface frame) and the sound layers.
 *
 *   glitchIntensity (I) = sanity LOSS in percent, 0..100 (the original: 100 - Sanity)
 *   dice:   Random.value < (I + 35) / 100  and  I > 0  ->  Apply (Visuals + SoundVolume), else Revert
 *
 * Sounds (all in the own namespace "slendercamfx", the old files are not used):
 *   san1 = static_light_full  (as before: the whole track, muted / unmuted by the dice; its volume formula is unchanged)
 *   static_medium_full  ONE track (not two): below 30 % it is the "staticglitch" slot of the original: volume 0.5 at any
 *                      loss above 0, started from the beginning when it is not playing, cut at once by every Revert (short
 *                      starts); from 30 % on the same track goes on as ONE straight track (no cuts), volume 0.5 rising to 1
 *   san3 = static_heavy_full    from 60 %: volume (I - 60) / 40, muted by the dice
 *   static glitch = static_glitch_orig  from 65 %: stutters at first (own chance, 35 % at 65 %), one straight track from 70 %,
 *                      and it thins out again below 70 % and is gone below 65 %; volume 0.5, muted by the dice
 * Static glitch, as heard in the original: 0..60 % - a 60 ms piece of a random file every 5 s exactly; 60..65 % (in view or not) - 1 s of a file,
 * 3 s of silence; from 65 % in view - the drawn file goes on as one straight track (see PULSE_* / BAND_* below).
 * (This assignment of the files to the slots is what the ear says; the names of the slots are those of the original.)
 * The sound engine of Minecraft changes volumes only once per game tick (20 times a second), so the sound layers see the
 * state of the last step before the tick; if a Revert happened between two ticks, staticglitch is still cut and restarted.
 */
final class GlitchPort {
    private GlitchPort() { }

    private static final String NS = "slendercamfx";

    /** seconds per original FixedUpdate step (Unity's default fixed time step). */
    static final float STEP = 0.02F;

    /** the values of the Unity components at the start of the game (the "cache" values of the original). */
    static final float VIGNETTE_CACHE = 0.2F;      // chromaticAberration
    static final float NOISE_CACHE = 0.2F;         // grainIntensityMax
    static final float SCRATCH_CACHE = 0.25F;      // scratchIntensityMax
    static final float FISHEYE_CACHE = 0F;         // strengthX / strengthY of the fisheye

    /** the chromatic aberration of the original goes up to 1.5 * 100 + 50 = 200. */
    static final float CHROMA_FULL = 200F;

    private static final RandomSource RNG = RandomSource.create();

    // ---- inputs (set every game tick) ----
    private static float inLoss;              // sanity loss, 0..100 (0 when the camera is down)
    private static boolean inSeen, inLost;
    /** the runs of the finale: the drawn staticglitch file plays (looped) until the next flash, as if he were in view; the breathing is always on. */
    static boolean holdClip;
    /** the next flash: the file that plays is cut and the randomizer draws a new one. */
    static void rerollClip() { rerollRequested = true; }
    private static boolean rerollRequested;

    // ---- state of the original ----
    private static float glitchIntensity;
    private static boolean diceOn;            // result of the last step: Apply (true) / Revert (false)
    private static boolean revertSinceTick;   // a Revert happened after the last game tick
    private static float chroma = VIGNETTE_CACHE;
    private static float grainMax = NOISE_CACHE;
    private static float scratchMax = SCRATCH_CACHE;
    private static float strengthX = FISHEYE_CACHE, strengthY = FISHEYE_CACHE;
    private static float scared;
    private static float san1, san2, san3, staticglitch;       // the fields of the original (san2 / san3 keep old values)
    private static float vol2, vol3, volG;                      // what the Mixer has set

    private static long lastNs;
    private static float acc;

    // ---- readers ----
    static float intensity() { return glitchIntensity; }
    static boolean dice() { return diceOn; }
    static float scared() { return scared; }
    private static long breathBoostUntilMs;
    /**
     * a flash (teleport, Escape): the breathing jumps to the FULL volume at once (it starts if it was silent) and stays there for ms,
     * then it falls by the usual rule (0.01 per step, but never below the level of the current sanity loss) = the same decay as always.
     */
    static void boostBreath(long ms) {
        breathBoostUntilMs = System.currentTimeMillis() + ms;
        scared = 1F;
    }
    static float strengthX() { return strengthX; }
    static float strengthY() { return strengthY; }
    static float grainMax() { return grainMax; }
    static float scratchMax() { return scratchMax; }
    /** 0..1: the chromatic aberration value of the original divided by its largest possible value. */
    static float chromaNorm() { return Mth.clamp((chroma - VIGNETTE_CACHE) / CHROMA_FULL, 0F, 1F); }
    static boolean fisheyeActive() { return strengthX != 0F || strengthY != 0F; }

    static void setInputs(float lossPercent, boolean seen, boolean lost) {
        inLoss = Mth.clamp(lossPercent, 0F, 100F);
        inSeen = seen;
        inLost = lost;
    }

    static void reset() {
        inLoss = 0F; inSeen = false; inLost = false;
        glitchIntensity = 0F;
        diceOn = false;
        scared = 0F;
        revert();
        revertSinceTick = true;
        lastNs = 0L;
        acc = 0F;
    }

    private static float range(float a, float b) {
        return a + (b - a) * RNG.nextFloat();       // Random.Range(a, b)
    }

    /** runs as many 0.02 s steps as real time has passed (called once per rendered frame). */
    static void advance(long nowNs, boolean paused) {
        if (lastNs == 0L || paused) {
            lastNs = nowNs;
            return;
        }
        acc += Math.min(0.25F, (nowNs - lastNs) / 1e9F);
        lastNs = nowNs;
        int n = 0;
        while (acc >= STEP && n < 10) {
            acc -= STEP;
            fixedUpdate();
            n++;
        }
        if (acc >= STEP) acc = 0F;
        if (n > 0 && fastNow()) fastPush();
        revertInBatch = false;
    }

    /** every 20 ms step: the volumes of the loops and the cut / start of the plain staticglitch, at once and not at the next game tick. */
    private static void fastPush() {
        Minecraft mc = Minecraft.getInstance();
        SoundManager sm = mc.getSoundManager();
        float mv = CameraEffects.MASTER_VOLUME;
        if (light != null && glitchIntensity > 0F) SoundFast.push(sm, light, volG * LIGHT_VOLUME * mv);
        if (medOrig != null && glitchIntensity > 30F) SoundFast.push(sm, medOrig, vol2 * MEDIUM_VOLUME * mv);
        if (heavy != null && glitchIntensity > 60F) SoundFast.push(sm, heavy, vol3 * HEAVY_VOLUME * mv);
        if (clip != null && revertInBatch && !diceOn) { sm.stop(clip); clip = null; }
    }

    // ------------------------------------------------------------------------------------------
    //  the original, step by step
    // ------------------------------------------------------------------------------------------

    // ---- GlitchEffect(duration, intensity) of the original: a forced glitch ----
    private static int forcedSteps;
    private static float forcedIntensity;

    /** GlitchEffect(duration, intensity): for the given seconds every step is an Apply with that intensity, then intensity 0 and a Revert. */
    static void force(float seconds, float intensity) {
        forcedSteps = Math.max(0, Math.round(seconds / STEP));
        forcedIntensity = Math.max(0F, intensity);       // like the original: no upper limit (the teleport uses 500)
    }

    /** the glitch of a teleport of Slenderman in view: GlitchEffect(duration, 500) of the original (all layers of the static at the maximum, the fisheye X / Y of intensity 500). */
    static void forceTeleport(float seconds) {
        force(seconds, 500F);
    }

    private static void fixedUpdate() {
        if (forcedSteps > 0) {
            forcedSteps--;
            glitchIntensity = forcedIntensity;
            if (forcedSteps == 0) { glitchIntensity = 0F; revert(); } else apply();
            return;
        }
        glitchIntensity = inLoss;     // glitchDuration == 0 -> glitchIntensity = 100 - Sanity

        // scared (breathing): jumps up to I / 100, otherwise falls by 0.01 per step. (The original also checks !view.lost here;
        // in our death scene the breathing has to keep sounding, so that check is left out.)
        if (holdClip) {
            scared = 1F;                                   // the runs: the breathing never stops
        } else if (System.currentTimeMillis() < breathBoostUntilMs) {
            scared = 1F;                                   // a flash: the breathing is held at the maximum for about 1 s
        } else if (glitchIntensity / 100F > scared) {
            scared = glitchIntensity / 100F;
        } else {
            scared = Math.max(0F, scared - 0.01F);
        }

        if (RNG.nextFloat() < (glitchIntensity + 35F) / 100F && glitchIntensity > 0F) {
            apply();
        } else {
            revert();
        }
    }

    private static void apply() {
        diceOn = true;
        visuals();
        soundVolume();
    }

    private static boolean revertInBatch;

    private static void revert() {
        diceOn = false;
        revertSinceTick = true;
        revertInBatch = true;
        chroma = VIGNETTE_CACHE;
        grainMax = NOISE_CACHE;
        scratchMax = SCRATCH_CACHE;
        strengthY = FISHEYE_CACHE;
        strengthX = FISHEYE_CACHE;
        mixer(0F, 0F, 0F, 0F);
    }

    private static void visuals() {
        float I = glitchIntensity;
        chroma = range(VIGNETTE_CACHE, 1.5F * I + 50F);
        grainMax = range(NOISE_CACHE, 0.015F * I);
        scratchMax = range(SCRATCH_CACHE, 0.005F * I);
        boolean see = inSeen || inLost;
        if (RNG.nextFloat() > 0.85F && see) {
            strengthY = range(-0.01F * (100F - I), 0.005F * (100F - I));
        } else if (RNG.nextFloat() > 0.75F && see) {
            strengthX = range(-0.01F * (100F - I), 0.005F * (100F - I));
        }
        // (the very rare flash of the original, 0.1 %, is not part of this port: the flash of our version stays as it is)
    }

    private static void soundVolume() {
        float I = glitchIntensity;
        if (I > 60F) {
            san3 = (I - 60F) / 40F;
        } else if (I > 30F) {
            san2 = (I - 30F) / 70F;
            san3 = 0F;
        } else {
            san2 = 0F;
            san3 = 0F;
        }
        san1 = I / 100F;
        staticglitch = 0.5F;
        mixer(san1, san2, san3, staticglitch);
    }

    private static void mixer(float a, float b, float c, float g) {
        // san1 is not stored: in the old mode the static light keeps its own volume formula and only follows the dice (diceOn)
        vol2 = Mth.clamp(b, 0F, 1F);
        vol3 = Mth.clamp(c, 0F, 1F);
        volG = Mth.clamp(g, 0F, 1F);
        // every step of 0.02 s is added up: the sound engine only listens once per game tick (0.05 s), so it gets the AVERAGE of
        // the steps in between (2-3 steps) - a cut that lasted one step is a partly lowered volume, not nothing at all
        sumL += ORIGINAL_SAN1_BUG ? volG : Mth.clamp(a, 0F, 1F);
        sum2 += vol2; sum3 += vol3; sumN++;
    }

    private static float sumL, sum2, sum3;
    private static int sumN;
    private static float avgL, avg2, avg3;

    private static void drainAverages() {
        if (sumN > 0) {
            avgL = sumL / sumN; avg2 = sum2 / sumN; avg3 = sum3 / sumN;
        }
        sumL = 0F; sum2 = 0F; sum3 = 0F; sumN = 0;
    }

    // ------------------------------------------------------------------------------------------
    //  THE SWITCH: true = the sound layers as in the original, false = our previous setting (as it was before)
    //  In the game:  /camaudio original   and   /camaudio old
    // ------------------------------------------------------------------------------------------
    static boolean ORIGINAL_AUDIO = true;
    /** The original's Mixer has a bug: san1 = clamp01(staticglitch), so Static Light is a constant 0.5 on every Apply (0 on Revert) and does NOT grow with the loss. false = it grows with I/100 as the code was meant. */
    static final boolean ORIGINAL_SAN1_BUG = true;
    /** From which loss the Static Glitch group sounds. The original code says 0 (right away, volume 0.5), your ear says only at high loss. */
    static final float GLITCH_FROM_LOSS = 60F;
    /** out of view a playing Static Glitch file is replaced by another one after this many ms (drawn between the two values: no mush of sounds). */
    static final long CLIP_SWAP_MIN_MS = 2000L, CLIP_SWAP_MAX_MS = 4000L;
    private static long clipSwapAtMs;
    /** forced glitch (GlitchEffect) on a teleport of Slenderman; false = not used (as in our old version). */
    static final boolean TELEPORT_FORCES_GLITCH = true;
    /** true = the volume of the layers is set every 20 ms step (SoundFast); false = the average once per game tick. Switch in the game: /camaudio fast | tick */
    static boolean FAST_AUDIO = true;

    static void setFastAudio(boolean on) { FAST_AUDIO = on; SoundFast.forget(); }
    static boolean fastNow() { return ORIGINAL_AUDIO && FAST_AUDIO && SoundFast.working(); }

    static void setOriginalAudio(boolean on) {
        ORIGINAL_AUDIO = on;
        killSounds(Minecraft.getInstance().getSoundManager());   // fresh loops of the chosen mode start at the next tick
    }

    // ------------------------------------------------------------------------------------------
    //  sounds (once per game tick)
    // ------------------------------------------------------------------------------------------

    private static final float LIGHT_VOLUME = 1.0F;
    private static final float MEDIUM_VOLUME = 1.0F;
    private static final float HEAVY_VOLUME = 1.0F;
    /** loudness of the Static Glitch layer (from 65 %): 1.0 = volume 0.5 as in the original, 0 = off. */
    private static final float GLITCH_SCALE = 1.0F;

    private static GateLoop light, heavy, glitchLoop;
    private static SoundInstance glitchInst;
    private static long glitchStartMs;

    private static SoundEvent event(String name) {
        return net.minecraft.sounds.SoundEvent.createVariableRangeEvent(new ResourceLocation(NS, name));
    }

    /** a looping whole track whose volume follows the dice. Loops are muted, not paused, like the audio sources of the original. */
    private static final class GateLoop extends AbstractTickableSoundInstance {
        private final int kind;      // 1 light, 2 medium, 3 heavy

        GateLoop(int kind, String file) {
            super(event(file), SoundSource.MASTER, RandomSource.create());
            this.kind = kind;
            this.looping = true; this.delay = 0; this.volume = 0.0001F;
            this.relative = true; this.attenuation = SoundInstance.Attenuation.NONE;
        }

        @Override public boolean canStartSilent() { return true; }

        @Override public void tick() {
            float v;
            if (kind == 1) {
                if (glitchIntensity <= 0F) { this.stop(); return; }
                float level = Math.max(CameraEffects.sanity(), 0.05F);
                v = ORIGINAL_AUDIO ? LIGHT_VOLUME * (fastNow() ? volG : avgL) : (diceOn ? LIGHT_VOLUME * (0.55F + 0.45F * level) : 0F);
            } else if (kind == 2) {
                if (glitchIntensity <= 30F) { this.stop(); return; }
                v = (ORIGINAL_AUDIO ? (fastNow() ? vol2 : avg2) : vol2) * MEDIUM_VOLUME;
            } else if (kind == 3) {
                if (glitchIntensity <= 60F) { this.stop(); return; }
                v = (ORIGINAL_AUDIO ? (fastNow() ? vol3 : avg3) : vol3) * HEAVY_VOLUME;
            } else {
                // static glitch: from 65 %; its own chance (35 % at 65 %, 100 % from 70 %) AND the dice of the step
                if (glitchIntensity <= 65F) { this.stop(); return; }
                float pg = glitchIntensity >= 70F ? 1F : 0.35F + 0.65F * (glitchIntensity - 65F) / 5F;
                v = (diceOn && RNG.nextFloat() < pg) ? GLITCH_VOLUME * GLITCH_SCALE : 0F;
            }
            this.volume = Math.max(0.0001F, v * CameraEffects.MASTER_VOLUME);
        }
    }

    /** a new life: every loop of the glitch is stopped and forgotten (fresh ones start when the dice need them). */
    static void killSounds(SoundManager sm) {
        SoundFast.forget();
        if (light != null) sm.stop(light);
        if (heavy != null) sm.stop(heavy);
        if (glitchLoop != null) sm.stop(glitchLoop);
        if (mediumInst != null) sm.stop(mediumInst);
        if (glitchInst != null) sm.stop(glitchInst);
        if (medOrig != null) sm.stop(medOrig);
        if (clip != null) sm.stop(clip);
        if (pulseInst != null) sm.stop(pulseInst);
        pulseInst = null; pulseNextMs = 0L; bandStartMs = 0L;
        medOrig = null; clip = null; clipName = null;
        light = null; heavy = null; glitchLoop = null; mediumInst = null; glitchInst = null;
    }

    private static GateLoop medOrig;
    private static GlitchClip clip;        // THE staticglitch layer: one clip at a time out of all 12 files, from GLITCH_FROM_LOSS
    private static String clipName;
    private static final String[] CLIPS = {"static_glitch_orig", "static_glitch_2", "static_glitch_3"};
    /** the group of the pitched clips starts from this loss */
    static final float VARIANT_FROM_LOSS = 65F;

    /** one clip of the Static Glitch layers. Volume 0.5. The plain one plays once (the original restarts it), the group one loops while it is chosen. */
    private static final class GlitchClip extends AbstractTickableSoundInstance {
        GlitchClip(String file, boolean loop) {
            super(event(file), SoundSource.MASTER, RandomSource.create());
            this.looping = loop; this.delay = 0;
            this.volume = Math.max(0.0001F, GLITCH_VOLUME * GLITCH_SCALE * CameraEffects.MASTER_VOLUME);
            this.relative = true; this.attenuation = SoundInstance.Attenuation.NONE;
        }

        @Override public void tick() {
            if (glitchIntensity <= 0F) { this.stop(); return; }
            // every staticglitch file plays at the same volume at every loss (1.0 x master 0.9 = 0.9)
            this.volume = Math.max(0.0001F, GLITCH_VOLUME * GLITCH_SCALE * CameraEffects.MASTER_VOLUME);
        }
    }

    /** the loss (%) above which the staticglitch files played louder (not used any more: the volume is GLITCH_VOLUME at every loss). */
    static final float LOUD_FROM_LOSS = 60F;
    /** volume of every staticglitch file (before the master volume of the camera, 0.9): 1.0 at every loss, 0..100 %. */
    private static final float GLITCH_VOLUME = 1.0F;

    /** every file of the staticglitch family: plain, 2 and 3, each in three tones/speeds: x1 (the original), x1.5 and x2. 9 files. */
    private static final String[] TIERS = { "", "_x15", "_x2" };
    private static final String[] ALL_CLIPS;
    static {
        java.util.List<String> l = new java.util.ArrayList<>();
        for (String base : CLIPS) for (String t : TIERS) l.add(base + t);
        ALL_CLIPS = l.toArray(new String[0]);
    }
    /** false: from 60 % ANY file can be drawn, whatever the loss. true: the higher the loss, the faster the files that are allowed (x1 .. x2). */
    static final boolean PITCH_BY_LOSS = false;

    /** a plain random draw: the same file may well come twice in a row. */
    private static String drawVariant() {
        if (!PITCH_BY_LOSS) return ALL_CLIPS[RNG.nextInt(ALL_CLIPS.length)];
        int maxTier = Mth.clamp(1 + (int) ((glitchIntensity - 60F) / 20F), 1, TIERS.length);
        return CLIPS[RNG.nextInt(CLIPS.length)] + TIERS[RNG.nextInt(maxTier)];
    }

    /** the original's sound layers: san1 light, san2 medium, san3 heavy (all by the dice of each step) + the Static Glitch layers. */
    /** the finale runs: no Static Heavy at all (set by CameraEffects.setFinaleRun). */
    static boolean noHeavy;

    private static void tickSoundsOriginal(Minecraft mc) {
        SoundManager sm = mc.getSoundManager();
        if (noHeavy && heavy != null) { sm.stop(heavy); heavy = null; }
        drainAverages();
        boolean cut = revertSinceTick;
        revertSinceTick = false;

        if (glitchIntensity > 0F) {
            if (CameraEffects.needsStart(sm, light)) { light = new GateLoop(1, "static_light_full"); CameraEffects.startLoop(sm, light); }
            if (glitchIntensity > 30F && CameraEffects.needsStart(sm, medOrig)) { medOrig = new GateLoop(2, "static_medium_full"); CameraEffects.startLoop(sm, medOrig); }
            if (glitchIntensity > 60F && !noHeavy && CameraEffects.needsStart(sm, heavy)) { heavy = new GateLoop(3, "static_heavy_full"); CameraEffects.startLoop(sm, heavy); }
        }

        // staticglitch = ONE layer, the original formula, volume 0.5 for every file. A randomizer picks which file:
        //  Apply starts a drawn file from the beginning when nothing plays, every Revert cuts it - EXCEPT while he is in view:
        //  then the drawn file keeps playing (looped) until we look away; out of view the randomizer draws again
        //  (at every start, and with a small chance while a file plays).
        long nowMs = System.currentTimeMillis();
        if (glitchIntensity > 0F && glitchIntensity >= GLITCH_FROM_LOSS && GLITCH_SCALE > 0F) {
            stopPulse(sm);
            // ONE straight track only from VARIANT_FROM_LOSS and only while he is in view (or in the finale runs)
            boolean keep = (inSeen || holdClip) && glitchIntensity >= VARIANT_FROM_LOSS;
            // 60..65 % (in view or not, so also while the sanity comes back): a drawn file plays BAND_PLAY_MS, then is silent for BAND_PAUSE_MS, again and again
            boolean band = BAND_ENABLED && !keep && glitchIntensity < VARIANT_FROM_LOSS;
            if (rerollRequested) {
                rerollRequested = false;
                if (clip != null) { sm.stop(clip); clip = null; }
                clipName = null;
            }
            if (band) {
                if (bandStartMs == 0L) bandStartMs = nowMs;
                long phase = (nowMs - bandStartMs) % (BAND_PLAY_MS + BAND_PAUSE_MS);
                boolean playingB = clip != null && !CameraEffects.needsStart(sm, clip);
                if (phase < BAND_PLAY_MS) {
                    if (!playingB) {
                        clipName = drawVariant();                      // a new file every time; if 65 % comes while he is in view, this one goes on as the straight track
                        clip = new GlitchClip(clipName, false);
                        CameraEffects.startLoop(sm, clip);
                    }
                } else if (clip != null) {
                    sm.stop(clip); clip = null;                        // the pause (clipName is kept)
                }
                return;
            }
            bandStartMs = 0L;
            boolean playing = clip != null && !CameraEffects.needsStart(sm, clip);
            if (keep && playing && !clip.isLooping()) {                // the file of the 60..65 % rhythm becomes the straight track
                sm.stop(clip); clip = null; playing = false;
            }
            if (playing && !keep && (cut || clip.isLooping() || System.currentTimeMillis() >= clipSwapAtMs)) {
                sm.stop(clip); clip = null; playing = false; clipName = null;
            }
            if (!playing && (diceOn || keep)) {
                if (clipName == null || !keep) clipName = drawVariant();
                clip = new GlitchClip(clipName, keep);
                clipSwapAtMs = System.currentTimeMillis() + CLIP_SWAP_MIN_MS + (long) (RNG.nextFloat() * (CLIP_SWAP_MAX_MS - CLIP_SWAP_MIN_MS));
                CameraEffects.startLoop(sm, clip);
            }
        } else {
            if (clip != null) { sm.stop(clip); clip = null; clipName = null; }
            bandStartMs = 0L;
            // 0..60 % (while there are distortions): a piece of a random Static Glitch file of PULSE_MS every PULSE_EVERY_MS exactly
            if (PULSE_ENABLED && glitchIntensity > 0F && GLITCH_SCALE > 0F) {
                if (pulseNextMs == 0L) pulseNextMs = nowMs + PULSE_EVERY_MS;
                if (nowMs >= pulseNextMs) {
                    pulseNextMs += PULSE_EVERY_MS;
                    if (pulseNextMs <= nowMs) pulseNextMs = nowMs + PULSE_EVERY_MS;   // after a long pause: no burst of catch-up pieces
                    if (pulseInst != null) sm.stop(pulseInst);
                    pulseInst = new GlitchClip(ALL_CLIPS[RNG.nextInt(ALL_CLIPS.length)], false);
                    pulseEndMs = nowMs + PULSE_MS;
                    sm.play(pulseInst);
                }
            } else {
                stopPulse(sm);
                pulseNextMs = 0L;
            }
        }
    }

    // ---- Static Glitch below 60 % of lost sanity and the rhythm at 60..65 % (as heard in the original; every number can be changed here)
    static final boolean PULSE_ENABLED = true;
    static final long PULSE_EVERY_MS = 5000L;     // exactly every 5 s
    static final long PULSE_MS = 60L;             // a piece of 60 ms (cut every rendered frame, see cutPulse)
    static final boolean BAND_ENABLED = true;
    static final long BAND_PLAY_MS = 1000L;       // 60..65 %, in view or not: 1 s of the file ...
    static final long BAND_PAUSE_MS = 3000L;      // ... then 3 s of silence
    private static long pulseNextMs, pulseEndMs, bandStartMs;
    private static GlitchClip pulseInst;

    private static void stopPulse(SoundManager sm) {
        if (pulseInst != null) { sm.stop(pulseInst); pulseInst = null; }
    }

    /** every rendered frame: the 60 ms piece is cut as soon as its time is over. */
    static void cutPulse(Minecraft mc) {
        if (pulseInst != null && System.currentTimeMillis() >= pulseEndMs) {
            mc.getSoundManager().stop(pulseInst);
            pulseInst = null;
        }
    }

    static void tickSounds(Minecraft mc) {
        if (ORIGINAL_AUDIO) { tickSoundsOriginal(mc); return; }
        SoundManager sm = mc.getSoundManager();

        if (glitchIntensity > 0F) {
            if (CameraEffects.needsStart(sm, light)) {
                light = new GateLoop(1, "static_light_full");
                CameraEffects.startLoop(sm, light);
            }
            if (glitchIntensity > 60F && !noHeavy && CameraEffects.needsStart(sm, heavy)) {
                heavy = new GateLoop(3, "static_heavy_full");       // slot san3: from 60 %
                CameraEffects.startLoop(sm, heavy);
            }
        }

        if (glitchIntensity > 65F && GLITCH_SCALE > 0F && CameraEffects.needsStart(sm, glitchLoop)) {
            glitchLoop = new GateLoop(4, "static_glitch_orig");
            CameraEffects.startLoop(sm, glitchLoop);
        }

        // Static Medium, one track: below 30 % cut by every Revert and started again from the beginning; from 30 % it just goes on
        if (glitchIntensity <= 0F) {
            if (mediumInst != null) { sm.stop(mediumInst); mediumInst = null; }
            revertSinceTick = false;
            return;
        }
        boolean straight = glitchIntensity > 30F;
        if (revertSinceTick) {
            revertSinceTick = false;
            if (!straight && mediumInst != null) {
                sm.stop(mediumInst);
                mediumInst = null;
            }
        }
        boolean want = straight || (diceOn && volG > 0F);
        if (want && CameraEffects.needsStart(sm, mediumInst)) {
            mediumInst = new MediumTrack();
            CameraEffects.startLoop(sm, mediumInst);
        }
    }

    private static MediumTrack mediumInst;

    /** the one Static Medium track: volume 0.5, rising from 30 % to 1.0 at 100 %. It is stopped from outside (every Revert below 30 %). */
    private static final class MediumTrack extends AbstractTickableSoundInstance {
        MediumTrack() {
            super(event("static_medium_full"), SoundSource.MASTER, RandomSource.create());
            this.looping = true; this.delay = 0; this.volume = 0.5F * CameraEffects.MASTER_VOLUME;
            this.relative = true; this.attenuation = SoundInstance.Attenuation.NONE;
        }

        @Override public void tick() {
            if (glitchIntensity <= 0F) { this.stop(); return; }
            float v = glitchIntensity > 30F ? Math.max(0.5F, Mth.clamp((glitchIntensity - 30F) / 70F, 0F, 1F)) : 0.5F;
            this.volume = Math.max(0.0001F, v * CameraEffects.MASTER_VOLUME);
        }
    }
}
