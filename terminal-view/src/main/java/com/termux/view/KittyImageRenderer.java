package com.termux.view;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.util.LruCache;

import com.termux.terminal.KittyGraphicsProtocol;
import com.termux.terminal.KittyImage;
import com.termux.terminal.KittyImagePlacement;
import com.termux.terminal.TextStyle;
import com.termux.terminal.TerminalEmulator;

import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Renders Kitty graphics protocol images onto the terminal Canvas.
 *
 * Supports:
 * - Overlay placements (normal): rendered as bitmap overlays before/after text by z-index
 * - Virtual placements (U=1): rendered inline by detecting U+10EEEE placeholder characters
 *   in the cell grid, with image ID encoded in the foreground color and row in diacritics
 * - Animation frame composition: frames are composited onto the base image using
 *   compositionMode (alpha blend / overwrite) and backgroundDisposal settings
 * - Source rectangle cropping
 */
public final class KittyImageRenderer {

    /** The Unicode placeholder character used for virtual placements. */
    public static final int PLACEHOLDER_CHAR = 0x10EEEE;

    /** First diacritic used for row encoding: U+0305 = row 0. */
    private static final int ROW_DIACRITIC_START = 0x0305;

    // Note: Kitty spec encodes placement ID in the underline color (SGR 58).
    // TextStyle does not store underline color separately, so we match by image ID only
    // (uses first matching virtual placement for a given image).

    private static final int MAX_CACHE_SIZE = 32 * 1024 * 1024;

    private final LruCache<Long, Bitmap> mBitmapCache;
    private final Paint mPaint = new Paint(Paint.FILTER_BITMAP_FLAG);

    // Pre-allocated paints for animation composition to avoid allocation in tight loops
    private final Paint mClearPaint = new Paint();
    private final Paint mSrcPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint mBlendPaint = new Paint(Paint.FILTER_BITMAP_FLAG);

    // Reusable Rect objects for rendering to reduce GC pressure
    private final Rect mTmpSrcRect = new Rect();
    private final Rect mTmpDstRect = new Rect();

    /**
     * Cached intermediate animation state per image ID, to avoid recompositing from frame 0
     * on every frame advance. Stores the composed bitmap up to a given frame index.
     */
    private final LruCache<Integer, ComposedState> mComposedStateCache;

    private static final class ComposedState {
        final Bitmap composed;
        final int frameIndex; // the last frame composited onto this bitmap
        ComposedState(Bitmap composed, int frameIndex) {
            this.composed = composed;
            this.frameIndex = frameIndex;
        }
    }

