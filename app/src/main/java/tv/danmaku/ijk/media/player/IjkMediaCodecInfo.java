package tv.danmaku.ijk.media.player;

import android.annotation.TargetApi;
import android.os.Build;
import android.media.MediaCodecInfo;
import android.text.TextUtils;
import android.util.Log;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import okhttp3.internal.http2.Http2;

/* loaded from: classes3.dex */
public class IjkMediaCodecInfo {
    public static final int RANK_ACCEPTABLE = 700;
    public static final int RANK_LAST_CHANCE = 600;
    public static final int RANK_MAX = 1000;
    public static final int RANK_NON_STANDARD = 100;
    public static final int RANK_NO_SENSE = 0;
    public static final int RANK_SECURE = 300;
    public static final int RANK_SOFTWARE = 200;
    public static final int RANK_TESTED = 800;
    private static final String TAG = "IjkMediaCodecInfo";
    private static Map<String, Integer> sKnownCodecList;
    public MediaCodecInfo mCodecInfo;
    public String mMimeType;
    public int mRank = 0;

    private static synchronized Map<String, Integer> getKnownCodecList() {
        Map<String, Integer> map = sKnownCodecList;
        if (map != null) {
            return map;
        }
        TreeMap treeMap = new TreeMap(String.CASE_INSENSITIVE_ORDER);
        sKnownCodecList = treeMap;
        treeMap.put("OMX.Nvidia.h264.decode", 800);
        sKnownCodecList.put("OMX.Nvidia.h264.decode.secure", Integer.valueOf(RANK_SECURE));
        sKnownCodecList.put("OMX.Intel.hw_vd.h264", Integer.valueOf(IMediaPlayer.MEDIA_INFO_NOT_SEEKABLE));
        sKnownCodecList.put("OMX.Intel.VideoDecoder.AVC", 800);
        sKnownCodecList.put("OMX.qcom.video.decoder.avc", 800);
        sKnownCodecList.put("OMX.qcom.video.decoder.avc.secure", Integer.valueOf(RANK_SECURE));
        sKnownCodecList.put("OMX.qcom.video.decoder.avc.low_latency", Integer.valueOf(RANK_MAX));
        sKnownCodecList.put("OMX.qcom.video.decoder.hevc", 800);
        sKnownCodecList.put("OMX.qcom.video.decoder.hevc.secure", Integer.valueOf(RANK_SECURE));
        sKnownCodecList.put("OMX.qcom.video.decoder.hevc.low_latency", Integer.valueOf(RANK_MAX));
        sKnownCodecList.put("OMX.qcom.video.decoder.vp9", 800);
        sKnownCodecList.put("OMX.qcom.video.decoder.vp9.secure", Integer.valueOf(RANK_SECURE));
        sKnownCodecList.put("OMX.qcom.video.decoder.vp9.low_latency", Integer.valueOf(RANK_MAX));
        sKnownCodecList.put("OMX.ittiam.video.decoder.avc", 0);
        sKnownCodecList.put("OMX.SEC.avc.dec", 800);
        sKnownCodecList.put("OMX.SEC.AVC.Decoder", 799);
        sKnownCodecList.put("OMX.SEC.avcdec", 798);
        sKnownCodecList.put("OMX.SEC.avc.sw.dec", 200);
        sKnownCodecList.put("OMX.Exynos.avc.dec", 800);
        sKnownCodecList.put("OMX.Exynos.AVC.Decoder", 799);
        sKnownCodecList.put("OMX.k3.video.decoder.avc", 800);
        sKnownCodecList.put("OMX.IMG.MSVDX.Decoder.AVC", 800);
        sKnownCodecList.put("OMX.TI.DUCATI1.VIDEO.DECODER", 800);
        sKnownCodecList.put("OMX.rk.video_decoder.avc", 800);
        sKnownCodecList.put("OMX.amlogic.avc.decoder.awesome", 800);
        sKnownCodecList.put("OMX.amlogic.avs.decoder.awesome", 800);
        sKnownCodecList.put("OMX.amlogic.avs2.decoder.awesome", 800);
        sKnownCodecList.put("OMX.MARVELL.VIDEO.HW.CODA7542DECODER", 800);
        sKnownCodecList.put("OMX.MARVELL.VIDEO.H264DECODER", 200);
        sKnownCodecList.put("OMX.sprd.h264.decoder", 800);
        sKnownCodecList.put("OMX.sprd.soft.h264.decoder", 200);
        return sKnownCodecList;
    }

