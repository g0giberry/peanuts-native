// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.cast;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

/**
 * Pure-Java H.264 Annex-B SPS VUI patcher.
 * Ensures explicit BT.709 limited-range color signaling and {@code max_num_reorder_frames = 0}
 * so non-Shield Android TV decoders (Amlogic/MediaTek/Rockchip/API 29) do not add DPB reordering
 * lag or crush/wash colors under {@code AVCProfileHigh}.
 */
public final class H264SpsPatcher {
    private static final int NAL_SPS = 7;

    public static final class SpsInfo {
        public final boolean found;
        public final boolean hasVui;
        public final boolean fullRange;
        public final int colorPrimaries;
        public final int transferCharacteristics;
        public final int matrixCoefficients;
        public final boolean hasBitstreamRestriction;
        public final int maxNumReorderFrames;
        public final int maxDecFrameBuffering;
        public final int maxNumRefFrames;

        SpsInfo(boolean found, boolean hasVui, boolean fullRange, int colorPrimaries,
                int transferCharacteristics, int matrixCoefficients,
                boolean hasBitstreamRestriction, int maxNumReorderFrames,
                int maxDecFrameBuffering, int maxNumRefFrames) {
            this.found = found;
            this.hasVui = hasVui;
            this.fullRange = fullRange;
            this.colorPrimaries = colorPrimaries;
            this.transferCharacteristics = transferCharacteristics;
            this.matrixCoefficients = matrixCoefficients;
            this.hasBitstreamRestriction = hasBitstreamRestriction;
            this.maxNumReorderFrames = maxNumReorderFrames;
            this.maxDecFrameBuffering = maxDecFrameBuffering;
            this.maxNumRefFrames = maxNumRefFrames;
        }
    }

    private H264SpsPatcher() {}

