package com.fongmi.android.tv.utils;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

public class FileUtilSafeCacheTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void clearSafeCacheDeletesKnownCachesAndPreservesUserStateAndPlugins() throws IOException {
        File cache = temp.newFolder("cache");
        File exoSegment = write(new File(cache, "exo/seg1.exo"), "video");
        File epgXml = write(new File(cache, "epg/guide.xml"), "<tv/>");
        File glideImg = write(new File(cache, "image_manager_disk_cache/poster.0"), "img");
        File tempApk = write(new File(cache, "update.apk"), "apk");
        File tempZip = write(new File(cache, "webhtv-sync-1.zip"), "zip");

        File pluginJar = write(new File(cache, "jar/spider.jar"), "dex");
        File quarkCookie = write(new File(cache, "quark_cookie.txt"), "cookie=123");
        File aliToken = write(new File(cache, "ali_token.json"), "{\"token\":\"abc\"}");
        File customState = write(new File(cache, "spider_state/session.dat"), "keep");

        FileUtil.clearSafeCache(cache, false, false);

        assertFalse("exo cache should be cleared", exoSegment.exists());
        assertFalse("epg cache should be cleared", epgXml.exists());
        assertFalse("glide cache should be cleared", glideImg.exists());
        assertFalse("temp apk should be cleared", tempApk.exists());
        assertFalse("temp zip should be cleared", tempZip.exists());

        assertTrue("plugin jar must be preserved in standard cleanup", pluginJar.exists());
        assertTrue("quark cookie must be preserved", quarkCookie.exists());
        assertTrue("ali token must be preserved", aliToken.exists());
        assertTrue("unclassified spider state must be preserved", customState.exists());
    }

    @Test
    public void clearSafeCacheSkipsPlaybackCacheWhenPlayingAndAllowsOptionalPluginClean() throws IOException {
        File cache = temp.newFolder("cache2");
        File exoSegment = write(new File(cache, "exo/seg1.exo"), "video");
        File pluginJar = write(new File(cache, "jar/spider.jar"), "dex");
        File quarkCookie = write(new File(cache, "quark_cookie.txt"), "cookie=123");

        FileUtil.clearSafeCache(cache, true, true);

        assertTrue("exo cache must not be deleted during playback", exoSegment.exists());
        assertFalse("plugin jar should be deleted when includePlugins=true", pluginJar.exists());
        assertTrue("login cookie must still be preserved even on deep clean", quarkCookie.exists());
    }

    @Test
    public void trimCacheDeletesOrphanTempsAndTrimsUnboundedDirsButKeepsDownloads() throws IOException {
        File cache = temp.newFolder("cache3");
        long now = System.currentTimeMillis();
        File orphan = write(new File(cache, "webhtv-sync-123.zip"), "zip");
        orphan.setLastModified(now - 10 * 60_000L);
        File freshTemp = write(new File(cache, "webhtv-sync-456.zip"), "zip");
        File download = write(new File(cache, "exo-download/seg1.exo"), "video");
        download.setLastModified(now - 10 * 60_000L);
        File pluginJar = write(new File(cache, "jar/spider.jar"), "dex");

        FileUtil.trimCache(cache, now);

        assertFalse("orphan sync temp should be deleted", orphan.exists());
        assertTrue("fresh temp (possible in-progress backup) must be kept", freshTemp.exists());
        assertTrue("download cache must never be trimmed", download.exists());
        assertTrue("plugin jar must be kept", pluginJar.exists());
    }

    @Test
    public void trimDirLruDeletesOldestFirstUntilWithinLimit() throws IOException {
        File dir = temp.newFolder("thunder");
        long now = System.currentTimeMillis();
        File old = write(new File(dir, "a.bin"), "0123456789");
        old.setLastModified(now - 3_000L);
        File mid = write(new File(dir, "b.bin"), "0123456789");
        mid.setLastModified(now - 2_000L);
        File recent = write(new File(dir, "c.bin"), "0123456789");
        recent.setLastModified(now - 1_000L);

        FileUtil.trimDirLru(dir, 15, now, 0);

        assertFalse(old.exists());
        assertFalse(mid.exists());
        assertTrue(recent.exists());
    }

    private File write(File target, String content) throws IOException {
        File parent = target.getParentFile();
        if (parent != null) parent.mkdirs();
        Files.write(target.toPath(), content.getBytes(StandardCharsets.UTF_8));
        return target;
    }
}