    public static String getLevelName(int i8) {
        if (i8 == 1) {
            return "1";
        }
        if (i8 == 2) {
            return "1b";
        }
        switch (i8) {
            case 4:
                return "11";
            case 8:
                return "12";
            case 16:
                return "13";
            case 32:
                return "2";
            case 64:
                return "21";
            case 128:
                return "22";
            case 256:
                return "3";
            case IjkMediaMeta.FF_PROFILE_H264_CONSTRAINED /* 512 */:
                return "31";
            case 1024:
                return "32";
            case IjkMediaMeta.FF_PROFILE_H264_INTRA /* 2048 */:
                return "4";
            case 4096:
                return "41";
            case 8192:
                return "42";
            case Http2.INITIAL_MAX_FRAME_SIZE /* 16384 */:
                return "5";
            case 32768:
                return "51";
            case 65536:
                return "52";
            default:
                return "0";
        }
    }

    public static String getProfileLevelName(int i8, int i9) {
        Locale locale = Locale.US;
        return " " + getProfileName(i8) + " Profile Level " + getLevelName(i9) + " (" + i8 + "," + i9 + ")";
    }

    public static String getProfileName(int i8) {
        return i8 != 1 ? i8 != 2 ? i8 != 4 ? i8 != 8 ? i8 != 16 ? i8 != 32 ? i8 != 64 ? "Unknown" : "High444" : "High422" : "High10" : "High" : "Extends" : "Main" : "Baseline";
    }

    /**
     * Rank by codec name alone (pure, unit-testable). Codec2 hardware
     * decoders (c2.mtk.avc.decoder, c2.qti.avc.decoder, ...) used to fall
     * into the non-"omx." bucket at rank 100 and were rejected by the
     * rank &lt; 600 gate in IjkMediaPlayer, so TV SoCs whose only AVC
     * decoder is Codec2 never engaged hardware decode (soft decode /
     * audio-only). c2.android.* / c2.google.* are the software Codec2
     * components and stay below the gate. The known-codec table is
     * consulted first and matches case-insensitively (TreeMap with
     * String.CASE_INSENSITIVE_ORDER), so a tabled software/secure entry
     * cannot be promoted by a generic prefix rule.
     */
    static int rankForName(String name) {
        if (name == null) return RANK_NO_SENSE;
        String lowerCase = name.toLowerCase(Locale.US);
        Integer known = getKnownCodecList().get(lowerCase);
        if (known != null) return known.intValue();
        if (lowerCase.endsWith(".secure") || lowerCase.contains(".secure.")) {
            return RANK_SECURE;
        }
        if (lowerCase.startsWith("c2.")) {
            if (lowerCase.startsWith("c2.android.") || lowerCase.startsWith("c2.google.")
                    || lowerCase.contains(".sw.") || lowerCase.contains("software")) {
                return RANK_SOFTWARE;
            }
            return lowerCase.contains("low_latency") || lowerCase.contains("low-latency")
                    ? RANK_MAX : RANK_TESTED;
        }
        if (!lowerCase.startsWith("omx.")) {
            return RANK_NON_STANDARD;
        }
        if (lowerCase.startsWith("omx.pv") || lowerCase.startsWith("omx.google.")
                || lowerCase.startsWith("omx.ffmpeg.") || lowerCase.startsWith("omx.k3.ffmpeg.")
                || lowerCase.startsWith("omx.avcodec.") || lowerCase.contains(".sw.")
                || lowerCase.contains(".soft.")) {
            return RANK_SOFTWARE;
        }
        if (lowerCase.startsWith("omx.ittiam.")) {
            return RANK_NO_SENSE;
        }
        if (lowerCase.startsWith("omx.mtk.")) {
            return RANK_TESTED;
        }
        return -1;
    }

    /** Pure size check against advertised maxima (0 = unknown). */
    static boolean supportsSize(
            int maxWidth, int maxHeight, int width, int height) {
        if (width <= 0 || height <= 0) return true;
        if (maxWidth > 0 && width > maxWidth) return false;
        return maxHeight <= 0 || height <= maxHeight;
    }

