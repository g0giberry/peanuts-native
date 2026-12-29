// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.cast;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import dev.peanuts.tv.TvH264Csd;
import dev.peanuts.tv.TvReceiverPolicy;

/**
 * Cross-side golden JVM tests validating exact byte compatibility between handheld
 * ({@link CastProtocol}, {@link H264SpsPatcher}, {@link TvCastTxt}) and TV receiver
 * ({@link TvReceiverPolicy}, {@link TvH264Csd}).
 */
public final class CastProtocolGoldenJvmTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    private static void eq(Object a, Object b, String msg) {
        if (a == null ? b != null : !a.equals(b)) {
            throw new AssertionError(msg + ": expected=" + b + " got=" + a);
        }
    }

    public static void main(String[] args) {
        // Shared magics & header sizes
        eq(CastProtocol.PROTOCOL_VERSION, TvReceiverPolicy.PROTOCOL_VERSION, "protocol version");
        eq(CastProtocol.MAGIC_DATA, TvReceiverPolicy.MAGIC_DATA, "PNTV magic");
        eq(CastProtocol.DATA_HEADER_BYTES, TvReceiverPolicy.DATA_HEADER_BYTES, "PNTV header bytes");
        eq(CastProtocol.MAGIC_IDR, TvReceiverPolicy.MAGIC_IDR, "PNID magic");
        eq(CastProtocol.MAGIC_DISCONNECT, TvReceiverPolicy.MAGIC_DISCONNECT, "PNDC magic");
        eq(CastProtocol.MAGIC_REFRESH, TvReceiverPolicy.MAGIC_REFRESH, "PNRF magic");
        eq(CastProtocol.REFRESH_PACKET_BYTES, TvReceiverPolicy.REFRESH_PACKET_BYTES, "PNRF bytes");
        eq(CastProtocol.MAGIC_AUDIO, TvReceiverPolicy.MAGIC_AUDIO, "PNAU magic");
        eq(CastProtocol.AUDIO_HEADER_BYTES, TvReceiverPolicy.AUDIO_HEADER_BYTES, "PNAU header bytes");
        eq(CastProtocol.MAGIC_HELLO, TvReceiverPolicy.MAGIC_HELLO, "PNHE magic");
        eq(CastProtocol.HELLO_PACKET_BYTES, TvReceiverPolicy.HELLO_PACKET_BYTES, "PNHE bytes");
        eq(CastProtocol.MAGIC_HELLO_OK, TvReceiverPolicy.MAGIC_HELLO_OK, "PNOK magic");
        eq(CastProtocol.HELLO_OK_PACKET_BYTES, TvReceiverPolicy.HELLO_OK_PACKET_BYTES, "PNOK bytes");
        eq(CastProtocol.MAGIC_PREWARM, TvReceiverPolicy.MAGIC_PREWARM, "PNPR magic");
        eq(CastProtocol.PREWARM_HEADER_BYTES, TvReceiverPolicy.PREWARM_HEADER_BYTES, "PNPR header bytes");
        eq(CastProtocol.HELLO_FLAG_PROBE, TvReceiverPolicy.HELLO_FLAG_PROBE, "PNHE probe flag");
        eq(CastProtocol.MAGIC_STATS, TvReceiverPolicy.MAGIC_STATS, "PNST magic");
        eq(CastProtocol.STATS_HEADER_BYTES, TvReceiverPolicy.STATS_HEADER_BYTES, "PNST header bytes");
        eq(CastProtocol.STATS_FLAG_REQUEST, TvReceiverPolicy.STATS_FLAG_REQUEST, "PNST req flag");
        eq(CastProtocol.STATS_FLAG_RESPONSE, TvReceiverPolicy.STATS_FLAG_RESPONSE, "PNST resp flag");
        eq(CastProtocol.STATS_FLAG_TRACE_REQ, TvReceiverPolicy.STATS_FLAG_TRACE_REQ, "PNST trace req flag");
        eq(CastProtocol.STATS_FLAG_TRACE_RESP, TvReceiverPolicy.STATS_FLAG_TRACE_RESP, "PNST trace resp flag");
        eq(CastProtocol.STATS_TRACE_REQ_BYTES, TvReceiverPolicy.STATS_TRACE_REQ_BYTES, "PNST trace req bytes");
        eq(CastProtocol.STATS_TRACE_RESP_HEADER_BYTES, TvReceiverPolicy.STATS_TRACE_RESP_HEADER_BYTES, "PNST trace resp hdr");
        eq(CastProtocol.STATS_TRACE_CHUNK_MAX_BYTES, TvReceiverPolicy.STATS_TRACE_CHUNK_MAX_BYTES, "PNST trace chunk max");
        eq(CastProtocol.STATS_MAX_PAYLOAD_BYTES, TvReceiverPolicy.STATS_MAX_PAYLOAD_BYTES, "PNST max payload");

        // PNHE handheld -> TV
        long sid = 0x1122334455667788L;
        byte[] hello = CastProtocol.encodeHello(CastProtocol.PROTOCOL_VERSION, 1, sid);
        eq(hello.length, TvReceiverPolicy.HELLO_PACKET_BYTES, "PNHE encoded length");
        TvReceiverPolicy.HelloPacket tvHello = TvReceiverPolicy.decodeHello(hello, hello.length);
        check(tvHello != null, "TV decodes PNHE");
        eq(tvHello.version, 1, "PNHE version");
        eq(tvHello.flags, 1, "PNHE flags");
        eq(tvHello.sessionId, sid, "PNHE sessionId");
        eq(TvReceiverPolicy.decodeHello(hello, 8), null, "short PNHE rejected");

        // PNOK TV -> handheld (OK, BUSY, VERSION_MISMATCH)
        for (int status : new int[] {
                TvReceiverPolicy.HELLO_STATUS_OK,
                TvReceiverPolicy.HELLO_STATUS_BUSY,
                TvReceiverPolicy.HELLO_STATUS_VERSION_MISMATCH}) {
            byte[] ok = TvReceiverPolicy.encodeHelloOk(1, status, sid, 16_683_333L);
            eq(ok.length, CastProtocol.HELLO_OK_PACKET_BYTES, "PNOK encoded length");
            CastProtocol.HelloOkPacket hhOk = CastProtocol.decodeHelloOk(ok, ok.length);
            check(hhOk != null, "handheld decodes PNOK status=" + status);
            eq(hhOk.tvVersion, 1, "PNOK tvVersion");
            eq(hhOk.status, status, "PNOK status");
            eq(hhOk.sessionId, sid, "PNOK sessionId");
            eq(hhOk.refreshPeriodNs, 16_683_333L, "PNOK refreshNs");
        }
        eq(CastProtocol.decodeHelloOk(new byte[10], 10), null, "short PNOK rejected");

        // PNPR handheld -> TV (progress, starting sentinel, UTF-8 truncation)
        byte[] pr = CastProtocol.encodePrewarm(1234, 22124, "Mario Kart 8 Deluxe");
        TvReceiverPolicy.PrewarmPacket tvPr = TvReceiverPolicy.decodePrewarm(pr, pr.length);
        check(tvPr != null, "TV decodes PNPR");
        eq(tvPr.done, 1234, "PNPR done");
        eq(tvPr.total, 22124, "PNPR total");
        eq(tvPr.title, "Mario Kart 8 Deluxe", "PNPR title");

        byte[] prStart = CastProtocol.encodePrewarm(0, 0, "Metroid Dread");
        TvReceiverPolicy.PrewarmPacket tvStart = TvReceiverPolicy.decodePrewarm(prStart, prStart.length);
        check(tvStart != null && tvStart.total == 0 && "Metroid Dread".equals(tvStart.title), "PNPR starting sentinel");

        StringBuilder longUtf8 = new StringBuilder();
        for (int i = 0; i < 40; i++) longUtf8.append("é"); // 80 bytes? No, 55 * 2 = 110 bytes > 96 max
        for (int i = 0; i < 15; i++) longUtf8.append("é");
        byte[] prLong = CastProtocol.encodePrewarm(5, 10, longUtf8.toString());
        TvReceiverPolicy.PrewarmPacket tvLong = TvReceiverPolicy.decodePrewarm(prLong, prLong.length);
        check(tvLong != null, "TV decodes truncated UTF-8 PNPR");
        check(tvLong.title.getBytes(StandardCharsets.UTF_8).length <= CastProtocol.PREWARM_NAME_MAX_BYTES,
                "PNPR title <= 96 bytes");
        eq(tvLong.title.getBytes(StandardCharsets.UTF_8).length % 2, 0, "PNPR UTF-8 boundary intact");

        // PNRF TV -> handheld
        byte[] rf = TvReceiverPolicy.encodeRefreshPacket(16_683_333L);
        eq(CastProtocol.decodeRefreshPacket(rf, rf.length), 16_683_333L, "PNRF cross-side");

        // PNDC / PNID
        byte[] dc = CastProtocol.encodeControlPacket(CastProtocol.MAGIC_DISCONNECT);
        check(TvReceiverPolicy.isControlMagic(dc, dc.length, TvReceiverPolicy.MAGIC_DISCONNECT), "PNDC cross-side");
        byte[] idr = TvReceiverPolicy.encodeControlPacket(TvReceiverPolicy.MAGIC_IDR);
        check(CastProtocol.isControlMagic(idr, idr.length, TvReceiverPolicy.MAGIC_IDR), "PNID cross-side");

        // PNHE probe flag cross-side
        byte[] probeHello = CastProtocol.encodeHello(CastProtocol.PROTOCOL_VERSION, CastProtocol.HELLO_FLAG_PROBE, sid);
        TvReceiverPolicy.HelloPacket tvProbe = TvReceiverPolicy.decodeHello(probeHello, probeHello.length);
        check(tvProbe != null && (tvProbe.flags & TvReceiverPolicy.HELLO_FLAG_PROBE) != 0, "PNHE probe flag decoded");

        // PNST request handheld -> TV
        long nonce = 0x0102030405060708L;
        byte[] stReq = CastProtocol.encodeStatsRequest(nonce);
        eq(stReq.length, TvReceiverPolicy.STATS_HEADER_BYTES, "PNST request length");
        TvReceiverPolicy.StatsPacket tvReq = TvReceiverPolicy.decodeStatsRequest(stReq, stReq.length);
        check(tvReq != null, "TV decodes PNST request");
        eq(tvReq.flags, TvReceiverPolicy.STATS_FLAG_REQUEST, "PNST request flags");
        eq(tvReq.nonce, nonce, "PNST request nonce");
        eq(TvReceiverPolicy.decodeStatsRequest(stReq, 8), null, "short PNST request rejected");

        // PNST response TV -> handheld
        String sampleJson = "{\"tv_build\":\"v0.2.2.1\",\"protocol_v\":1,\"decoder\":\"OMX.Nvidia.h264.decode\",\"decoder_hw\":true}";
        byte[] stResp = TvReceiverPolicy.encodeStatsResponse(nonce, sampleJson);
        CastProtocol.StatsPacket hhResp = CastProtocol.decodeStatsResponse(stResp, stResp.length);
        check(hhResp != null, "handheld decodes PNST response");
        eq(hhResp.flags, CastProtocol.STATS_FLAG_RESPONSE, "PNST response flags");
        eq(hhResp.nonce, nonce, "PNST response nonce");
        eq(hhResp.jsonPayload, sampleJson, "PNST response json round-trip");
        eq(CastProtocol.decodeStatsRequest(stResp, stResp.length), null, "PNST response rejected as request");
        eq(CastProtocol.decodeStatsResponse(stReq, stReq.length), null, "PNST request rejected as response");

        // PNST UTF-8 truncation <= STATS_MAX_PAYLOAD_BYTES
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 700; i++) huge.append("é"); // 1400 bytes > 1100
        byte[] stHuge = TvReceiverPolicy.encodeStatsResponse(nonce, huge.toString());
        CastProtocol.StatsPacket hhHuge = CastProtocol.decodeStatsResponse(stHuge, stHuge.length);
        check(hhHuge != null, "truncated PNST response decodes");
        int hugeBytes = hhHuge.jsonPayload.getBytes(StandardCharsets.UTF_8).length;
        check(hugeBytes <= CastProtocol.STATS_MAX_PAYLOAD_BYTES, "PNST payload truncated <= max");
        eq(hugeBytes % 2, 0, "PNST UTF-8 boundary preserved");

        // PNST paged trace cross-side round-trip (gzip -> multi-page split -> encode/decode -> reassemble -> gunzip)
        long tNonce = 0x123456789ABCDEF0L;
        byte[] trReq = CastProtocol.encodeStatsTraceRequest(tNonce, 42, 3);
        eq(trReq.length, TvReceiverPolicy.STATS_TRACE_REQ_BYTES, "PNST trace req length");
        TvReceiverPolicy.StatsTraceReq tvTrReq = TvReceiverPolicy.decodeStatsTraceRequest(trReq, trReq.length);
        check(tvTrReq != null, "TV decodes PNST trace req");
        eq(tvTrReq.nonce, tNonce, "PNST trace req nonce");
        eq(tvTrReq.snapshotId, 42, "PNST trace req snapshotId");
        eq(tvTrReq.pageIdx, 3, "PNST trace req pageIdx");
        eq(TvReceiverPolicy.decodeStatsTraceRequest(stReq, stReq.length), null, "plain PNST req rejected as trace req");
        eq(TvReceiverPolicy.decodeStatsRequest(trReq, trReq.length), null, "trace req rejected as plain PNST req");

        // Build high-entropy pseudo-random text so gzip produces multiple chunks (> 1080 B)
        StringBuilder traceSb = new StringBuilder("{\"samples\":[");
        long prng = 0x9E3779B97F4A7C15L;
        for (int i = 0; i < 320; i++) {
            prng ^= (prng << 13);
            prng ^= (prng >>> 7);
            prng ^= (prng << 17);
            if (i > 0) traceSb.append(',');
            traceSb.append('[').append(i).append(',').append(Long.toHexString(prng)).append(']');
        }
        traceSb.append("]}");
        String rawTrace = traceSb.toString();
        byte[] gzTrace = TvReceiverPolicy.gzipUtf8(rawTrace);
        byte[][] tvPages = TvReceiverPolicy.splitTracePages(gzTrace);
        check(tvPages.length >= 2, "trace spans >= 2 pages: got " + tvPages.length);
        byte[][] hhPages = new byte[tvPages.length][];
        for (int i = 0; i < tvPages.length; i++) {
            byte[] pkt = TvReceiverPolicy.encodeStatsTracePage(tNonce + i, 42, i, tvPages.length, tvPages[i]);
            CastProtocol.StatsTracePage dec = CastProtocol.decodeStatsTracePage(pkt, pkt.length);
            check(dec != null, "handheld decodes trace page " + i);
            eq(dec.nonce, tNonce + i, "trace page nonce " + i);
            eq(dec.snapshotId, 42, "trace page snapshotId " + i);
            eq(dec.pageIdx, i, "trace page idx " + i);
            eq(dec.pageCount, tvPages.length, "trace page count " + i);
            hhPages[i] = dec.data;
        }
        byte[] reassembled = CastProtocol.reassembleTracePages(hhPages);
        check(reassembled != null, "trace reassembled");
        eq(CastProtocol.gunzipUtf8(reassembled, CastProtocol.STATS_TRACE_MAX_RAW_BYTES), rawTrace, "trace gzip round-trip");

        // Empty pageCount=0 response & malformed rejections
        byte[] emptyResp = TvReceiverPolicy.encodeStatsTracePage(tNonce, 0, 0, 0, null);
        CastProtocol.StatsTracePage decEmpty = CastProtocol.decodeStatsTracePage(emptyResp, emptyResp.length);
        check(decEmpty != null && decEmpty.pageCount == 0 && decEmpty.data.length == 0, "empty trace resp decoded");
        byte[] badIdx = Arrays.copyOf(emptyResp, emptyResp.length);
        badIdx[21] = 1; // pageIdx=1 with pageCount=0
        eq(CastProtocol.decodeStatsTracePage(badIdx, badIdx.length), null, "pageIdx>=pageCount rejected");
        eq(CastProtocol.reassembleTracePages(new byte[][] { new byte[] {1}, null }), null, "missing page returns null");
        eq(CastProtocol.gunzipUtf8(gzTrace, 64), "", "oversized gunzip rejected");
        eq(CastProtocol.gunzipUtf8(new byte[] {1, 2, 3, 4}, 1024), "", "corrupt gzip rejected");

        // H264SpsPatcher + TvH264Csd tests
        testSpsPatcherAndCsd();

        // 0.1.5: HELLO_FLAG_AUTO_720P cross-side match + round-trip
        eq(CastProtocol.HELLO_FLAG_AUTO_720P, TvReceiverPolicy.HELLO_FLAG_AUTO_720P, "HELLO_FLAG_AUTO_720P match");
        eq(CastProtocol.HELLO_FLAG_AUTO_720P, 4, "HELLO_FLAG_AUTO_720P value");
        byte[] helloAuto = CastProtocol.encodeHello(CastProtocol.PROTOCOL_VERSION, CastProtocol.HELLO_FLAG_AUTO_720P, 0x123456789ABCDEF0L);
        TvReceiverPolicy.HelloPacket decAuto = TvReceiverPolicy.decodeHello(helloAuto, helloAuto.length);
        check(decAuto != null && (decAuto.flags & TvReceiverPolicy.HELLO_FLAG_AUTO_720P) != 0, "auto720p flag round-trip");

        // 0.1.5: worst-case flat PNST JSON budget check (<= 1100 bytes)
        String worstPnst = "{"
                + "\"tv_build\":\"v0.2.3.5 (feat/tv-cast@0123456789ab)\","
                + "\"protocol_v\":1,"
                + "\"tv_soc\":\"Changhong Android TV 4K Box / realtek-rtd284x-rev2 (API 28)\","
                + "\"tv_abi\":\"armeabi-v7a\","
                + "\"tv_gpu\":\"Mali-G31 MP2 (ES3.2, pt=1) 1.5GB\","
                + "\"tv_net\":\"wifi(2.4GHz/72M/-71dBm/n)\","
                + "\"tv_display\":\"TV Native (1280x720 @ 60.00 Hz)\","
                + "\"decoder\":\"OMX.amlogic.avc.decoder.awesome.secure\","
                + "\"decoder_hw\":true,\"tv_low_latency\":true,\"tv_op_rate\":32767,\"tv_vh\":true,\"tv_1080p60\":true,"
                + "\"tv_color\":\"std=1 rng=2 xfer=3\",\"tv_fps\":59.9,\"decode_ms\":12.34,\"drops\":99999,\"net_drops\":99999,\"dec_drops\":99999,"
                + "\"tv_pacer\":\"state=streaming preset=smooth cush=30ms step=2 sup=12345 slip=12345 mbps=40.0 idr=9999 cad=99.9% p95=33.4ms reanch=12\","
                + "\"audio_underruns\":99999,"
                + "\"tv_audio\":\"perf=0 buf=128 adrop=99999 atrim=99999 under=99999\","
                + "\"tv_last_error\":\"decoder init failed (opRate=32767)\""
                + "}";
        int worstBytes = worstPnst.getBytes(StandardCharsets.UTF_8).length;
        check(worstBytes <= CastProtocol.STATS_MAX_PAYLOAD_BYTES,
                "worst-case PNST exceeds 1100B budget: " + worstBytes);
        byte[] pnstPkt = TvReceiverPolicy.encodeStatsResponse(0xCAFEBABEL, worstPnst);
        CastProtocol.StatsPacket decPnst = CastProtocol.decodeStatsResponse(pnstPkt, pnstPkt.length);
        check(decPnst != null && worstPnst.equals(decPnst.jsonPayload), "worst-case PNST round-trip");

        System.out.println("ok");
    }

    private static void testSpsPatcherAndCsd() {
        // Real High-profile (100) 1920x1080 SPS without VUI + PPS
        byte[] spsNoVui = new byte[] {
                0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x2A,
                (byte) 0xAC, (byte) 0xD9, 0x40, 0x78, 0x02, 0x27, (byte) 0xE5, (byte) 0x84,
                0x00, 0x00, 0x03, 0x00, 0x04, 0x00, 0x00, 0x03,
                0x00, (byte) 0xF0, 0x3C, 0x60, (byte) 0xC6, 0x58
        };
        byte[] pps = new byte[] {
                0x00, 0x00, 0x00, 0x01, 0x68, (byte) 0xEB, (byte) 0xE3, (byte) 0xCB, 0x22, (byte) 0xC0
        };
        byte[] combo = concat(spsNoVui, pps);
        byte[] patched = H264SpsPatcher.patchAnnexB(combo);
        H264SpsPatcher.SpsInfo info = H264SpsPatcher.inspectSps(patched);
        check(info.found, "patched SPS found");
        check(info.hasVui, "patched SPS has VUI");
        check(!info.fullRange, "patched SPS limited range");
        eq(info.colorPrimaries, 1, "patched SPS BT.709 primaries");
        eq(info.transferCharacteristics, 1, "patched SPS BT.709 transfer");
        eq(info.matrixCoefficients, 1, "patched SPS BT.709 matrix");
        check(info.hasBitstreamRestriction, "patched SPS has bitstream restriction");
        eq(info.maxNumReorderFrames, 0, "patched SPS reorder=0");
        check(info.maxDecFrameBuffering >= 1, "patched SPS decBuf >= 1");

        // TvH264Csd extracts SPS as csd-0 and preserves PPS bit-for-bit as csd-1
        TvH264Csd csd = TvH264Csd.extract(patched);
        check(csd != null && csd.csd0 != null && csd.csd1 != null, "TvH264Csd extracted both");
        check(Arrays.equals(csd.csd1, pps), "PPS preserved bit-for-bit");

        // Patching an already-patched SPS keeps reorder=0 and BT.709 idempotently
        byte[] twice = H264SpsPatcher.patchAnnexB(patched);
        H264SpsPatcher.SpsInfo info2 = H264SpsPatcher.inspectSps(twice);
        eq(info2.maxNumReorderFrames, 0, "idempotent reorder=0");
        eq(info2.colorPrimaries, 1, "idempotent BT.709");

        // Synthesize a minimal High-profile SPS WITH existing VUI having max_num_reorder_frames=4
        byte[] badSps = buildHighSpsWithReorder(4);
        H264SpsPatcher.SpsInfo before = H264SpsPatcher.inspectSps(badSps);
        check(before.found && before.hasBitstreamRestriction, "synthetic SPS parsed");
        eq(before.maxNumReorderFrames, 4, "synthetic SPS starts with reorder=4");
        byte[] fixed = H264SpsPatcher.patchAnnexB(badSps);
        H264SpsPatcher.SpsInfo after = H264SpsPatcher.inspectSps(fixed);
        eq(after.maxNumReorderFrames, 0, "synthetic SPS patched to reorder=0");
        eq(after.colorPrimaries, 1, "synthetic SPS patched to BT.709");

        // Malformed input returns original reference safely
        byte[] garbage = new byte[] {0x00, 0x00, 0x01, 0x67, (byte) 0xFF};
        check(H264SpsPatcher.patchAnnexB(garbage) == garbage, "malformed SPS returns original");
    }

    private static byte[] buildHighSpsWithReorder(int reorder) {
        StringBuilder bits = new StringBuilder();
        bits.append("01100100"); // profile_idc = 100 (High)
        bits.append("00000000"); // constraint flags
        bits.append("00101010"); // level_idc = 42
        appendUe(bits, 0);       // sps_id
        appendUe(bits, 1);       // chroma_format_idc = 4:2:0
        appendUe(bits, 0);       // bit_depth_luma_minus8
        appendUe(bits, 0);       // bit_depth_chroma_minus8
        bits.append('0');        // qpprime_y_zero_transform_bypass_flag
        bits.append('0');        // seq_scaling_matrix_present_flag
        appendUe(bits, 0);       // log2_max_frame_num_minus4
        appendUe(bits, 0);       // pic_order_cnt_type
        appendUe(bits, 0);       // log2_max_pic_order_cnt_lsb_minus4
        appendUe(bits, 4);       // max_num_ref_frames
        bits.append('0');        // gaps_in_frame_num_value_allowed_flag
        appendUe(bits, 119);     // pic_width_in_mbs_minus1 (1920)
        appendUe(bits, 67);      // pic_height_in_map_units_minus1 (1088)
        bits.append('1');        // frame_mbs_only_flag
        bits.append('1');        // direct_8x8_inference_flag
        bits.append('0');        // frame_cropping_flag
        bits.append('1');        // vui_parameters_present_flag
        bits.append('0');        // aspect_ratio_info_present_flag
        bits.append('0');        // overscan_info_present_flag
        bits.append('1');        // video_signal_type_present_flag
        bits.append("101");      // video_format = 5
        bits.append('1');        // video_full_range_flag = 1 (wrong full range)
        bits.append('1');        // colour_description_present_flag
        bits.append("00000010"); // primaries = 2 (unspecified)
        bits.append("00000010"); // transfer = 2
        bits.append("00000010"); // matrix = 2
        bits.append('0');        // chroma_loc_info_present_flag
        bits.append('0');        // timing_info_present_flag
        bits.append('0');        // nal_hrd_parameters_present_flag
        bits.append('0');        // vcl_hrd_parameters_present_flag
        bits.append('0');        // pic_struct_present_flag
        bits.append('1');        // bitstream_restriction_flag
        bits.append('1');        // motion_vectors_over_pic_boundaries_flag
        appendUe(bits, 0);
        appendUe(bits, 0);
        appendUe(bits, 11);
        appendUe(bits, 11);
        appendUe(bits, reorder); // max_num_reorder_frames
        appendUe(bits, 4);       // max_dec_frame_buffering
        bits.append('1');        // rbsp_stop_one_bit
        while (bits.length() % 8 != 0) bits.append('0');
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0); out.write(0); out.write(0); out.write(1); out.write(0x67);
        int zeros = 0;
        for (int i = 0; i < bits.length(); i += 8) {
            int b = Integer.parseInt(bits.substring(i, i + 8), 2);
            if (zeros >= 2 && b <= 3) { out.write(3); zeros = 0; }
            out.write(b);
            zeros = (b == 0) ? zeros + 1 : 0;
        }
        return out.toByteArray();
    }

    private static void appendUe(StringBuilder sb, int val) {
        int codeNum = val + 1;
        String bin = Integer.toBinaryString(codeNum);
        for (int i = 0; i < bin.length() - 1; i++) sb.append('0');
        sb.append(bin);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