    /**
     * Rewrites any H.264 SPS NAL unit (type 7) inside {@code annexB} to advertise BT.709 limited
     * range and {@code max_num_reorder_frames = 0}. Non-SPS NAL units are copied bit-for-bit.
     * On any parse error, returns {@code annexB} unchanged.
     */
    public static byte[] patchAnnexB(byte[] annexB) {
        if (annexB == null || annexB.length < 5) return annexB;
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(annexB.length + 32);
            boolean modified = false;
            int pos = 0;
            int len = annexB.length;
            while (pos < len) {
                int scStart = findStartCode(annexB, pos, len);
                if (scStart < 0) {
                    out.write(annexB, pos, len - pos);
                    break;
                }
                if (scStart > pos) {
                    out.write(annexB, pos, scStart - pos);
                }
                int scLen = (scStart + 3 <= len && annexB[scStart + 2] == 1) ? 3 : 4;
                int nalStart = scStart + scLen;
                int nextSc = findStartCode(annexB, nalStart, len);
                int nalEnd = nextSc >= 0 ? nextSc : len;

                out.write(annexB, scStart, scLen);
                if (nalStart < nalEnd && (annexB[nalStart] & 0x1F) == NAL_SPS) {
                    byte[] patched = patchSpsNal(annexB, nalStart, nalEnd);
                    out.write(patched, 0, patched.length);
                    modified = true;
                } else if (nalStart < nalEnd) {
                    out.write(annexB, nalStart, nalEnd - nalStart);
                }
                pos = nalEnd;
            }
            return modified ? out.toByteArray() : annexB;
        } catch (RuntimeException ignored) {
            return annexB;
        }
    }

    /** Inspects the first SPS NAL unit in {@code annexB} for VUI color and reordering fields. */
    public static SpsInfo inspectSps(byte[] annexB) {
        if (annexB == null || annexB.length < 5) return emptyInfo();
        try {
            int pos = 0;
            int len = annexB.length;
            while (pos < len) {
                int scStart = findStartCode(annexB, pos, len);
                if (scStart < 0) break;
                int scLen = (scStart + 3 <= len && annexB[scStart + 2] == 1) ? 3 : 4;
                int nalStart = scStart + scLen;
                int nextSc = findStartCode(annexB, nalStart, len);
                int nalEnd = nextSc >= 0 ? nextSc : len;
                if (nalStart < nalEnd && (annexB[nalStart] & 0x1F) == NAL_SPS) {
                    byte[] rbsp = removeEmulationPrevention(annexB, nalStart + 1, nalEnd);
                    return parseSpsInfo(rbsp);
                }
                pos = nalEnd;
            }
        } catch (RuntimeException ignored) {}
        return emptyInfo();
    }

    private static SpsInfo emptyInfo() {
        return new SpsInfo(false, false, false, 0, 0, 0, false, -1, -1, 0);
    }

    private static byte[] patchSpsNal(byte[] data, int nalStart, int nalEnd) {
        int nalHeader = data[nalStart] & 0xFF;
        byte[] rbsp = removeEmulationPrevention(data, nalStart + 1, nalEnd);

        BitReader r = new BitReader(rbsp);
        BitWriter w = new BitWriter();

        int maxNumRefFrames = copySpsBeforeVui(r, w);

        boolean vuiPresent = r.readBit() == 1;
        w.writeBit(1); // vui_parameters_present_flag = 1

        if (vuiPresent) {
            rewriteVui(r, w, maxNumRefFrames);
        } else {
            writeMinimalVui(w, maxNumRefFrames);
        }

        // RBSP trailing stop bit + zero alignment
        w.writeBit(1);
        w.alignZero();

        byte[] newRbsp = w.toByteArray();
        byte[] escaped = addEmulationPrevention(newRbsp);
        byte[] out = new byte[1 + escaped.length];
        out[0] = (byte) nalHeader;
        System.arraycopy(escaped, 0, out, 1, escaped.length);
        return out;
    }

    private static int copySpsBeforeVui(BitReader r, BitWriter w) {
        int profileIdc = r.copyBits(w, 8);
        r.copyBits(w, 8); // constraint_set flags + reserved
        r.copyBits(w, 8); // level_idc
        r.copyUe(w);      // seq_parameter_set_id

        int chromaFormatIdc = 1;
        if (isHighProfile(profileIdc)) {
            chromaFormatIdc = r.copyUe(w);
            if (chromaFormatIdc == 3) {
                r.copyBits(w, 1); // separate_colour_plane_flag
            }
            r.copyUe(w); // bit_depth_luma_minus8
            r.copyUe(w); // bit_depth_chroma_minus8
            r.copyBits(w, 1); // qpprime_y_zero_transform_bypass_flag
            int scalingMatrixPresent = r.copyBits(w, 1);
            if (scalingMatrixPresent == 1) {
                int count = chromaFormatIdc != 3 ? 8 : 12;
                for (int i = 0; i < count; i++) {
                    if (r.copyBits(w, 1) == 1) {
                        copyScalingList(r, w, i < 6 ? 16 : 64);
                    }
                }
            }
        }

        r.copyUe(w); // log2_max_frame_num_minus4
        int picOrderCntType = r.copyUe(w);
        if (picOrderCntType == 0) {
            r.copyUe(w); // log2_max_pic_order_cnt_lsb_minus4
        } else if (picOrderCntType == 1) {
            r.copyBits(w, 1); // delta_pic_order_always_zero_flag
            r.copySe(w);      // offset_for_non_ref_pic
            r.copySe(w);      // offset_for_top_to_bottom_field
            int numRefFramesInPocCycle = r.copyUe(w);
            for (int i = 0; i < numRefFramesInPocCycle; i++) {
                r.copySe(w); // offset_for_ref_frame[i]
            }
        }

        int maxNumRefFrames = r.copyUe(w);
        r.copyBits(w, 1); // gaps_in_frame_num_value_allowed_flag
        r.copyUe(w);      // pic_width_in_mbs_minus1
        r.copyUe(w);      // pic_height_in_map_units_minus1
        int frameMbsOnlyFlag = r.copyBits(w, 1);
        if (frameMbsOnlyFlag == 0) {
            r.copyBits(w, 1); // mb_adaptive_frame_field_flag
        }
        r.copyBits(w, 1); // direct_8x8_inference_flag
        if (r.copyBits(w, 1) == 1) { // frame_cropping_flag
            r.copyUe(w);
            r.copyUe(w);
            r.copyUe(w);
            r.copyUe(w);
        }
        return maxNumRefFrames;
    }

    private static void rewriteVui(BitReader r, BitWriter w, int maxNumRefFrames) {
        // aspect_ratio_info_present_flag
        if (r.copyBits(w, 1) == 1) {
            int aspectRatioIdc = r.copyBits(w, 8);
            if (aspectRatioIdc == 255) { // Extended_SAR
                r.copyBits(w, 16);
                r.copyBits(w, 16);
            }
        }
        // overscan_info_present_flag
        if (r.copyBits(w, 1) == 1) {
            r.copyBits(w, 1);
        }
        // video_signal_type_present_flag -> consume existing, write BT.709 limited
        if (r.readBit() == 1) {
            r.readBits(3); // video_format
            r.readBit();   // video_full_range_flag
            if (r.readBit() == 1) { // colour_description_present_flag
                r.readBits(24);
            }
        }
        writeBt709Limited(w);

        // chroma_loc_info_present_flag
        if (r.copyBits(w, 1) == 1) {
            r.copyUe(w);
            r.copyUe(w);
        }
        // timing_info_present_flag
        if (r.copyBits(w, 1) == 1) {
            r.copyBits(w, 32);
            r.copyBits(w, 32);
            r.copyBits(w, 1);
        }
        // nal_hrd_parameters_present_flag
        boolean nalHrd = r.copyBits(w, 1) == 1;
        if (nalHrd) copyHrdParams(r, w);
        // vcl_hrd_parameters_present_flag
        boolean vclHrd = r.copyBits(w, 1) == 1;
        if (vclHrd) copyHrdParams(r, w);
        if (nalHrd || vclHrd) {
            r.copyBits(w, 1); // low_delay_hrd_flag
        }
        r.copyBits(w, 1); // pic_struct_present_flag

        // bitstream_restriction_flag -> overwrite with max_num_reorder_frames = 0
        if (r.readBit() == 1) {
            r.readBit(); // motion_vectors_over_pic_boundaries_flag
            r.readUe();  // max_bytes_per_pic_denom
            r.readUe();  // max_bits_per_mb_denom
            r.readUe();  // log2_max_mv_length_horizontal
            r.readUe();  // log2_max_mv_length_vertical
            r.readUe();  // max_num_reorder_frames
            r.readUe();  // max_dec_frame_buffering
        }
        writeBitstreamRestrictionZeroReorder(w, maxNumRefFrames);
    }

    private static void writeMinimalVui(BitWriter w, int maxNumRefFrames) {
        w.writeBit(0); // aspect_ratio_info_present_flag
        w.writeBit(0); // overscan_info_present_flag
        writeBt709Limited(w);
        w.writeBit(0); // chroma_loc_info_present_flag
        w.writeBit(0); // timing_info_present_flag
        w.writeBit(0); // nal_hrd_parameters_present_flag
        w.writeBit(0); // vcl_hrd_parameters_present_flag
        w.writeBit(0); // pic_struct_present_flag
        writeBitstreamRestrictionZeroReorder(w, maxNumRefFrames);
    }

    private static void writeBt709Limited(BitWriter w) {
        w.writeBit(1);       // video_signal_type_present_flag
        w.writeBits(5, 3);   // video_format = unspecified (5)
        w.writeBit(0);       // video_full_range_flag = 0 (limited range)
        w.writeBit(1);       // colour_description_present_flag
        w.writeBits(1, 8);   // colour_primaries = BT.709 (1)
        w.writeBits(1, 8);   // transfer_characteristics = BT.709 (1)
        w.writeBits(1, 8);   // matrix_coefficients = BT.709 (1)
    }

    private static void writeBitstreamRestrictionZeroReorder(BitWriter w, int maxNumRefFrames) {
        int decBuf = Math.max(1, maxNumRefFrames);
        w.writeBit(1);   // bitstream_restriction_flag
        w.writeBit(1);   // motion_vectors_over_pic_boundaries_flag
        w.writeUe(2);    // max_bytes_per_pic_denom
        w.writeUe(1);    // max_bits_per_mb_denom
        w.writeUe(11);   // log2_max_mv_length_horizontal
        w.writeUe(11);   // log2_max_mv_length_vertical
        w.writeUe(0);    // max_num_reorder_frames = 0
        w.writeUe(decBuf); // max_dec_frame_buffering
    }

    private static SpsInfo parseSpsInfo(byte[] rbsp) {
        BitReader r = new BitReader(rbsp);
        BitWriter discard = new BitWriter();
        int maxNumRefFrames = copySpsBeforeVui(r, discard);
        boolean hasVui = r.readBit() == 1;
        if (!hasVui) {
            return new SpsInfo(true, false, false, 0, 0, 0, false, -1, -1, maxNumRefFrames);
        }
        if (r.readBit() == 1) { // aspect_ratio
            if (r.readBits(8) == 255) {
                r.readBits(16);
                r.readBits(16);
            }
        }
        if (r.readBit() == 1) r.readBit(); // overscan
        boolean fullRange = false;
        int cp = 0, tc = 0, mc = 0;
        if (r.readBit() == 1) { // video_signal_type
            r.readBits(3);
            fullRange = r.readBit() == 1;
            if (r.readBit() == 1) {
                cp = r.readBits(8);
                tc = r.readBits(8);
                mc = r.readBits(8);
            }
        }
        if (r.readBit() == 1) { r.readUe(); r.readUe(); } // chroma_loc
        if (r.readBit() == 1) { r.readBits(32); r.readBits(32); r.readBit(); } // timing
        boolean nalHrd = r.readBit() == 1;
        if (nalHrd) copyHrdParams(r, discard);
        boolean vclHrd = r.readBit() == 1;
        if (vclHrd) copyHrdParams(r, discard);
        if (nalHrd || vclHrd) r.readBit();
        r.readBit(); // pic_struct_present_flag
        boolean hasRestriction = r.readBit() == 1;
        int reorder = -1;
        int decBuf = -1;
        if (hasRestriction) {
            r.readBit();
            r.readUe();
            r.readUe();
            r.readUe();
            r.readUe();
            reorder = r.readUe();
            decBuf = r.readUe();
        }
        return new SpsInfo(true, true, fullRange, cp, tc, mc, hasRestriction, reorder, decBuf, maxNumRefFrames);
    }

    private static void copyHrdParams(BitReader r, BitWriter w) {
        int cpbCntMinus1 = r.copyUe(w);
        r.copyBits(w, 4); // bit_rate_scale
        r.copyBits(w, 4); // cpb_size_scale
        for (int i = 0; i <= cpbCntMinus1; i++) {
            r.copyUe(w);      // bit_rate_value_minus1
            r.copyUe(w);      // cpb_size_value_minus1
            r.copyBits(w, 1); // cbr_flag
        }
        r.copyBits(w, 5); // initial_cpb_removal_delay_length_minus1
        r.copyBits(w, 5); // cpb_removal_delay_length_minus1
        r.copyBits(w, 5); // dpb_output_delay_length_minus1
        r.copyBits(w, 5); // time_offset_length
    }

    private static void copyScalingList(BitReader r, BitWriter w, int size) {
        int lastScale = 8;
        int nextScale = 8;
        for (int j = 0; j < size; j++) {
            if (nextScale != 0) {
                int deltaScale = r.copySe(w);
                nextScale = (lastScale + deltaScale + 256) % 256;
            }
            lastScale = (nextScale == 0) ? lastScale : nextScale;
        }
    }

    private static boolean isHighProfile(int profileIdc) {
        return profileIdc == 100 || profileIdc == 110 || profileIdc == 122
                || profileIdc == 244 || profileIdc == 44 || profileIdc == 83
                || profileIdc == 86 || profileIdc == 118 || profileIdc == 128
                || profileIdc == 138 || profileIdc == 139 || profileIdc == 134
                || profileIdc == 135;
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

    private static byte[] removeEmulationPrevention(byte[] data, int start, int end) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(end - start);
        int zeros = 0;
        for (int i = start; i < end; i++) {
            int b = data[i] & 0xFF;
            if (zeros >= 2 && b == 3) {
                zeros = 0;
                continue;
            }
            out.write(b);
            zeros = (b == 0) ? zeros + 1 : 0;
        }
        return out.toByteArray();
    }

    private static byte[] addEmulationPrevention(byte[] rbsp) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(rbsp.length + 8);
        int zeros = 0;
        for (byte raw : rbsp) {
            int b = raw & 0xFF;
            if (zeros >= 2 && b <= 3) {
                out.write(3);
                zeros = 0;
            }
            out.write(b);
            zeros = (b == 0) ? zeros + 1 : 0;
        }
        return out.toByteArray();
    }

    private static final class BitReader {
        private final byte[] data;
        private int bitPos;

        BitReader(byte[] data) {
            this.data = data;
        }

        int readBit() {
            int byteIdx = bitPos >>> 3;
            if (byteIdx >= data.length) throw new IllegalStateException("SPS truncated");
            int shift = 7 - (bitPos & 7);
            bitPos++;
            return (data[byteIdx] >>> shift) & 1;
        }

        int readBits(int n) {
            int v = 0;
            for (int i = 0; i < n; i++) v = (v << 1) | readBit();
            return v;
        }

        int readUe() {
            int zeros = 0;
            while (readBit() == 0) {
                zeros++;
                if (zeros > 31) throw new IllegalStateException("SPS ue overflow");
            }
            if (zeros == 0) return 0;
            return ((1 << zeros) - 1) + readBits(zeros);
        }

        int readSe() {
            int ue = readUe();
            int mag = (ue + 1) >>> 1;
            return (ue & 1) == 0 ? -mag : mag;
        }

        int copyBits(BitWriter w, int n) {
            int v = readBits(n);
            w.writeBits(v, n);
            return v;
        }

        int copyUe(BitWriter w) {
            int v = readUe();
            w.writeUe(v);
            return v;
        }

        int copySe(BitWriter w) {
            int v = readSe();
            w.writeSe(v);
            return v;
        }
    }

    private static final class BitWriter {
        private byte[] buf = new byte[64];
        private int bitPos;

        void writeBit(int bit) {
            int byteIdx = bitPos >>> 3;
            if (byteIdx >= buf.length) buf = Arrays.copyOf(buf, buf.length * 2);
            if ((bit & 1) != 0) {
                int shift = 7 - (bitPos & 7);
                buf[byteIdx] |= (byte) (1 << shift);
            }
            bitPos++;
        }

        void writeBits(int val, int n) {
            for (int i = n - 1; i >= 0; i--) writeBit((val >>> i) & 1);
        }

        void writeUe(int val) {
            int codeNum = val + 1;
            int bits = 32 - Integer.numberOfLeadingZeros(codeNum);
            for (int i = 0; i < bits - 1; i++) writeBit(0);
            writeBits(codeNum, bits);
        }

        void writeSe(int val) {
            int codeNum = val <= 0 ? (-2 * val) : (2 * val - 1);
            writeUe(codeNum);
        }

        void alignZero() {
            while ((bitPos & 7) != 0) writeBit(0);
        }

        byte[] toByteArray() {
            return Arrays.copyOf(buf, (bitPos + 7) >>> 3);
        }
    }
}
