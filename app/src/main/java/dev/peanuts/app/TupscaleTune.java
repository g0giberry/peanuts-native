package dev.peanuts.app;

import java.util.Arrays;
import java.util.List;

/**
 * Pure helper for Switch 1 pre-HUD temporal upscaling (Tier 2 SGSR 2 + depth/camera-UBO reprojection),
 * selected through {@link GameUpscaler#MODE_SGSR2} in the unified {@code Upscaler} row ({@code ndsr_choice2}).
 */
final class TupscaleTune {
    private TupscaleTune() {}

    /** Default sharpness index in {@link DlssTune#SHARPS}: 0 ("Off", skips RCAS on packed LDR). */
    static final int SHARP_DEFAULT = 0;

    /** Selective-dst output target choices for Switch 1 Tier 2 (`DM_VK_TUPSCALE_RES`). */
    static final String[] RES_NAMES = {"Auto (up to 1080p)", "Game native (no target scaling)", "1080p", "1440p (QHD / TV)", "4K (2160p / TV)", "Match display"};
    static final String[] RES_SHORT = {"Auto (1080p)", "Native", "1080p", "1440p", "4K", "Display"};
    static final String[] RES_VALUES = {"auto", "native", "1080", "1440", "2160", "display"};
    static final int RES_DEFAULT = 0;

    static String resName(int index) { return RES_SHORT[DlssTune.clamp(index, RES_SHORT.length, RES_DEFAULT)]; }

    /** Host environment lines for Switch 1 Tier 2; defaults to safe no-jitter ({@code DM_VK_TUPSCALE=2}) when active, while always emitting {@code DM_VK_TUPSCALE} so live toggle OFF trims work images. */
    static List<String> lines(boolean active, int clarity, int sharpIndex) {
        return lines(active, clarity, sharpIndex, RES_DEFAULT);
    }

    static List<String> lines(boolean active, int clarity, int sharpIndex, int resIndex) {
        int sw = active ? 2 : 0;
        int cl = DlssTune.clamp(clarity, DlssTune.CLARITY_NAMES.length, DlssTune.CLARITY_DEFAULT);
        int sh = DlssTune.SHARPS[DlssTune.clamp(sharpIndex, DlssTune.SHARPS.length, SHARP_DEFAULT)];
        String rs = RES_VALUES[DlssTune.clamp(resIndex, RES_VALUES.length, RES_DEFAULT)];
        return Arrays.asList("DM_VK_TUPSCALE=" + sw, "DM_VK_GSR2_CLARITY=" + cl, "DM_VK_TUPSCALE_SHARP=" + sh, "DM_VK_TUPSCALE_RES=" + rs);
    }
}
