package com.onesay.assistant.v2.vision;

import static org.junit.Assert.*;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** r2/fixes 第 5 项：识屏截图只放内部 cache；退回外部目录也不 chmod 666，统一 chown 给 App + chmod 600。 */
public class R2ShotPermTest {

    @Test public void captureCmdNever666AlwaysOwner600() throws Exception {
        String[] paths = {
                "/data/user/0/com.onesay.assistant/cache/scratch/vision/vision_shot.png",
                "/data/user/0/com.onesay.assistant/cache/vision_shot.png",
                "/storage/emulated/0/Android/data/com.onesay.assistant/cache/vision_shot.png"};
        for (String p : paths) {
            // [mika-route D] 截屏是单条 Shizuku 白名单命令；root 属主修正（fixupFallbackCmd）已删，不再有 chown/chmod
            String c = ScreenVisionEngine.captureCmd(p);
            assertFalse(p + " → " + c, c.contains("666"));
            assertEquals("screencap -p '" + p + "'", c);
        }
        String v = new String(Files.readAllBytes(new File(System.getProperty("bixby.root", "."), "app/src/com/onesay/assistant/v2/vision/ScreenVisionEngine.java").toPath()), StandardCharsets.UTF_8);
        assertFalse("fixupFallbackCmd 方法已删", v.contains("fixupFallbackCmd("));
    }

    @Test public void internalCacheBeforeExternalAndNo666InSource() throws Exception {
        String root = System.getProperty("bixby.root", ".");
        String v = new String(Files.readAllBytes(new File(root, "app/src/com/onesay/assistant/v2/vision/ScreenVisionEngine.java").toPath()), StandardCharsets.UTF_8);
        assertFalse("识屏不再 chmod 666", v.contains("chmod 666"));
        assertFalse("root 属主修正方法已删", v.contains("fixupFallbackCmd("));
        int priv = v.indexOf("shotPath = shotPathPrivate();");
        int internal = v.indexOf("shotPath = shotPathInternalCache();");
        int external = v.indexOf("shotPath = shotPathExternalCache();");
        assertTrue(priv > 0 && internal > priv && external > internal);
        assertTrue("内部 cache 用 getCacheDir", v.contains("mContext.getCacheDir()"));
    }
}
