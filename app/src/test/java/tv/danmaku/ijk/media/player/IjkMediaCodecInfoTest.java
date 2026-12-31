package tv.danmaku.ijk.media.player;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class IjkMediaCodecInfoTest {

    @Test
    public void codec2HardwareDecoderRanksAboveSelectionGate() {
        // The rank < 600 gate in IjkMediaPlayer rejected every Codec2
        // decoder before this; c2.mtk.* is the TCL/MediaTek TV shape.
        assertTrue(IjkMediaCodecInfo.rankForName("c2.mtk.avc.decoder") >= 600);
        assertTrue(IjkMediaCodecInfo.rankForName("c2.qti.avc.decoder") >= 600);
        assertTrue(IjkMediaCodecInfo.rankForName("C2.MTK.HEVC.DECODER") >= 600);
    }

    @Test
    public void codec2SoftwareDecoderStaysBelowSelectionGate() {
        assertEquals(IjkMediaCodecInfo.RANK_SOFTWARE,
                IjkMediaCodecInfo.rankForName("c2.android.avc.decoder"));
        assertEquals(IjkMediaCodecInfo.RANK_SOFTWARE,
                IjkMediaCodecInfo.rankForName("c2.google.h264.decoder"));
    }

    @Test
    public void secureDecoderIsNotSelectedForClearContent() {
        assertEquals(IjkMediaCodecInfo.RANK_SECURE,
                IjkMediaCodecInfo.rankForName("c2.mtk.avc.decoder.secure"));
        assertEquals(IjkMediaCodecInfo.RANK_SECURE,
                IjkMediaCodecInfo.rankForName("OMX.qcom.video.decoder.avc.secure"));
    }

    @Test
    public void knownTableMatchesCaseInsensitivelyAndWinsOverPrefixes() {
        assertEquals(800, IjkMediaCodecInfo.rankForName("omx.QCOM.video.decoder.AVC"));
        // Tabled software entry must not be promoted by the omx.* rules.
        assertEquals(IjkMediaCodecInfo.RANK_SOFTWARE,
                IjkMediaCodecInfo.rankForName("OMX.SEC.avc.sw.dec"));
        assertEquals(0, IjkMediaCodecInfo.rankForName("OMX.ittiam.video.decoder.avc"));
    }

    @Test
    public void legacyOmxRulesUnchanged() {
        assertEquals(800, IjkMediaCodecInfo.rankForName("OMX.MTK.VIDEO.DECODER.AVC"));
        assertEquals(IjkMediaCodecInfo.RANK_SOFTWARE,
                IjkMediaCodecInfo.rankForName("OMX.google.h264.decoder"));
        assertEquals(-1, IjkMediaCodecInfo.rankForName("OMX.vendor.unknown.decoder"));
        assertEquals(IjkMediaCodecInfo.RANK_NON_STANDARD,
                IjkMediaCodecInfo.rankForName("some.random.decoder"));
    }

    @Test
    public void sizeSupportRejectsCodecBelowStreamSize() {
        assertTrue(IjkMediaCodecInfo.supportsSize(3840, 2160, 3840, 2160));
        assertTrue(IjkMediaCodecInfo.supportsSize(0, 0, 3840, 2160));
        assertTrue(IjkMediaCodecInfo.supportsSize(1920, 1080, 0, 0));
        assertFalse(IjkMediaCodecInfo.supportsSize(1920, 1080, 3840, 2160));
        assertFalse(IjkMediaCodecInfo.supportsSize(3840, 1080, 3840, 2160));
    }
}
