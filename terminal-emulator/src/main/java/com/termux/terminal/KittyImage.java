package com.termux.terminal;

import java.util.ArrayList;
import java.util.List;

/**
 * Stores a single image's pixel data for the Kitty graphics protocol.
 * Lives in terminal-emulator (Android-free): stores raw bytes, not Bitmaps.
 *
 * Supports animation via a list of frames. Frame 0 is the base image data.
 * Additional frames reference a base frame and may carry their own pixel data
 * for composition.
 */
public final class KittyImage {

    /** Format constants matching the Kitty protocol 'f=' parameter. */
    public static final int FORMAT_RGB = 24;
    public static final int FORMAT_RGBA = 32;
    public static final int FORMAT_PNG = 100;

    public final int id;
    /** Image number (I=), a non-unique client-side reference. */
    public int imageNumber;
    /** Volatile: written by emulator thread (handleFrame), read by UI thread (renderer). */
    public volatile int width;
    public volatile int height;
    public final int format;

    /** Raw pixel data (RGB/RGBA) or PNG bytes (FORMAT_PNG) for the base frame.
     *  Volatile: written by emulator thread (handleFrame), read by UI thread (renderer). */
    public volatile byte[] data;

    /** Animation frames beyond the base frame. */
    public final List<AnimationFrame> frames = new ArrayList<>();

    /** Current animation frame index for playback (0 = base).
     *  Volatile: written by tickAnimations (UI thread), read by renderer (UI thread)
     *  and handleAnimate (emulator thread). */
    public volatile int currentFrame = 0;

    /** Whether animation is running.
     *  Volatile: written by emulator thread, read by UI thread (tickAnimations). */
    public volatile boolean animating = false;

    /** Number of loops remaining (-1 = infinite). */
    public int loopsRemaining = -1;

    /** Timestamp (ms) when the current frame was last advanced. Used for gap timing. */
    public long lastAdvanceMs = 0;

    public KittyImage(int id, int width, int height, int format, byte[] data) {
        this.id = id;
        this.width = width;
        this.height = height;
        this.format = format;
        this.data = data;
    }

    /** Returns the byte size of the pixel data. */
    public int getDataSize() {
        int size = data != null ? data.length : 0;
        for (AnimationFrame f : frames) {
            if (f.data != null) size += f.data.length;
        }
        return size;
    }

    /** A single animation frame. */
    public static final class AnimationFrame {
        /** Frame number (1-indexed; 0 is the base image). */
        public final int frameNumber;
        /** Pixel data for this frame (may be null if editing base frame). */
        public byte[] data;
        /** Width/height of this frame's data (may differ from base if compositing a region). */
        public int width, height;
        /** Offset within the base image where this frame is composited. */
        public int xOffset, yOffset;
        /** Composition mode: 1=overwrite, 0=alpha blend over previous frame. */
        public int compositionMode;
        /** Background disposal: 0=none, 1=fill with background color, 2=restore previous frame. */
        public int backgroundDisposal;
        /** Gap in milliseconds before showing next frame (0 = use previous frame's gap). */
        public int gapMs;

        public AnimationFrame(int frameNumber) {
            this.frameNumber = frameNumber;
        }
    }
}
