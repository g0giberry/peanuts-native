// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.tv;

import java.util.Arrays;

/**
 * Pure-Java Annex-B SPS/PPS splitter for explicit {@code csd-0} / {@code csd-1} configuration
 * on Amlogic, MediaTek, Rockchip, and API 26+ Android TV H.264 hardware decoders.
 */
public final class TvH264Csd {
    public final byte[] csd0;
    public final byte[] csd1;

    private TvH264Csd(byte[] csd0, byte[] csd1) {
        this.csd0 = csd0;
        this.csd1 = csd1;
    }

    public static TvH264Csd extract(byte[] annexB) {
        if (annexB == null || annexB.length < 5) return null;
        byte[] sps = null;
        byte[] pps = null;
        int pos = 0;
        int len = annexB.length;
        while (pos < len) {
            int scStart = findStartCode(annexB, pos, len);
            if (scStart < 0) break;
            int scLen = (scStart + 3 <= len && annexB[scStart + 2] == 1) ? 3 : 4;
            int nalStart = scStart + scLen;
            int nextSc = findStartCode(annexB, nalStart, len);
            int nalEnd = nextSc >= 0 ? nextSc : len;
            if (nalStart < nalEnd) {
                int nalType = annexB[nalStart] & 0x1F;
                if (nalType == 7 && sps == null) {
                    sps = Arrays.copyOfRange(annexB, scStart, nalEnd);
                } else if (nalType == 8 && pps == null) {
                    pps = Arrays.copyOfRange(annexB, scStart, nalEnd);
                }
            }
            pos = nalEnd;
        }
        if (sps != null) {
            return new TvH264Csd(sps, pps);
        }
        return new TvH264Csd(annexB, null);
    }

    private static int findStartCode(byte[] data, int from, int end) {
        for (int i = from; i + 3 <= end; i++) {
            if (data[i] == 0 && data[i + 1] == 0) {
                if (data[i + 2] == 1) return i;
                if (i + 4 <= end && data[i + 2] == 0 && data[i + 3] == 1) return i;
            }
        }
        return -1;
    }
}
