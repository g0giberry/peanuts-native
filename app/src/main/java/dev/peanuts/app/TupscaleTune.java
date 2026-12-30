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

    /** Host environment lines for Switch 1 Tier 2; defaults to safe no-jitter ({@code DM_VK_TUPSCALE=2}) when active, while always emitting {@code DM_VK_TUPSCALE} so live toggle OFF trims work images. */
    static List<String> lines(boolean active, int clarity, int sharpIndex) {
        int sw = active ? 2 : 0;
        int cl = DlssTune.clamp(clarity, DlssTune.CLARITY_NAMES.length, DlssTune.CLARITY_DEFAULT);
        int sh = DlssTune.SHARPS[DlssTune.clamp(sharpIndex, DlssTune.SHARPS.length, SHARP_DEFAULT)];
        return Arrays.asList("DM_VK_TUPSCALE=" + sw, "DM_VK_GSR2_CLARITY=" + cl, "DM_VK_TUPSCALE_SHARP=" + sh);
    }
}
