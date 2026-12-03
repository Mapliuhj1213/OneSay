package com.onesay.assistant.v2.phone;

import static org.junit.Assert.*;

import com.onesay.assistant.v2.roles.DeviceSnapshot;
import com.onesay.assistant.v2.roles.RoleCatalog;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.Test;

/** ★ exec-chain P3：开局已装核对（点名的应用装没装 + 哪个商店已装）。 */
public class PhoneHooksInstalledNoteTest {

    static final class FakeSnap implements DeviceSnapshot {
        final Set<String> installed = new HashSet<String>();

        FakeSnap(String... pkgs) {
            for (String p : pkgs) installed.add(p);
        }

        @Override public boolean isInstalled(String pkg) {
            return installed.contains(pkg);
        }

        @Override public String label(String pkg) {
            return null;
        }

        @Override public List<String> resolve(RoleCatalog.Probe probe) {
            return new ArrayList<String>();
        }

        @Override public List<MinedIface> mined() {
            return new ArrayList<MinedIface>();
        }

        @Override public boolean hasCapability(String sign) {
            return false;
        }
    }

    static AppNameMatch.Guard guard(String said, Map<String, String> idx) {
        return new AppNameMatch.Guard(said, idx, "com.onesay.assistant.debug");
    }

    @Test public void namedInstalledAndStoresListed() {
        Map<String, String> idx = new HashMap<String, String>();
        idx.put("微信", "com.tencent.mm");
        String note = PhoneHooks.installedNote(guard("打开微信", idx),
                new FakeSnap("com.tencent.mm", "com.android.vending", "com.skp.tstore.startup"));
        assertTrue(note, note.contains("「微信」已装"));
        assertTrue(note, note.contains("Play 商店、T Store已装"));
        assertTrue(note, note.contains("Galaxy Store没装"));
        assertTrue(note, note.contains("不要猜包名"));
    }

    @Test public void namedKnownButNotInstalled() {
        // 微博在常用名表里（com.sina.weibo），本机没装 → 「微博」没装
        String note = PhoneHooks.installedNote(guard("打开微博", new HashMap<String, String>()), new FakeSnap("com.android.vending"));
        assertTrue(note, note.contains("「微博」没装"));
        assertTrue(note, note.contains("Play 商店已装"));
    }

    @Test public void unknownNameNotClaimedInstalled() {
        // OpenCalc 既不在常用名表里、又没装：核对认不出来，不乱说装了，只给商店状态
        String note = PhoneHooks.installedNote(guard("打开 OpenCalc", new HashMap<String, String>()), new FakeSnap("com.android.vending"));
        assertFalse(note, note.contains("OpenCalc"));
        assertTrue(note, note.contains("应用商店"));
        assertTrue(note, note.contains("不要猜包名"));
    }
}
