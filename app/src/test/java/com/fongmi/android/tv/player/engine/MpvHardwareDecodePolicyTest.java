package com.fongmi.android.tv.player.engine;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class MpvHardwareDecodePolicyTest {

    @Test
    public void hardwareModeDisablesAutomaticSoftwareFallback() {
        assertEquals("hwdec-software-fallback",
                MpvPlayerEngine.HWDEC_SOFTWARE_FALLBACK_OPTION);
        assertEquals("no", MpvPlayerEngine.hardwareDecodeSoftwareFallbackOption(PlayerEngine.HARD));
    }

    @Test
    public void gpuOutputUsesCopyDecodeNotEmbedOnlyDecoder() {
        assertEquals("mediacodec-copy", MpvPlayerEngine.resolveHwdecOption(
                false, PlayerEngine.HARD, false, "mediacodec,mediacodec-copy"));
        assertEquals("mediacodec-copy", MpvPlayerEngine.resolveHwdecOption(
                false, PlayerEngine.HARD, false, "mediacodec"));
        assertEquals("mediacodec-copy", MpvPlayerEngine.resolveHwdecOption(
                false, PlayerEngine.HARD, false, "mediacodec-copy"));
        assertEquals("mediacodec-copy", MpvPlayerEngine.resolveHwdecOption(
                false, PlayerEngine.HARD, false, ""));
    }

    @Test
    public void surfaceDirectAndSoftwareAndFelKeepTheirChains() {
        assertEquals("mediacodec", MpvPlayerEngine.resolveHwdecOption(
                true, PlayerEngine.HARD, false, "mediacodec-copy"));
        assertEquals("no", MpvPlayerEngine.resolveHwdecOption(
                false, PlayerEngine.SOFT, false, "mediacodec,mediacodec-copy"));
        assertEquals("mediacodec,mediacodec-copy",
                MpvPlayerEngine.resolveHwdecOption(
                        false, PlayerEngine.HARD, true, "mediacodec,mediacodec-copy"));
    }

    @Test
    public void explicitSoftwareModeAllowsSoftwareDecoder() {
        assertEquals("yes", MpvPlayerEngine.hardwareDecodeSoftwareFallbackOption(PlayerEngine.SOFT));
    }
}