    public KittyImageRenderer() {
        mBitmapCache = new LruCache<Long, Bitmap>(MAX_CACHE_SIZE) {
            @Override
            protected int sizeOf(Long key, Bitmap value) {
                return value.getByteCount();
            }

            @Override
            protected void entryRemoved(boolean evicted, Long key, Bitmap oldValue, Bitmap newValue) {
                if (oldValue != newValue && oldValue != null && !oldValue.isRecycled()) {
                    oldValue.recycle();
                }
            }
        };
        mComposedStateCache = new LruCache<Integer, ComposedState>(MAX_CACHE_SIZE / 2) {
            @Override
            protected int sizeOf(Integer key, ComposedState value) {
                return value.composed.getByteCount();
            }

            @Override
            protected void entryRemoved(boolean evicted, Integer key, ComposedState oldValue, ComposedState newValue) {
                if (oldValue != newValue && oldValue != null
                        && oldValue.composed != null && !oldValue.composed.isRecycled()) {
                    oldValue.composed.recycle();
                }
            }
        };

        mClearPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));
        mSrcPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC));
        // mBlendPaint uses default (SRC_OVER) mode — no xfermode needed
    }

    // ---- Overlay placement rendering (normal placements) ----

    /**
     * Fetch the placement snapshot once per frame. Also drains deleted image IDs
     * and evicts stale bitmaps. Returns the snapshot for reuse across behind-text,
     * virtual placement, and above-text rendering passes.
     */
    public List<KittyImagePlacement> beginFrame(TerminalEmulator emulator) {
        KittyGraphicsProtocol graphics = emulator.getKittyGraphics();
        if (graphics == null) return Collections.emptyList();
        Set<Integer> deleted = graphics.drainDeletedImageIds();
        for (int id : deleted) {
            invalidateImage(id);
        }
        return graphics.getPlacements();
    }

    public void renderBehindText(TerminalEmulator emulator, Canvas canvas,
                                  List<KittyImagePlacement> placements,
                                  int topRow, int endRow,
                                  float fontWidth, int fontLineSpacing, int fontLineSpacingAndAscent) {
        renderOverlayPlacements(emulator, canvas, placements, topRow, endRow, fontWidth, fontLineSpacing, fontLineSpacingAndAscent, true);
    }

    public void renderAboveText(TerminalEmulator emulator, Canvas canvas,
                                 List<KittyImagePlacement> placements,
                                 int topRow, int endRow,
                                 float fontWidth, int fontLineSpacing, int fontLineSpacingAndAscent) {
        renderOverlayPlacements(emulator, canvas, placements, topRow, endRow, fontWidth, fontLineSpacing, fontLineSpacingAndAscent, false);
    }

    private void renderOverlayPlacements(TerminalEmulator emulator, Canvas canvas,
                                          List<KittyImagePlacement> placements,
                                          int topRow, int endRow,
                                          float fontWidth, int fontLineSpacing, int fontLineSpacingAndAscent,
                                          boolean behindText) {
        KittyGraphicsProtocol graphics = emulator.getKittyGraphics();
        if (graphics == null || placements.isEmpty()) return;

        for (int idx = 0; idx < placements.size(); idx++) {
            KittyImagePlacement placement = placements.get(idx);

            if (placement.virtualPlacement) continue;
            if (behindText && placement.zIndex >= 0) continue;
            if (!behindText && placement.zIndex < 0) continue;
            if (placement.row + placement.displayRows <= topRow || placement.row >= endRow) continue;

            KittyImage image = graphics.getImage(placement.imageId);
            if (image == null) continue;

            Bitmap bitmap = getOrCreateBitmap(image, placement.placementId);
            if (bitmap == null) continue;

            computeSrcRect(placement, bitmap, mTmpSrcRect);
            float left = placement.col * fontWidth + placement.xPixelOffset;
            float top = (placement.row - topRow + 1) * fontLineSpacing + fontLineSpacingAndAscent - fontLineSpacing + placement.yPixelOffset;
            float right = left + placement.displayCols * fontWidth;
            float bottom = top + placement.displayRows * fontLineSpacing;

            mTmpDstRect.set(Math.round(left), Math.round(top), Math.round(right), Math.round(bottom));
            canvas.drawBitmap(bitmap, mTmpSrcRect, mTmpDstRect, mPaint);
        }
    }

    // ---- Virtual placement rendering (U=1, inline in cell grid) ----

    /**
     * Check if a code point is the Kitty virtual placement placeholder.
     * Called from TerminalRenderer during the per-cell loop.
     */
    public static boolean isPlaceholderChar(int codePoint) {
        return codePoint == PLACEHOLDER_CHAR;
    }

    /**
     * Render a single virtual placement cell.
     *
     * @param emulator   the terminal emulator
     * @param canvas     the drawing canvas
     * @param placements pre-fetched placement snapshot (avoids per-cell getPlacements() copy)
     * @param style      the 64-bit TextStyle of the cell (foreground color = image ID)
     * @param chars      the cell's char array (may contain combining diacritics for row)
     * @param charIndex  start index of the placeholder in chars
     * @param charsUsed  total chars used in the line
     * @param cellX      pixel X position of this cell
     * @param cellY      pixel Y baseline position of this cell
     * @param fontWidth  width of one cell in pixels
     * @param fontHeight height of one cell (line spacing) in pixels
     * @param column     the column index of this cell
     */
    public void renderVirtualPlacementCell(TerminalEmulator emulator, Canvas canvas,
                                            List<KittyImagePlacement> placements, long style,
                                            char[] chars, int charIndex, int charsUsed,
                                            float cellX, float cellY,
                                            float fontWidth, int fontHeight,
                                            int column) {
        KittyGraphicsProtocol graphics = emulator.getKittyGraphics();
        if (graphics == null) return;

        // Image ID is encoded in the foreground color
        int foreColor = TextStyle.decodeForeColor(style);
        int imageId;
        if ((foreColor & 0xff000000) == 0xff000000) {
            // 24-bit truecolor: all 24 bits are the image ID
            imageId = foreColor & 0x00ffffff;
        } else {
            // Indexed color: the index IS the image ID (for IDs 0-255)
            imageId = foreColor;
        }

        if (imageId <= 0) return;

        KittyImage image = graphics.getImage(imageId);
        if (image == null) return;

        // Row within image is encoded as combining diacritics starting at U+0305
        int imageRow = 0;
        int idx = charIndex + 2; // skip past the two surrogate chars of U+10EEEE
        while (idx < charsUsed) {
            char c = chars[idx];
            if (Character.isHighSurrogate(c)) break; // next base char
            int cp = c;
            if (cp >= ROW_DIACRITIC_START && cp < ROW_DIACRITIC_START + 256) {
                imageRow = cp - ROW_DIACRITIC_START;
            }
            idx++;
        }

        // Column within image: find the matching virtual placement and compute offset.
        // The Kitty spec uses underline color (SGR 58) for placement ID disambiguation,
        // but TextStyle doesn't store it separately, so we use the first matching placement.
        int imageCol = 0;
        for (int pi = 0; pi < placements.size(); pi++) {
            KittyImagePlacement p = placements.get(pi);
            if (p.imageId == imageId && p.virtualPlacement) {
                imageCol = column - p.col;
                if (imageCol < 0) imageCol = 0;
                break;
            }
        }

        Bitmap bitmap = getOrCreateBitmap(image, 0);
        if (bitmap == null) return;

        // Calculate which region of the bitmap this cell corresponds to
        int cellWidthPx = Math.round(fontWidth);
        int cellHeightPx = fontHeight;

        int srcLeft = imageCol * cellWidthPx;
        int srcTop = imageRow * cellHeightPx;
        int srcRight = Math.min(srcLeft + cellWidthPx, bitmap.getWidth());
        int srcBottom = Math.min(srcTop + cellHeightPx, bitmap.getHeight());

        if (srcLeft >= bitmap.getWidth() || srcTop >= bitmap.getHeight()) return;

        mTmpSrcRect.set(srcLeft, srcTop, srcRight, srcBottom);
        mTmpDstRect.set(Math.round(cellX), Math.round(cellY - fontHeight), Math.round(cellX + fontWidth), Math.round(cellY));

        canvas.drawBitmap(bitmap, mTmpSrcRect, mTmpDstRect, mPaint);
    }

    // ---- Bitmap decoding and caching ----

    private Bitmap getOrCreateBitmap(KittyImage image, int placementId) {
        long cacheKey = ((long) image.id << 32) | ((placementId & 0xFFFF) << 16) | (image.currentFrame & 0xFFFF);
        Bitmap cached = mBitmapCache.get(cacheKey);
        if (cached != null && !cached.isRecycled()) {
            return cached;
        }

        Bitmap bitmap;
        if (image.currentFrame > 0 && !image.frames.isEmpty()) {
            bitmap = composeAnimationFrame(image);
        } else {
            bitmap = decodeRawBitmap(image.data, image.width, image.height, image.format);
        }

        if (bitmap != null) {
            mBitmapCache.put(cacheKey, bitmap);
        }
        return bitmap;
    }

    /**
     * Compose an animation frame by applying frames up to currentFrame using compositionMode
     * and backgroundDisposal settings. Uses incremental caching: if we previously composed
     * up to frame N and now need frame N+1, we start from the cached state instead of frame 0.
     */
    private Bitmap composeAnimationFrame(KittyImage image) {
        int targetFrame = Math.min(image.currentFrame, image.frames.size());

        // Try to reuse a previously composed state for this image
        int startFrame = 0;
        Bitmap composed = null;
        ComposedState cached = mComposedStateCache.get(image.id);
        if (cached != null && !cached.composed.isRecycled() && cached.frameIndex < targetFrame) {
            // We can continue from the cached state if no intervening frame uses disposal mode 2
            // (restore previous), since that requires state we didn't cache.
            boolean canResume = true;
            for (int i = cached.frameIndex; i < targetFrame; i++) {
                if (image.frames.get(i).backgroundDisposal == 2) {
                    canResume = false;
                    break;
                }
            }
            if (canResume) {
                composed = cached.composed.copy(Bitmap.Config.ARGB_8888, true);
                startFrame = cached.frameIndex;
            }
        }

        // Fall back to decoding the base frame if no usable cache
        if (composed == null) {
            Bitmap base = decodeRawBitmap(image.data, image.width, image.height, image.format);
            if (base == null) return null;
            composed = base.copy(Bitmap.Config.ARGB_8888, true);
            base.recycle();
            if (composed == null) return null;
            startFrame = 0;
        }

        Canvas compositeCanvas = new Canvas(composed);
        Bitmap previousFrame = null;

        for (int i = startFrame; i < targetFrame; i++) {
            KittyImage.AnimationFrame frame = image.frames.get(i);

            // Background disposal: prepare the canvas before drawing this frame
            switch (frame.backgroundDisposal) {
                case 1: // Fill frame region with background (transparent)
                    if (frame.width > 0 && frame.height > 0) {
                        compositeCanvas.drawRect(
                            frame.xOffset, frame.yOffset,
                            frame.xOffset + frame.width, frame.yOffset + frame.height,
                            mClearPaint);
                    }
                    break;
                case 2: // Restore to state before previous frame
                    if (previousFrame != null && !previousFrame.isRecycled()) {
                        compositeCanvas.drawBitmap(previousFrame, 0, 0, mSrcPaint);
                    }
                    break;
                default: // 0 = none, leave as is
                    break;
            }

            // Save state before compositing this frame (for disposal mode 2 of NEXT frame)
            if (i + 1 < targetFrame && i + 1 < image.frames.size()
                    && image.frames.get(i + 1).backgroundDisposal == 2) {
                if (previousFrame != null && !previousFrame.isRecycled()) previousFrame.recycle();
                previousFrame = composed.copy(Bitmap.Config.ARGB_8888, false);
            }

            // Decode frame pixel data
            if (frame.data != null && frame.data.length > 0) {
                int fw = frame.width > 0 ? frame.width : image.width;
                int fh = frame.height > 0 ? frame.height : image.height;
                Bitmap frameBitmap = decodeRawBitmap(frame.data, fw, fh, image.format);
                if (frameBitmap != null) {
                    Paint p = frame.compositionMode == 1 ? mSrcPaint : mBlendPaint;
                    compositeCanvas.drawBitmap(frameBitmap, frame.xOffset, frame.yOffset, p);
                    frameBitmap.recycle();
                }
            }
        }

        if (previousFrame != null && !previousFrame.isRecycled()) previousFrame.recycle();

        // Cache the composed state for incremental composition on the next frame advance
        Bitmap stateCopy = composed.copy(Bitmap.Config.ARGB_8888, false);
        if (stateCopy != null) {
            mComposedStateCache.put(image.id, new ComposedState(stateCopy, targetFrame));
        }

        return composed;
    }

    /** Decode raw pixel data (RGB/RGBA/PNG) into a Bitmap. */
    private static Bitmap decodeRawBitmap(byte[] data, int width, int height, int format) {
        if (data == null || data.length == 0) return null;

        try {
            switch (format) {
                case KittyImage.FORMAT_PNG:
                    return BitmapFactory.decodeByteArray(data, 0, data.length);

                case KittyImage.FORMAT_RGBA: {
                    if (width <= 0 || height <= 0) return null;
                    if (data.length < (long) width * height * 4) return null;
                    Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                    bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(data));
                    return bitmap;
                }

                case KittyImage.FORMAT_RGB: {
                    if (width <= 0 || height <= 0) return null;
                    long pixelCount = (long) width * height;
                    if (data.length < pixelCount * 3) return null;
                    if (pixelCount > Integer.MAX_VALUE) return null;
                    int[] pixels = new int[(int) pixelCount];
                    for (int i = 0; i < pixelCount; i++) {
                        int off = i * 3;
                        pixels[i] = 0xFF000000 | ((data[off] & 0xFF) << 16) | ((data[off + 1] & 0xFF) << 8) | (data[off + 2] & 0xFF);
                    }
                    return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888);
                }

                default:
                    return null;
            }
        } catch (Exception e) {
            return null;
        }
    }

    // ---- Helpers ----

    private static void computeSrcRect(KittyImagePlacement placement, Bitmap bitmap, Rect out) {
        if (placement.srcWidth > 0 && placement.srcHeight > 0) {
            int sx = Math.max(0, Math.min(placement.srcX, bitmap.getWidth()));
            int sy = Math.max(0, Math.min(placement.srcY, bitmap.getHeight()));
            int sw = Math.min(placement.srcWidth, bitmap.getWidth() - sx);
            int sh = Math.min(placement.srcHeight, bitmap.getHeight() - sy);
            out.set(sx, sy, sx + sw, sy + sh);
        } else {
            out.set(0, 0, bitmap.getWidth(), bitmap.getHeight());
        }
    }

    public void invalidateImage(int imageId) {
        for (Long key : mBitmapCache.snapshot().keySet()) {
            if ((key >> 32) == imageId) {
                mBitmapCache.remove(key);
            }
        }
        mComposedStateCache.remove(imageId);
    }

    public void clear() {
        mBitmapCache.evictAll();
        mComposedStateCache.evictAll();
    }
}
