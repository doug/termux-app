package com.termux.terminal;

import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.Inflater;

/**
 * Implements the Kitty graphics protocol.
 * See https://sw.kovidgoyal.net/kitty/graphics-protocol/
 */
public final class KittyGraphicsProtocol {

    private static final int MAX_IMAGES = 320;
    private static final long MAX_TOTAL_BYTES = 64L * 1024 * 1024;
    private static final int MAX_FILE_SIZE = 20 * 1024 * 1024;

    private static final Comparator<KittyImagePlacement> Z_INDEX_COMPARATOR =
        new Comparator<KittyImagePlacement>() {
            @Override public int compare(KittyImagePlacement a, KittyImagePlacement b) {
                return Integer.compare(a.zIndex, b.zIndex);
            }
        };

    /**
     * Allowed file read prefixes (security). Covers the standard Termux layout.
     * Settable via {@link #setAllowedFilePrefixes} if the app uses a non-standard package ID.
     */
    private String[] mAllowedFilePrefixes = {
        "/tmp/", "/data/data/com.termux/files/usr/tmp/", "/data/data/com.termux/cache/"
    };

    private final LinkedHashMap<Integer, KittyImage> mImages = new LinkedHashMap<>();
    private final Map<Integer, Integer> mImageNumberToId = new LinkedHashMap<>();
    private final List<KittyImagePlacement> mPlacements = new ArrayList<>();
    private final Map<Integer, PendingTransmission> mPendingChunks = new LinkedHashMap<>();
    private long mTotalImageBytes = 0;
    private int mNextImageId = 1;
    private int mNextPlacementId = 1;

    /** Image IDs deleted since last renderer sync. Renderer should evict these from cache. */
    private final Set<Integer> mDeletedImageIds = new HashSet<>();

    /** Saved placement state for alternate screen buffer switch. */
    private List<KittyImagePlacement> mSavedPlacements;

    /** Override the default allowed file prefixes (e.g. for non-standard package IDs). */
    public void setAllowedFilePrefixes(String... prefixes) {
        mAllowedFilePrefixes = prefixes;
    }

    /**
     * Parsed command from an APC Kitty graphics payload.
     * Fields map directly to single-char keys; meaning varies by action.
     * No duplicate fields - each key is parsed once, consumers interpret per-action.
     */
    static final class GraphicsCommand {
        char action = 't';       // a=
        int imageId = 0;         // i=
        int imageNumber = 0;     // I=
        int format = 32;         // f=
        boolean formatExplicit;  // true if f= was explicitly set
        char transmission = 'd'; // t=
        int width = 0;           // s=
        int height = 0;          // v=
        int moreChunks = 0;      // m=
        int displayCols = 0;     // c=
        int displayRows = 0;     // r=
        int xOffset = 0;         // X=
        int yOffset = 0;         // Y=
        int zIndex = 0;          // z=
        int quietMode = 0;       // q=
        int placementId = 0;     // p=
        int cursorMovement = 0;  // C=
        char deleteTarget = 'a'; // d=
        char compression = 0;    // o=
        int srcX = 0;            // x=
        int srcY = 0;            // y=
        int srcWidth = 0;        // w=
        int srcHeight = 0;       // h=
        int virtualPlacement = 0;// U=
        int fileOffset = 0;      // O=
        int fileSize = 0;        // S=
        byte[] data;
    }

    private static final class PendingTransmission {
        final GraphicsCommand cmd;
        final ByteArrayOutputStream data = new ByteArrayOutputStream();
        PendingTransmission(GraphicsCommand cmd) { this.cmd = cmd; }
    }

    public synchronized void processCommand(String payload, TerminalEmulator emulator) {
        GraphicsCommand cmd = parseCommand(payload);
        if (cmd == null) return;

        switch (cmd.action) {
            case 'q': handleQuery(cmd, emulator); break;
            case 't': handleTransmit(cmd, emulator, false); break;
            case 'T': handleTransmit(cmd, emulator, true); break;
            case 'p': handlePlace(cmd, emulator); break;
            case 'd': handleDelete(cmd, emulator); break;
            case 'f': handleFrame(cmd, emulator); break;
            case 'a': handleAnimate(cmd, emulator); break;
            default:
                sendResponse(cmd, "EINVAL:unsupported action", emulator);
                break;
        }
    }

