package com.gowtham.library.utils;

public class TrimVideoOptions {

    public String fileName;

    public TrimType trimType = TrimType.DEFAULT;

    public long minDuration, fixedDuration;

    public boolean hideSeekBar;

    public boolean isCompressionEnabled= true;

    public boolean showFileLocationAlert;

    public long[] minToMax;

    public String title;

    public String local;

    public CompressOption compressOption;

    /**
     * Optional host-app Material You palette, in this order: primary, onSurface, onSurfaceVariant,
     * outlineVariant, surfaceContainerHigh, surface, surfaceContainer, secondaryContainer, onSecondaryContainer.
     * When set, the trimmer uses it instead of deriving colors itself.
     */
    public int[] palette;

    public TrimVideoOptions() {
    }

}
