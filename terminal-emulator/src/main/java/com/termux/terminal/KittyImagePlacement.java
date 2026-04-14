package com.termux.terminal;

/**
 * Tracks where an image is placed on the terminal screen for the Kitty graphics protocol.
 * Row/col are screen-relative coordinates at placement time, adjusted on scroll.
 */
public final class KittyImagePlacement {

    public final int imageId;
    public final int placementId;

    /** Screen-relative row at placement time. Decremented when terminal scrolls. */
    public int row;
    /** Column at placement time. */
    public final int col;

    /** Number of cell columns the image occupies. */
    public final int displayCols;
    /** Number of cell rows the image occupies. */
    public final int displayRows;

    /** Pixel offset within the top-left cell. */
    public final int xPixelOffset;
    public final int yPixelOffset;

    /** Z-index for layering (higher = on top, negative = behind text). */
    public final int zIndex;

    /** Source rectangle within the image (for cropping). 0 means use full extent. */
    public final int srcX, srcY, srcWidth, srcHeight;

    /** Whether this is a virtual/Unicode placeholder placement (U=1). */
    public final boolean virtualPlacement;

    public KittyImagePlacement(int imageId, int placementId, int row, int col,
                               int displayCols, int displayRows,
                               int xPixelOffset, int yPixelOffset, int zIndex,
                               int srcX, int srcY, int srcWidth, int srcHeight,
                               boolean virtualPlacement) {
        this.imageId = imageId;
        this.placementId = placementId;
        this.row = row;
        this.col = col;
        this.displayCols = displayCols;
        this.displayRows = displayRows;
        this.xPixelOffset = xPixelOffset;
        this.yPixelOffset = yPixelOffset;
        this.zIndex = zIndex;
        this.srcX = srcX;
        this.srcY = srcY;
        this.srcWidth = srcWidth;
        this.srcHeight = srcHeight;
        this.virtualPlacement = virtualPlacement;
    }
}