    static GraphicsCommand parseCommand(String payload) {
        if (payload == null || payload.isEmpty()) return null;

        GraphicsCommand cmd = new GraphicsCommand();
        String keyValuePart;
        String dataPart = null;

        int semicolonIdx = payload.indexOf(';');
        if (semicolonIdx >= 0) {
            keyValuePart = payload.substring(0, semicolonIdx);
            dataPart = payload.substring(semicolonIdx + 1);
        } else {
            keyValuePart = payload;
        }

        if (!keyValuePart.isEmpty()) {
            for (String pair : keyValuePart.split(",")) {
                int eqIdx = pair.indexOf('=');
                if (eqIdx != 1 || eqIdx >= pair.length() - 1) continue;
                char key = pair.charAt(0);
                String valueStr = pair.substring(2);

                try {
                    switch (key) {
                        case 'a': cmd.action = valueStr.charAt(0); break;
                        case 'i': cmd.imageId = parseUnsignedInt(valueStr); break;
                        case 'I': cmd.imageNumber = parseUnsignedInt(valueStr); break;
                        case 'f': cmd.format = parseUnsignedInt(valueStr); cmd.formatExplicit = true; break;
                        case 't': cmd.transmission = valueStr.charAt(0); break;
                        case 's': cmd.width = parseUnsignedInt(valueStr); break;
                        case 'v': cmd.height = parseUnsignedInt(valueStr); break;
                        case 'm': cmd.moreChunks = parseUnsignedInt(valueStr); break;
                        case 'c': cmd.displayCols = parseUnsignedInt(valueStr); break;
                        case 'r': cmd.displayRows = parseUnsignedInt(valueStr); break;
                        case 'X': cmd.xOffset = parseUnsignedInt(valueStr); break;
                        case 'Y': cmd.yOffset = parseUnsignedInt(valueStr); break;
                        case 'z': cmd.zIndex = Integer.parseInt(valueStr); break;
                        case 'q': cmd.quietMode = parseUnsignedInt(valueStr); break;
                        case 'p': cmd.placementId = parseUnsignedInt(valueStr); break;
                        case 'C': cmd.cursorMovement = parseUnsignedInt(valueStr); break;
                        case 'd': cmd.deleteTarget = valueStr.charAt(0); break;
                        case 'o': cmd.compression = valueStr.charAt(0); break;
                        case 'x': cmd.srcX = parseUnsignedInt(valueStr); break;
                        case 'y': cmd.srcY = parseUnsignedInt(valueStr); break;
                        case 'w': cmd.srcWidth = parseUnsignedInt(valueStr); break;
                        case 'h': cmd.srcHeight = parseUnsignedInt(valueStr); break;
                        case 'U': cmd.virtualPlacement = parseUnsignedInt(valueStr); break;
                        case 'O': cmd.fileOffset = parseUnsignedInt(valueStr); break;
                        case 'S': cmd.fileSize = parseUnsignedInt(valueStr); break;
                    }
                } catch (NumberFormatException | IndexOutOfBoundsException ignored) {
                }
            }
        }

        if (dataPart != null && !dataPart.isEmpty()) {
            try {
                cmd.data = Base64.decode(dataPart, Base64.DEFAULT);
            } catch (IllegalArgumentException e) {
                cmd.data = null;
            }
        }

        return cmd;
    }

    private static int parseUnsignedInt(String s) {
        return Math.max(0, Integer.parseInt(s));
    }

    // ---- Query ----

    private void handleQuery(GraphicsCommand cmd, TerminalEmulator emulator) {
        sendResponse(cmd, "OK", emulator);
    }

    // ---- Transmit ----