    @TargetApi(16)
    public static IjkMediaCodecInfo setupCandidate(MediaCodecInfo mediaCodecInfo, String str) {
        return setupCandidate(mediaCodecInfo, str, 0, 0, 0, 0);
    }

    /**
     * Candidate with the expected stream shape when known (the
     * player remembers the size from a previous attempt on the
     * same episode; native only passes mime/profile/level, and
     * its profile encoding is not Android's, so profile is not
     * used to reject). A codec that cannot take the size is ranked
     * NO_SENSE so selection falls to another codec or to soft
     * decode instead of configuring an impossible MediaCodec.
     */
    @TargetApi(16)
    public static IjkMediaCodecInfo setupCandidate(
            MediaCodecInfo mediaCodecInfo, String str,
            int width, int height, int profile, int level) {
        int iIntValue;
        if (mediaCodecInfo == null) {
            return null;
        }
        String name = mediaCodecInfo.getName();
        if (TextUtils.isEmpty(name)) {
            return null;
        }
        iIntValue = rankForName(name);
        if (iIntValue < 0) {
            // Unknown omx.* vendor decoder: acceptable only if it really
            // advertises capabilities for this mime type.
            iIntValue = RANK_LAST_CHANCE;
            try {
                if (mediaCodecInfo.getCapabilitiesForType(str) != null) {
                    iIntValue = RANK_ACCEPTABLE;
                }
            } catch (Throwable unused) {
            }
        } else if (iIntValue >= RANK_LAST_CHANCE && Build.VERSION.SDK_INT >= 29
                && name.toLowerCase(Locale.US).startsWith("c2.")) {
            // Cross-check only the new Codec2 name heuristic against the
            // platform flag: a c2.* component the system reports as not
            // hardware-accelerated must not win over a real hardware
            // decoder. Established omx.* names keep their tabled rank
            // even if a vendor reports the flag wrong.
            try {
                if (!mediaCodecInfo.isHardwareAccelerated()) {
                    iIntValue = RANK_SOFTWARE;
                }
            } catch (Throwable unused) {
            }
        }
        if (iIntValue >= RANK_LAST_CHANCE && width > 0 && height > 0) {
            try {
                MediaCodecInfo.CodecCapabilities caps =
                        mediaCodecInfo.getCapabilitiesForType(str);
                if (caps != null) {
                    MediaCodecInfo.VideoCapabilities video =
                            caps.getVideoCapabilities();
                    if (video != null
                            && (!video.isSizeSupported(width, height)
                            || !supportsSize(
                                    video.getSupportedWidths().getUpper(),
                                    video.getSupportedHeights().getUpper(),
                                    width, height))) {
                        iIntValue = RANK_NO_SENSE;
                    }
                }
            } catch (Throwable unused) {
                // Capability query itself failed on this vendor codec;
                // keep the name rank rather than rejecting everything.
            }
        }
        IjkMediaCodecInfo ijkMediaCodecInfo = new IjkMediaCodecInfo();
        ijkMediaCodecInfo.mCodecInfo = mediaCodecInfo;
        ijkMediaCodecInfo.mRank = iIntValue;
        ijkMediaCodecInfo.mMimeType = str;
        return ijkMediaCodecInfo;
    }

    @TargetApi(16)
    public void dumpProfileLevels(String str) {
        int iMax;
        MediaCodecInfo.CodecProfileLevel[] codecProfileLevelArr;
        try {
            MediaCodecInfo.CodecCapabilities capabilitiesForType = this.mCodecInfo.getCapabilitiesForType(str);
            int i8 = 0;
            if (capabilitiesForType == null || (codecProfileLevelArr = capabilitiesForType.profileLevels) == null) {
                iMax = 0;
            } else {
                int length = codecProfileLevelArr.length;
                int iMax2 = 0;
                iMax = 0;
                while (i8 < length) {
                    MediaCodecInfo.CodecProfileLevel codecProfileLevel = codecProfileLevelArr[i8];
                    if (codecProfileLevel != null) {
                        iMax2 = Math.max(iMax2, codecProfileLevel.profile);
                        iMax = Math.max(iMax, codecProfileLevel.level);
                    }
                    i8++;
                }
                i8 = iMax2;
            }
            Locale locale = Locale.US;
            Log.i(TAG, getProfileLevelName(i8, iMax));
        } catch (Throwable unused) {
            Log.i(TAG, "profile-level: exception");
        }
    }
}