    private void handleTransmit(GraphicsCommand cmd, TerminalEmulator emulator, boolean alsoDisplay) {
        if (cmd.imageId == 0) {
            // If image number is specified and maps to an existing image, replace it
            if (cmd.imageNumber > 0) {
                Integer existingId = mImageNumberToId.get(cmd.imageNumber);
                if (existingId != null) {
                    cmd.imageId = existingId;
                }
            }
            if (cmd.imageId == 0) {
                cmd.imageId = mNextImageId++;
                while (mImages.containsKey(cmd.imageId)) cmd.imageId = mNextImageId++;
            }
        }

        if (cmd.moreChunks == 1) {
            PendingTransmission pending = mPendingChunks.get(cmd.imageId);
            if (pending == null) {
                pending = new PendingTransmission(cmd);
                mPendingChunks.put(cmd.imageId, pending);
            }
            if (cmd.data != null) {
                if (pending.data.size() + cmd.data.length > MAX_TOTAL_BYTES) {
                    mPendingChunks.remove(cmd.imageId);
                    sendResponse(cmd, "EFBIG:chunked data too large", emulator);
                    return;
                }
                pending.data.write(cmd.data, 0, cmd.data.length);
            }
            if (cmd.quietMode == 0) {
                sendResponse(cmd, "OK", emulator);
            }
            return;
        }

        byte[] imageData;
        int width = cmd.width;
        int height = cmd.height;
        int format = cmd.format;
        boolean formatExplicit = cmd.formatExplicit;

        PendingTransmission pending = mPendingChunks.remove(cmd.imageId);
        if (pending != null) {
            if (cmd.data != null) {
                pending.data.write(cmd.data, 0, cmd.data.length);
            }
            imageData = pending.data.toByteArray();
            if (width == 0) width = pending.cmd.width;
            if (height == 0) height = pending.cmd.height;
            if (!formatExplicit && pending.cmd.formatExplicit) {
                format = pending.cmd.format;
            }
            if (cmd.compression == 0 && pending.cmd.compression != 0) cmd.compression = pending.cmd.compression;
            if (cmd.transmission == 'd' && pending.cmd.transmission != 'd') cmd.transmission = pending.cmd.transmission;
        } else {
            imageData = cmd.data;
        }

        // File/temp/shm: read from path
        if (cmd.transmission != 'd') {
            imageData = readTransmissionData(cmd, imageData, emulator);
            if (imageData == null) return;
        }

        if (imageData == null || imageData.length == 0) {
            sendResponse(cmd, "ENODATA:no image data", emulator);
            return;
        }

        if (cmd.compression == 'z') {
            imageData = zlibDecompress(imageData);
            if (imageData == null) {
                sendResponse(cmd, "ENOMEM:decompression failed", emulator);
                return;
            }
        }

        // For PNG, extract dimensions from the IHDR chunk if not explicitly provided
        if (format == KittyImage.FORMAT_PNG && (width <= 0 || height <= 0)) {
            int[] pngDims = parsePngDimensions(imageData);
            if (pngDims != null) {
                if (width <= 0) width = pngDims[0];
                if (height <= 0) height = pngDims[1];
            }
        } else if (format != KittyImage.FORMAT_PNG && (width <= 0 || height <= 0)) {
            sendResponse(cmd, "EINVAL:missing image dimensions", emulator);
            return;
        }

        // Subtract old image data if replacing an existing image with the same ID
        KittyImage oldImage = mImages.get(cmd.imageId);
        if (oldImage != null) {
            mTotalImageBytes -= oldImage.getDataSize();
            mDeletedImageIds.add(cmd.imageId);
        }

        enforceMemoryLimits(imageData.length);

        KittyImage image = new KittyImage(cmd.imageId, width, height, format, imageData);
        if (cmd.imageNumber > 0) {
            image.imageNumber = cmd.imageNumber;
            mImageNumberToId.put(cmd.imageNumber, cmd.imageId);
        }
        mImages.put(cmd.imageId, image);
        mTotalImageBytes += imageData.length;

        if (alsoDisplay) {
            handlePlace(cmd, emulator);
        } else {
            sendResponse(cmd, "OK", emulator);
        }
    }

    private byte[] readTransmissionData(GraphicsCommand cmd, byte[] pathData, TerminalEmulator emulator) {
        if (pathData == null || pathData.length == 0) {
            sendResponse(cmd, "ENODATA:no path data", emulator);
            return null;
        }
        String path = new String(pathData, java.nio.charset.StandardCharsets.UTF_8).trim();

        switch (cmd.transmission) {
            case 'f': { // Regular file - restricted to allowed prefixes
                String canonicalPath = getAllowedCanonicalPath(path);
                if (canonicalPath == null) {
                    sendResponse(cmd, "EPERM:file path not allowed", emulator);
                    return null;
                }
                return readFileData(cmd, canonicalPath, false, emulator);
            }
            case 't': { // Temp file - restricted and deleted after read
                String canonicalPath = getAllowedCanonicalPath(path);
                if (canonicalPath == null) {
                    sendResponse(cmd, "EPERM:file path not allowed", emulator);
                    return null;
                }
                return readFileData(cmd, canonicalPath, true, emulator);
            }
            case 's': // Shared memory - not available on Android
                sendResponse(cmd, "EINVAL:shared memory not supported on Android", emulator);
                return null;
            default:
                sendResponse(cmd, "EINVAL:unsupported transmission type", emulator);
                return null;
        }
    }

    /**
     * Returns the canonical path if it falls under an allowed prefix, or null if not allowed.
     * Using the canonical path for subsequent file operations prevents TOCTOU races where
     * a symlink could be swapped between the security check and the actual file open.
     */
    private String getAllowedCanonicalPath(String path) {
        try {
            String canonical = new File(path).getCanonicalPath();
            for (String prefix : mAllowedFilePrefixes) {
                if (canonical.startsWith(prefix)) return canonical;
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    private byte[] readFileData(GraphicsCommand cmd, String path, boolean deleteAfterRead, TerminalEmulator emulator) {
        File file = new File(path);
        if (!file.exists() || !file.canRead()) {
            sendResponse(cmd, "ENOENT:file not found or not readable", emulator);
            return null;
        }
        long fileLen = file.length();
        if (fileLen > MAX_FILE_SIZE) {
            sendResponse(cmd, "EFBIG:file too large", emulator);
            return null;
        }

        int offset = cmd.fileOffset;
        int size = cmd.fileSize > 0 ? cmd.fileSize : (int)(fileLen - offset);
        if (size <= 0 || offset >= fileLen) {
            sendResponse(cmd, "EINVAL:invalid file offset/size", emulator);
            return null;
        }
        size = (int) Math.min(size, fileLen - offset);

        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            byte[] data = new byte[size];
            raf.seek(offset);
            int read = raf.read(data);
            if (read < size) {
                byte[] trimmed = new byte[Math.max(0, read)];
                if (read > 0) System.arraycopy(data, 0, trimmed, 0, read);
                data = trimmed;
            }
            if (deleteAfterRead) {
                file.delete();
            }
            return data;
        } catch (IOException e) {
            sendResponse(cmd, "EIO:file read error", emulator);
            return null;
        }
    }

    /** Maximum decompressed size to prevent zip bombs. 256MB is generous for any image. */
    private static final int MAX_DECOMPRESSED_SIZE = 256 * 1024 * 1024;

    static byte[] zlibDecompress(byte[] compressed) {
        try {
            Inflater inflater = new Inflater();
            inflater.setInput(compressed);
            ByteArrayOutputStream out = new ByteArrayOutputStream(compressed.length * 2);
            byte[] buf = new byte[8192];
            while (!inflater.finished()) {
                int count = inflater.inflate(buf);
                if (count == 0 && inflater.needsInput()) break;
                out.write(buf, 0, count);
                if (out.size() > MAX_DECOMPRESSED_SIZE) {
                    inflater.end();
                    return null; // decompression bomb protection
                }
            }
            inflater.end();
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Parse width and height from a PNG file's IHDR chunk.
     * PNG format: 8-byte signature, then IHDR chunk (4-byte length, 4-byte "IHDR", 4-byte width, 4-byte height).
     * Returns [width, height] or null if the data is not valid PNG.
     */
    static int[] parsePngDimensions(byte[] data) {
        // PNG signature (8 bytes) + IHDR length (4) + "IHDR" (4) + width (4) + height (4) = 24 bytes minimum
        if (data == null || data.length < 24) return null;
        // Check PNG signature: 137 80 78 71 13 10 26 10
        if (data[0] != (byte) 0x89 || data[1] != 0x50 || data[2] != 0x4E || data[3] != 0x47
                || data[4] != 0x0D || data[5] != 0x0A || data[6] != 0x1A || data[7] != 0x0A) {
            return null;
        }
        // IHDR chunk type at offset 12-15 should be "IHDR"
        if (data[12] != 'I' || data[13] != 'H' || data[14] != 'D' || data[15] != 'R') {
            return null;
        }
        // Width at offset 16 (big-endian 4 bytes), height at offset 20
        int width = ((data[16] & 0xFF) << 24) | ((data[17] & 0xFF) << 16) | ((data[18] & 0xFF) << 8) | (data[19] & 0xFF);
        int height = ((data[20] & 0xFF) << 24) | ((data[21] & 0xFF) << 16) | ((data[22] & 0xFF) << 8) | (data[23] & 0xFF);
        if (width <= 0 || height <= 0) return null;
        return new int[]{width, height};
    }

    // ---- Place ----

    private void handlePlace(GraphicsCommand cmd, TerminalEmulator emulator) {
        KittyImage image = mImages.get(cmd.imageId);
        if (image == null) {
            sendResponse(cmd, "ENOENT:image not found", emulator);
            return;
        }

        int cellWidth = emulator.getCellWidthPixels();
        int cellHeight = emulator.getCellHeightPixels();
        if (cellWidth <= 0 || cellHeight <= 0) {
            sendResponse(cmd, "EINVAL:invalid cell dimensions", emulator);
            return;
        }

        int srcX = cmd.srcX;
        int srcY = cmd.srcY;
        int srcWidth = cmd.srcWidth > 0 ? cmd.srcWidth : (image.width > 0 ? image.width - srcX : 0);
        int srcHeight = cmd.srcHeight > 0 ? cmd.srcHeight : (image.height > 0 ? image.height - srcY : 0);

        int displayCols = cmd.displayCols;
        int displayRows = cmd.displayRows;
        if (displayCols <= 0) {
            int w = srcWidth > 0 ? srcWidth : (image.width > 0 ? image.width : cellWidth);
            displayCols = Math.max(1, (w + cellWidth - 1) / cellWidth);
        }
        if (displayRows <= 0) {
            int h = srcHeight > 0 ? srcHeight : (image.height > 0 ? image.height : cellHeight);
            displayRows = Math.max(1, (h + cellHeight - 1) / cellHeight);
        }

        int placementId = cmd.placementId;
        if (placementId == 0) {
            placementId = mNextPlacementId++;
        }

        boolean isVirtual = cmd.virtualPlacement == 1;

        KittyImagePlacement placement = new KittyImagePlacement(
            cmd.imageId, placementId,
            emulator.getCursorRow(), emulator.getCursorCol(),
            displayCols, displayRows,
            cmd.xOffset, cmd.yOffset, cmd.zIndex,
            srcX, srcY, srcWidth, srcHeight,
            isVirtual
        );

        // Replace any existing placement with the same (imageId, placementId) per spec
        if (cmd.placementId != 0) {
            Iterator<KittyImagePlacement> it = mPlacements.iterator();
            while (it.hasNext()) {
                KittyImagePlacement p = it.next();
                if (p.imageId == cmd.imageId && p.placementId == placementId) {
                    it.remove();
                }
            }
        }

        mPlacements.add(placement);
        insertSorted(placement);

        // C=0 (default): move cursor past image. C=1: do not move cursor.
        if (cmd.cursorMovement != 1) {
            int newRow = emulator.getCursorRow() + displayRows;
            if (newRow >= emulator.mRows) newRow = emulator.mRows - 1;
            emulator.setCursorRowCol(newRow, emulator.getCursorCol());
        }

        sendResponse(cmd, "OK", emulator);
    }

    /** Insert into already-sorted list at the correct position. O(1) if in order, O(n log n) if not. */
    private void insertSorted(KittyImagePlacement placement) {
        int size = mPlacements.size();
        if (size >= 2) {
            KittyImagePlacement prev = mPlacements.get(size - 2);
            if (placement.zIndex < prev.zIndex) {
                Collections.sort(mPlacements, Z_INDEX_COMPARATOR);
            }
        }
    }

    // ---- Delete ----

    private void handleDelete(GraphicsCommand cmd, TerminalEmulator emulator) {
        boolean freeData = Character.isUpperCase(cmd.deleteTarget);
        char target = Character.toLowerCase(cmd.deleteTarget);

        switch (target) {
            case 'a':
                if (freeData) deleteAllImages();
                else mPlacements.clear();
                break;
            case 'i':
                if (freeData) deleteImageById(cmd.imageId);
                else removePlacementsForImage(cmd.imageId);
                break;
            case 'n': {
                Integer nid = mImageNumberToId.get(cmd.imageNumber);
                if (nid != null) {
                    if (freeData) deleteImageById(nid);
                    else removePlacementsForImage(nid);
                }
                break;
            }
            case 'p':
                deletePlacement(cmd.imageId, cmd.placementId, freeData);
                break;
            case 'c':
            case 'x':
                deleteIntersecting(true, emulator.getCursorCol(), freeData);
                break;
            case 'r':
            case 'y':
                deleteIntersecting(false, emulator.getCursorRow(), freeData);
                break;
            case 'z':
                deleteByZIndex(cmd.zIndex, freeData);
                break;
            default:
                if (freeData) deleteAllImages();
                else mPlacements.clear();
                break;
        }
    }

    private void deleteAllImages() {
        mDeletedImageIds.addAll(mImages.keySet());
        mImages.clear();
        mPlacements.clear();
        mPendingChunks.clear();
        mImageNumberToId.clear();
        mTotalImageBytes = 0;
    }

    private void deleteImageById(int imageId) {
        KittyImage removed = mImages.remove(imageId);
        if (removed != null) {
            mDeletedImageIds.add(imageId);
            mTotalImageBytes -= removed.getDataSize();
            if (removed.imageNumber > 0) {
                mImageNumberToId.remove(removed.imageNumber);
            }
        }
        removePlacementsForImage(imageId);
        mPendingChunks.remove(imageId);
    }

    private void removePlacementsForImage(int imageId) {
        Iterator<KittyImagePlacement> it = mPlacements.iterator();
        while (it.hasNext()) {
            if (it.next().imageId == imageId) it.remove();
        }
    }

    private void deletePlacement(int imageId, int placementId, boolean freeData) {
        Iterator<KittyImagePlacement> it = mPlacements.iterator();
        while (it.hasNext()) {
            KittyImagePlacement p = it.next();
            if (p.imageId == imageId && (placementId == 0 || p.placementId == placementId)) {
                it.remove();
            }
        }
        if (freeData && !hasPlacementsForImage(imageId)) {
            deleteImageById(imageId);
        }
    }

    /** Delete placements intersecting a column (isCol=true) or row (isCol=false). */
    private void deleteIntersecting(boolean isCol, int pos, boolean freeData) {
        List<Integer> removedImageIds = new ArrayList<>();
        Iterator<KittyImagePlacement> it = mPlacements.iterator();
        while (it.hasNext()) {
            KittyImagePlacement p = it.next();
            boolean hit = isCol
                ? (pos >= p.col && pos < p.col + p.displayCols)
                : (pos >= p.row && pos < p.row + p.displayRows);
            if (hit) {
                removedImageIds.add(p.imageId);
                it.remove();
            }
        }
        if (freeData) {
            for (int id : removedImageIds) {
                if (!hasPlacementsForImage(id)) deleteImageById(id);
            }
        }
    }

    private void deleteByZIndex(int zIndex, boolean freeData) {
        List<Integer> removedImageIds = new ArrayList<>();
        Iterator<KittyImagePlacement> it = mPlacements.iterator();
        while (it.hasNext()) {
            KittyImagePlacement p = it.next();
            if (p.zIndex == zIndex) {
                removedImageIds.add(p.imageId);
                it.remove();
            }
        }
        if (freeData) {
            for (int id : removedImageIds) {
                if (!hasPlacementsForImage(id)) deleteImageById(id);
            }
        }
    }

    private boolean hasPlacementsForImage(int imageId) {
        for (KittyImagePlacement p : mPlacements) {
            if (p.imageId == imageId) return true;
        }
        return false;
    }

    // ---- Animation ----

    private void handleFrame(GraphicsCommand cmd, TerminalEmulator emulator) {
        if (cmd.imageId == 0) {
            sendResponse(cmd, "EINVAL:image id required for frame operations", emulator);
            return;
        }
        KittyImage image = mImages.get(cmd.imageId);
        if (image == null) {
            sendResponse(cmd, "ENOENT:image not found", emulator);
            return;
        }

        // r= is frame number for a=f; z= is gap in ms
        int frameNum = cmd.displayRows;
        if (frameNum <= 0) {
            // Edit base frame
            if (cmd.data != null && cmd.data.length > 0) {
                byte[] frameData = cmd.data;
                if (cmd.compression == 'z') {
                    frameData = zlibDecompress(frameData);
                    if (frameData == null) {
                        sendResponse(cmd, "ENOMEM:decompression failed", emulator);
                        return;
                    }
                }
                mTotalImageBytes -= image.getDataSize();
                image.data = frameData;
                mTotalImageBytes += image.getDataSize();
            }
            // Dimensions can be updated even without new pixel data
            if (cmd.width > 0) image.width = cmd.width;
            if (cmd.height > 0) image.height = cmd.height;
        } else {
            KittyImage.AnimationFrame frame = null;
            for (KittyImage.AnimationFrame f : image.frames) {
                if (f.frameNumber == frameNum) { frame = f; break; }
            }
            if (frame == null) {
                frame = new KittyImage.AnimationFrame(frameNum);
                image.frames.add(frame);
            }

            if (cmd.data != null && cmd.data.length > 0) {
                byte[] frameData = cmd.data;
                if (cmd.compression == 'z') {
                    frameData = zlibDecompress(frameData);
                    if (frameData == null) {
                        sendResponse(cmd, "ENOMEM:decompression failed", emulator);
                        return;
                    }
                }
                mTotalImageBytes -= (frame.data != null ? frame.data.length : 0);
                frame.data = frameData;
                mTotalImageBytes += frameData.length;
            }

            frame.width = cmd.width > 0 ? cmd.width : image.width;
            frame.height = cmd.height > 0 ? cmd.height : image.height;
            frame.xOffset = cmd.srcX;        // x= for frame offset
            frame.yOffset = cmd.srcY;        // y= for frame offset
            frame.compositionMode = cmd.xOffset; // X= for composition mode
            frame.backgroundDisposal = cmd.yOffset; // Y= for bg disposal
            frame.gapMs = cmd.zIndex;        // z= for gap ms
        }

        // Invalidate renderer cache so the updated frame data is picked up
        mDeletedImageIds.add(cmd.imageId);

        sendResponse(cmd, "OK", emulator);
    }

    private void handleAnimate(GraphicsCommand cmd, TerminalEmulator emulator) {
        if (cmd.imageId == 0) {
            sendResponse(cmd, "EINVAL:image id required", emulator);
            return;
        }
        KittyImage image = mImages.get(cmd.imageId);
        if (image == null) {
            sendResponse(cmd, "ENOENT:image not found", emulator);
            return;
        }

        // s= controls animation state; v= for loop count
        int state = cmd.width;
        switch (state) {
            case 1:
                image.animating = false;
                break;
            case 2:
                image.animating = true;
                image.loopsRemaining = 1;
                image.lastAdvanceMs = System.currentTimeMillis();
                break;
            case 3:
                image.animating = true;
                image.loopsRemaining = cmd.height > 0 ? cmd.height : -1;
                image.lastAdvanceMs = System.currentTimeMillis();
                break;
        }

        sendResponse(cmd, "OK", emulator);
    }

    /**
     * Advance animation frames based on elapsed time.
     * Returns the minimum delay (ms) until the next frame needs advancing, or 0 if no animations.
     * Caller should schedule a redraw after the returned delay.
     * Adds IDs of images that changed frame to changedImageIds (for cache invalidation).
     */
    public synchronized long tickAnimations(Set<Integer> changedImageIds) {
        long now = System.currentTimeMillis();
        long minDelay = 0;

        for (KittyImage image : mImages.values()) {
            if (!image.animating || image.frames.isEmpty()) continue;

            // Get gap for current frame
            int gapMs = getFrameGapMs(image);
            if (gapMs <= 0) gapMs = 50; // default 50ms if not specified

            long elapsed = now - image.lastAdvanceMs;
            if (elapsed < gapMs) {
                // Not time yet — track when this one needs to fire
                long remaining = gapMs - elapsed;
                minDelay = minDelay == 0 ? remaining : Math.min(minDelay, remaining);
                continue;
            }

            // Advance frame
            int totalFrames = image.frames.size() + 1;
            int next = image.currentFrame + 1;
            if (next >= totalFrames) {
                if (image.loopsRemaining > 0) {
                    image.loopsRemaining--;
                    if (image.loopsRemaining == 0) {
                        image.animating = false;
                        continue;
                    }
                }
                next = 0;
            }
            image.currentFrame = next;
            image.lastAdvanceMs = now;
            changedImageIds.add(image.id);

            // Schedule next frame
            int nextGap = getFrameGapMs(image);
            if (nextGap <= 0) nextGap = 50;
            minDelay = minDelay == 0 ? nextGap : Math.min(minDelay, nextGap);
        }
        return minDelay;
    }

    private static int getFrameGapMs(KittyImage image) {
        if (image.currentFrame > 0 && image.currentFrame <= image.frames.size()) {
            int gap = image.frames.get(image.currentFrame - 1).gapMs;
            if (gap > 0) return gap;
        }
        // Use first frame's gap as default, or 0 if none
        if (!image.frames.isEmpty()) {
            int gap = image.frames.get(0).gapMs;
            if (gap > 0) return gap;
        }
        return 0;
    }

    // ---- Memory management ----

    private void enforceMemoryLimits(int newDataSize) {
        while (mImages.size() >= MAX_IMAGES && !mImages.isEmpty()) {
            evictOldestImage();
        }
        while (mTotalImageBytes + newDataSize > MAX_TOTAL_BYTES && !mImages.isEmpty()) {
            evictOldestImage();
        }
    }

    private void evictOldestImage() {
        if (mImages.isEmpty()) return;
        int oldestId = mImages.keySet().iterator().next();
        deleteImageById(oldestId);
    }

    // ---- Scroll and reset ----

    /** Called when terminal content scrolls up (new line at bottom). Placements shift up. */
    public synchronized void onScrollUp(int lines) {
        Iterator<KittyImagePlacement> it = mPlacements.iterator();
        while (it.hasNext()) {
            KittyImagePlacement p = it.next();
            p.row -= lines;
            if (p.row + p.displayRows <= 0) it.remove();
        }
    }

    /** Called when terminal content scrolls down (new line at top, e.g. CSI T). Placements shift down. */
    public synchronized void onScrollDown(int lines, int screenRows) {
        Iterator<KittyImagePlacement> it = mPlacements.iterator();
        while (it.hasNext()) {
            KittyImagePlacement p = it.next();
            p.row += lines;
            if (p.row >= screenRows) it.remove();
        }
    }

    public synchronized void reset() {
        deleteAllImages();
        mSavedPlacements = null;
        mNextImageId = 1;
        mNextPlacementId = 1;
    }

    /** Save placement state when switching to alternate screen buffer. */
    public synchronized void saveState() {
        mSavedPlacements = new ArrayList<>(mPlacements);
        mPlacements.clear();
    }

    /** Restore placement state when switching back from alternate screen buffer. */
    public synchronized void restoreState() {
        mPlacements.clear();
        if (mSavedPlacements != null) {
            mPlacements.addAll(mSavedPlacements);
            mSavedPlacements = null;
        }
    }

    // ---- Accessors ----

    /** Returns a snapshot copy of placements, safe to iterate without synchronization. */
    public synchronized List<KittyImagePlacement> getPlacements() { return new ArrayList<>(mPlacements); }
    public synchronized KittyImage getImage(int imageId) { return mImages.get(imageId); }
    public synchronized Integer getImageIdByNumber(int imageNumber) { return mImageNumberToId.get(imageNumber); }
    public synchronized boolean hasImages() { return !mPlacements.isEmpty() || !mImages.isEmpty(); }

    /** Return and clear the set of image IDs deleted since last call. Renderer uses this to evict cache. */
    public synchronized Set<Integer> drainDeletedImageIds() {
        if (mDeletedImageIds.isEmpty()) return Collections.emptySet();
        Set<Integer> result = new HashSet<>(mDeletedImageIds);
        mDeletedImageIds.clear();
        return result;
    }

    /** For testing. */
    synchronized Map<Integer, KittyImage> getImages() { return mImages; }
    synchronized Map<Integer, Integer> getImageNumberToId() { return mImageNumberToId; }

    // ---- Helpers ----

    private void sendResponse(GraphicsCommand cmd, String message, TerminalEmulator emulator) {
        if (cmd.quietMode == 2) return;
        if (cmd.quietMode == 1 && message.equals("OK")) return;
        StringBuilder sb = new StringBuilder("\033_Gi=");
        sb.append(cmd.imageId);
        if (cmd.imageNumber > 0) sb.append(",I=").append(cmd.imageNumber);
        sb.append(';').append(message).append("\033\\");
        emulator.writeResponse(sb.toString());
    }
}
