# Mika 模板迁移清单（MIKA_TEMPLATE_MIGRATION.md）

- 分支：`mika-route`；基准：`24f2087`（main）。写于 D 批之前。
- 目的：root（DAEMON）档删除后，`ShellPrograms` 与各 `Capability.cmdTemplate` 里的
  `am start` / `pm` / `content` / `settings put` / `uiautomator dump` / `dumpsys activity`
  模板在 Shizuku 档下全部变 DENY（见 §0）。本清单逐条列出每条模板的去向与迁移目标，
  **迁移落地后再删 `ShellBackend` 文件本身**——先删 DAEMON 档，让 DENY 可观测，
  再按模板迁移；不要先断崖。
- 口径：Mika 路线 = 前台全屏 + 无障碍读树（A11yBackend）+ Shizuku（ADB 授权，uid 2000）
  作降级加速；不依赖 root、不依赖系统签名。
- 另一半清单（删什么、怎么删）见 `~/workspace/goals/voice-assistant-build/hidden_files/mika-cleanup-slice-exec.md`
  §1–§12；本文件只管“模板去哪儿”。

## §0 D 批之后执行链与白名单口径（实测）

执行链（D 批后）：`ShellExecutor.execute()` 本地捷径 → `IntentBackend`
（目前只接 `executor=intent && sign=app.launch && component!=null`）→
`ShellBackend` 经 `ShizukuWhitelist.check()` → 不在表内即 DENY（末尾默认
`return DAEMON` 改为 DENY，见 slice §1.1）。

`ShizukuWhitelist.check()`（`libs/plugins/exec-shizuku/.../ShizukuWhitelist.java`）现状：

- 先拒 shell 元字符：`META = ;|&`$()<>\"'\n\r*?{}[]!~#` —— 含 `|`、`&&`、`;`、`$()`、
  引号的模板在程序名匹配前即 DENY。
- 允许的程序（精确 argv 匹配）：
  `appops set/get`（仅本包 `READ_CLIPBOARD` / `ACCESS_RESTRICTED_SETTINGS`）、
  `cmd notification allow/disallow_listener`（仅本包）、`cmd bluetooth_manager enable/disable`、
  `cmd wifi status`、`settings get`（`secure enabled_notification_listeners`；
  `system screen_brightness` / `screen_brightness_mode`；
  `global bluetooth_on` / `wifi_on`）、`settings put system screen_brightness <0–65535 整数>`、
  `input keyevent`（禁电源 26 / 睡眠 223 / 软睡眠 276 / 通话 5 / 挂断 6 /
  耳机 79 / 相机 27 / 语音助手 231）、`screencap -p`（仅 `/data/local/tmp/onesay*.png`
  或本包外部 cache）、`dumpsys battery`（精确、无参数）、`svc wifi enable`（精确）、
  `getprop ro.build.version.*`。
- 不在表内的全部 DENY：`am` / `pm` / `content` / `uiautomator` / `service call` /
  `media` / `date` / `reboot` / 其余 `settings put/get` / 其余 `dumpsys` /
  其余 `svc` / `cmd package`。

`ShizukuCompat.rewrite()`（`v2/platform/ShizukuCompat.java`）已救援的三类（D 批后继续有效）：
`dumpsys battery | grep <key>` → `dumpsys battery`；`service call bluetooth_manager 6/8/9`
→ `cmd bluetooth_manager enable/disable`；带单引号的 `screencap -p '<path>'` → 去引号
（路径仍须过白名单）。`ShizukuCompat.viewUri()` 救援 `am start -a VIEW -d <http(s)://|market://>`
→ App 内 `startActivity`。`ShizukuCompat.mediaVolume()` 救援 `media volume --stream 3 --get/set`
→ App 内 `AudioManager`。`ShellExecutor` 本地捷径另有 `localBattery` /
`localResolveBrowser` / `localMediaVolume` / `viewUri`（App 内实现，不走特权）。

迁移目标代号：

| 代号 | 含义 |
|---|---|
| `INTENT` | `IntentBackend` 扩 sign（`am start -n` / 非 VIEW 的 `am start -a`） |
| `VIEW` | App 内 `startActivity`（`ShizukuCompat.viewUri()` 已有模式） |
| `SYSAPI` | App 内系统 API（`Settings.System/Secure`、`AudioManager`、`WifiManager`、`BluetoothAdapter`、`NfcAdapter`、`AccountManager`、`StatFs`、`PackageManager`、`ContentResolver`、`LocalDateTime`） |
| `FS` | `FsCapture.xml()` / `FastScreen.top()`（助手读树 / 前台包名） |
| `WL` | 逐项安全评审后进 Shizuku 白名单（每加一项都是一次评审，不可批量放） |
| `DENY` | 接受 DENY（无 Mika 替代；UI 应显示不可用而非静默） |

## §1 ShellPrograms 模板（`v2/executor/backend/ShellPrograms.java`，365 行）

| 模板 | 用途 | D 后命运 | 迁移目标 |
|---|---|---|---|
| `RESOLVE_BROWSER`：`cmd package resolve-activity --brief -a android.intent.action.VIEW -d http://example.com`（:28） | 默认浏览器解析 | DENY（`cmd package` 不在表） | `SYSAPI`：`PackageManager.resolveActivity` |
| `BROWSER_FALLBACK`：`am start -a android.intent.action.VIEW -d about:blank`（:29） | 浏览器回退 | DENY（`am` 不在表） | `VIEW`：`startActivity(ACTION_VIEW, about:blank)` |
| `TAXI_AMAP`：`am start -a VIEW -d 'amapuri://drive/takeTaxi?...dname={address}'`（:33） | 打车 | DENY | `VIEW`：`startActivity` 带 `amapuri://`（需校验 scheme 白名单） |
| `TAXI_GEO` / `NAV_GEO`：`am start -a VIEW -d 'geo:0,0?q={address}'`（:34,:36） | 打车 / 导航 | DENY | `VIEW`：`startActivity(geo:...)` |
| `NAV_WEB`：`am start -a VIEW -d 'https://uri.amap.com/search?keyword={address}'`（:37） | 导航（网页） | DENY（`am`），但 `viewUri()` 已救援 http(s) 形 | `VIEW`：走现有 `viewUri()` 救援 |
| `NAV_GEO_PKG`：`am start -a VIEW -d 'geo:0,0?q={address}' -p {pkg}`（:285） | 指定包导航 | DENY | `VIEW`：`startActivity` + `setPackage(pkg)` |
| `BRIGHTNESS_GET`：`settings get system screen_brightness`（:40） | 读亮度 | ALLOW（白名单内） | —（不动） |
| `LOC_GET`：`settings get secure location_providers_allowed`（:44） | 读定位开关 | DENY | `SYSAPI`：`Settings.Secure` App 内读 |
| `NFC_STATE`：`dumpsys nfc \| grep -m1 mState`（:47） | 读 NFC 状态 | DENY（`dumpsys nfc` + `\|`） | `SYSAPI`：`NfcAdapter.isEnabled()` |
| `STORE_GOOGLE`：`dumpsys account \| grep -c com.google`（:48） | 查 Google 账号 | DENY（`dumpsys account` + `\|`） | `SYSAPI`：`AccountManager.getAccountsByType("com.google")` |
| 截图：`screencap -p /sdcard/Pictures/bixbyui..._shot.png`（:50,:219） | 截图 | DENY（路径不在白名单内） | `FS`：`FsCapture.jpegTo()`（助手）/ A11y 截图；Shizuku 路径改外部 cache |
| 亮度步进：`settings put system screen_brightness <n>`（:130，`sh.execute` 直调） | 调亮度 | ALLOW（整数 0–65535） | —（不动；`settings get` 读回同理） |
| `LOC_MODE_GET`：`settings get secure location_mode`（:279） | 读定位模式 | DENY | `SYSAPI`：`Settings.Secure` App 内读 |
| `LOC_MODE_ON`：`settings put secure location_mode 3`（:281） | 开定位模式 | DENY | `DENY`（secure 键 App 内不可写；改走设置页引导） |
| `LOC_PROVIDERS_ON`：`settings put secure location_providers_allowed +gps; +network`（:283） | 开定位提供方 | DENY（`;` + secure 键） | `DENY`（同上；改走设置页引导） |
| 默认浏览器：`am start -n <组件>`（:226 注释，:274 `COMPONENT` 匹配后执行） | 开默认浏览器 | DENY | `INTENT`：`IntentBackend` 扩 sign（component 直启） |

## §2 Capability.cmdTemplate 全表（按动词分组）

文件：`v2/capability/caps/*.java`、`v2/capability/MinedCapabilities.java`、
`v2/vision/screenref/ScreenRefCapabilities.java`。行号为 `24f2087` 实测。

### 2.1 `am start -a android.intent.action.VIEW -d <url>` → VIEW

| 文件:行 | 模板 | 迁移目标 |
|---|---|---|
| `AppCaps.java:47` | `am start -a VIEW -d {url}`（开链接） | `VIEW`（`viewUri()` 已救援 http(s)/market 形；其余 scheme 逐个评审） |
| `AppCaps.java:67` | `... -d https://www.baidu.com/s?wd={keyword}` | `VIEW` |
| `AppCaps.java:82` | `... -d https://cn.bing.com/search?q={keyword}` | `VIEW` |
| `AppCaps.java:97` | `... -d https://www.google.com/search?q={keyword}` | `VIEW` |
| `AppCaps.java:112` | `... -d https://www.sogou.com/web?query={keyword}` | `VIEW` |
| `AppCaps.java:127` | `... -d https://cn.bing.com` | `VIEW` |
| `AppCaps.java:195` | `am start -a VIEW -d <url>`（拼接） | `VIEW` |
| `SettingsExpansionCaps.java:393` | `... -d 'market://search?q={keyword}&c=apps'` | `VIEW`（market 形已在 `viewUri()` 内） |
| `SettingsExpansionCaps.java:409` | `... -d 'market://details?id={pkg}'` | `VIEW` |
| `SettingsExpansionCaps.java:422` | `... -d 'market://search?q={keyword}'` | `VIEW` |

### 2.2 `am start -a android.settings.*` / 系统动作 → INTENT（或 VIEW）

| 文件:行 | 模板 | 迁移目标 |
|---|---|---|
| `AppCaps.java:229` | `am start -a android.settings.MANAGE_DEFAULT_APPS_SETTINGS` | `INTENT`：`startActivity(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)` |
| `FastCaps.java:116` | `am start -a android.media.action.STILL_IMAGE_CAMERA` | `INTENT`：`startActivity(MediaStore.ACTION_IMAGE_CAPTURE)` 意图 |
| `FastCaps.java:128` | `am start -a android.settings.WIRELESS_SETTINGS` | `INTENT` |
| `SettingsExpansionCaps.java:283` | `am start -a android.settings.WIFI_SETTINGS` | `INTENT` |
| `SettingsExpansionCaps.java:293` | `... SOUND_SETTINGS` | `INTENT` |
| `SettingsExpansionCaps.java:303` | `... DISPLAY_SETTINGS` | `INTENT` |
| `SettingsExpansionCaps.java:313` | `... DATE_SETTINGS` | `INTENT` |
| `SettingsExpansionCaps.java:323` | `... LOCATION_SOURCE_SETTINGS` | `INTENT` |
| `SettingsExpansionCaps.java:333` | `... INTERNAL_STORAGE_SETTINGS` | `INTENT` |
| `SettingsExpansionCaps.java:343` | `... BATTERY_SAVER_SETTINGS` | `INTENT` |
| `SettingsExpansionCaps.java:353` | `... NOTIFICATION_SETTINGS` | `INTENT` |
| `SettingsExpansionCaps.java:363` | `... APPLICATION_SETTINGS` | `INTENT` |
| `SettingsExpansionCaps.java:373` | `... ACCESSIBILITY_SETTINGS` | `INTENT` |
| `SystemCaps.java:197` | `am start -a android.settings.PRIVACY_SETTINGS` | `INTENT` |

### 2.3 `am start -n <组件>` → INTENT

| 文件:行 | 模板 | 迁移目标 |
|---|---|---|
| `AppCaps.java:31` | `am start -n {component}`（开指定 App / 页） | `INTENT`：`IntentBackend` 扩 sign（component 直启；须校验组件在已安装包内） |
| `MinedCapabilities.java:284` | `am start -n <component>`（挖掘出的开 App 能力） | `INTENT`（同上） |

### 2.4 其余 `am start -a` → INTENT

| 文件:行 | 模板 | 迁移目标 |
|---|---|---|
| `AppCaps.java:250,267` | `am start -a android.intent.action.SEND -t text/plain ...`（分享） | `INTENT`：`ACTION_SEND` 带 `EXTRA_TEXT`（须经 `Intent.createChooser` 或直启目标） |
| `AppCaps.java:285` | `am start -a android.intent.action.DELETE -d package:{pkg}`（卸载） | `INTENT`：`ACTION_DELETE`（系统会弹确认；不可静默） |
| `ClockCaps.java:77` | `am start -a android.intent.action.SET_ALARM --ei HOUR --ei MINUTES --ez SKIP_UI true` | `INTENT`：`AlarmClock.ACTION_SET_ALARM`（`SKIP_UI` 须用户已授权的闹钟 App 才生效，行为待实测） |
| `ClockCaps.java:174` | `am start -a android.intent.action.SET_TIMER --ei LENGTH --ez SKIP_UI true` | `INTENT`：`AlarmClock.ACTION_SET_TIMER` |
| `SystemCaps.java:135` | `am start -a android.intent.action.CALL -d tel:{number}` | `INTENT`：`ACTION_CALL`（需 `CALL_PHONE` 运行时权限；无权限时降级 `ACTION_DIAL`） |
| `SystemCaps.java:152` | `am start -a android.intent.action.SENDTO -d smsto:{number} --es sms_body '{text}'` | `INTENT`：`ACTION_SENDTO` |
| `ScreenRefCapabilities.java:80` | `if am start -a VIEW -d 'geo:0,0?q={address}' ... \| grep -q Error; then ...`（导航，带 shell 分支） | `VIEW`：`startActivity(geo:...)` + App 内判能否解析（`resolveActivity == null` 即失败分支；shell `if/grep` 写法随 `am` 一起死） |
| `ScreenRefCapabilities.java:94` | `am start -a android.intent.action.INSERT -d content://com.android.calendar/events ...`（建日程） | `INTENT`：`CalendarContract.ACTION_INSERT`（或直接 `ContentResolver.insert`，需日历权限） |

### 2.5 `settings get`（读）

| 文件:行 | 模板 | D 后命运 | 迁移目标 |
|---|---|---|---|
| `SettingsCaps.java:82` | `settings get system screen_brightness` | ALLOW | — |
| `ConnectivityCaps.java:83` | `settings get global wifi_on` | ALLOW | — |
| `ConnectivityCaps.java:134` | `settings get global bluetooth_on` | ALLOW | — |
| `SettingsExpansionCaps.java:41` | `settings get global airplane_mode_on` | DENY | `SYSAPI`：`Settings.Global` App 内读 |
| `SettingsExpansionCaps.java:51` | `settings get global data_roaming` | DENY | `SYSAPI`：`Settings.Global` App 内读 |
| `SettingsExpansionCaps.java:61` | `settings get system accelerometer_rotation` | DENY | `SYSAPI`：`Settings.System` App 内读 |
| `SettingsExpansionCaps.java:71` | `settings get system screen_off_timeout` | DENY | `SYSAPI`：`Settings.System` App 内读 |
| `SettingsExpansionCaps.java:81` | `settings get system screen_brightness_mode` | ALLOW | — |
| `SettingsExpansionCaps.java:91` | `settings get system font_scale` | DENY | `SYSAPI`：`Settings.System` App 内读 |
| `SettingsExpansionCaps.java:101` | `settings get global auto_time` | DENY | `SYSAPI`：`Settings.Global` App 内读 |
| `SettingsExpansionCaps.java:121` | `settings get global low_power` | DENY | `SYSAPI`：`Settings.Global` App 内读 |
| `ConnectivityCaps.java:181` | `settings get global mobile_data` | DENY | `SYSAPI`：`Settings.Global` App 内读（或 `ConnectivityManager`） |

### 2.6 `settings put`（写）

| 文件:行 | 模板 | D 后命运 | 迁移目标 |
|---|---|---|---|
| `SettingsCaps.java:31,47,65` | `settings put system screen_brightness <n>`（含 `b=$(...)` 步进写法） | ALLOW（裸 `put` 形）；步进写法含 `$()`/`;` → DENY | `SYSAPI`：`Settings.System.putInt`（需 `WRITE_SETTINGS` 授权；步进逻辑 App 内算） |
| `SettingsCaps.java:98` | `settings put system screen_off_timeout {ms}` | DENY | `SYSAPI`：`Settings.System.putInt`（`WRITE_SETTINGS`） |
| `SettingsCaps.java:114,130` | `settings put system accelerometer_rotation 1/0` | DENY | `SYSAPI`：`Settings.System.putInt`（`WRITE_SETTINGS`） |
| `SettingsCaps.java:146,162` | `settings put global auto_time 1/0` | DENY | `WL`（global 键 App 内不可写；评审后逐项加白名单，或接受 DENY + 设置页引导） |
| `SettingsExpansionCaps.java:143,154` | `settings put system screen_brightness_mode 1/0` | DENY | `SYSAPI`：`Settings.System.putInt`（`WRITE_SETTINGS`） |
| `SettingsExpansionCaps.java:188,199` | `settings put system haptic_feedback_enabled 1/0` | DENY | `SYSAPI`：`Settings.System.putInt`（`WRITE_SETTINGS`） |
| `SettingsExpansionCaps.java:210,221` | `settings put global low_power 1/0` | DENY | `WL`（global 键；评审或 DENY + 引导） |
| `SettingsExpansionCaps.java:236,247` | `settings put secure doze_always_on 1/0` | DENY | `DENY`（secure 键 App 内不可写；改走设置页引导） |
| `SettingsExpansionCaps.java:258,269` | `settings put secure doze_enabled 1/0` | DENY | `DENY`（同上） |
| `ConnectivityCaps.java:198,213` | `settings put global airplane_mode_on 1/0 && am broadcast -a android.intent.action.AIRPLANE_MODE ...` | DENY（`&&` + `am` + global 键） | `DENY`（飞行模式 App 内不可改；改走设置页引导） |
| `ConnectivityCaps.java:232,247` | `settings put secure location_providers_allowed +gps/+network` / `-gps/-network` | DENY | `DENY`（secure 键；改走设置页引导） |
| `ConnectivityCaps.java:324,339` | `settings put global data_roaming 1/0` | DENY | `WL`（global 键；评审或 DENY + 引导） |

### 2.7 `svc` / `service call` / `media` / `input` / `date` / `dumpsys` / `reboot` / `cmd`

| 文件:行 | 模板 | D 后命运 | 迁移目标 |
|---|---|---|---|
| `ConnectivityCaps.java:33` | `svc wifi enable` | ALLOW | — |
| `ConnectivityCaps.java:58` | `svc wifi disable` | DENY | `WL`（白名单只放 enable；disable 评审：会断无线调试/电脑联动）或 `SYSAPI`：`WifiManager.setWifiEnabled`（API 29+ 系统 App 才可，普通 App 大概率 DENY） |
| `ConnectivityCaps.java:151,166` | `svc data enable/disable` | DENY | `DENY`（移动数据 App 内不可改；改走设置页引导） |
| `ConnectivityCaps.java:279,294` | `timeout 2 svc nfc enable/disable; true` | DENY | `SYSAPI`：`NfcAdapter.enable()/disable()`（系统签名才可；普通 App 只能引导用户到设置）→ 实际为 `DENY` + 引导 |
| `ConnectivityCaps.java:104` | `service call bluetooth_manager 6` | DENY（`service` 不在表），但 `rewrite()` 救援为 `cmd bluetooth_manager enable` | —（救援已覆盖；确认 `rewrite()` 在 D 批后仍走） |
| `ConnectivityCaps.java:119` | `service call bluetooth_manager 9 s16 com.android.shell i32 1` | DENY（`service` 不在表），`rewrite()` 救援为 `cmd bluetooth_manager disable` | —（同上） |
| `FastCaps.java:97` | `media volume --stream 2 --set 0`（通知音量静音） | DENY | `SYSAPI`：`AudioManager.setStreamVolume(STREAM_NOTIFICATION, 0)`（App 内可做；`mediaVolume()` 目前只救援 stream 3，需扩展到 stream 2/4/5 或统一走 `localMediaVolume`） |
| `FastCaps.java:140` | `input keyevent <code>` | ALLOW（除被禁键码） | — |
| `SystemCaps.java:79` | `input keyevent 26`（电源） | DENY（白名单禁 26） | `DENY`（锁屏改走 `DevicePolicyManager.lockNow` 需设备管理员授权，或 A11y `GLOBAL_ACTION_LOCK_SCREEN`） |
| `VolumeCaps.java:48,63,78` | `media volume --stream 3 --set/get`（媒体音量） | DENY（`media` 不在表），但 `mediaVolume()` 救援 stream 3 | `SYSAPI`：`AudioManager`（`localMediaVolume` 已有） |
| `VolumeCaps.java:128,143,158` | `media volume --stream 2 --set/get`（铃声音量） | DENY | `SYSAPI`：`AudioManager`（同上，需扩展救援） |
| `VolumeCaps.java:174,189` | `media volume --stream 4 --set/get`（闹钟音量） | DENY | `SYSAPI`：`AudioManager`（同上） |
| `VolumeCaps.java:204` | `media volume --stream 5 --set 0`（通话音量静音） | DENY | `SYSAPI`：`AudioManager`（同上） |
| `SettingsExpansionCaps.java:166,178` | `media volume --stream 5 --set {level}` / `--get` | DENY | `SYSAPI`：`AudioManager`（同上） |
| `ClockCaps.java:33,47` | `date +%H:%M` / `date +%m月%d日` | DENY | `SYSAPI`：App 内 `LocalDateTime` / `SimpleDateFormat` |
| `ConnectivityCaps.java:309` | `timeout 1 dumpsys nfc 2>/dev/null \| grep -m1 mState \|\| echo 'mState=off'` | DENY | `SYSAPI`：`NfcAdapter.isEnabled()` |
| `SettingsExpansionCaps.java:111` | `dumpsys battery \| grep level` | DENY（`\|`），但 `rewrite()` 救援为 `dumpsys battery` + 本地 `localBattery` | —（救援已覆盖） |
| `SettingsExpansionCaps.java:131` | `dumpsys diskstats \| grep -m1 Data-Free` | DENY | `SYSAPI`：`StatFs` 读剩余空间 |
| `SettingsExpansionCaps.java:437` | `A=$(dumpsys account 2>/dev/null \| grep -c 'com.google'); ...` | DENY | `SYSAPI`：`AccountManager.getAccountsByType("com.google")` |
| `SystemCaps.java:116` | `timeout 6 screencap -p /sdcard/Pictures/..._shot.png ...` | DENY（路径 + `timeout`） | `FS`：`FsCapture.jpegTo()` |
| `SystemCaps.java:167,182` | `reboot` / `reboot -p` | DENY | `DENY`（无 Mika 替代；重启/关机不由 App 发起） |
| `AppCaps.java:157` | `C=$(cmd package resolve-activity ... | tail -1); ...`（复合脚本） | DENY（`$()` + `\|` + `cmd package`） | `SYSAPI`：`PackageManager.resolveActivity`（AppCaps:215 的裸形同理） |
| `AppCaps.java:215` | `cmd package resolve-activity --brief -a VIEW -d http://example.com` | DENY | `SYSAPI`：`PackageManager.resolveActivity` |

## §3 其他直调点的 shell 命令（D 批删除/收窄，迁移目标）

本节逐项见 slice §4（行号以 `24f2087` 为准）；此处只记迁移目标，不重复论证。

| 直调点 | 命令 | D 批处理 | 迁移目标 |
|---|---|---|---|
| `ScreenVisionEngine.java:653` `captureScreen()` | `screencap -p <path>`（:611–615）+ `fixupFallbackCmd`（:656–658） | 删 root 分支（`PrivateScratch.prepare` + fixup），保留 A11y → 助手 → Shizuku 顺序 | `FS`：助手 `FsCapture.jpegTo()` + A11y 截图；Shizuku 路径改外部 cache |
| `ScreenVisionEngine.java:731` `captureForAttach()` root capturer | 同上 | 删整个 root capturer，顺序改为助手 → A11y | `FS`（同上） |
| `ImageSaveController.java:254–260` | `screencap <raw>` + `uiautomator dump <xml>`（:714–718）+ `scratchFix`（:263） | 删 root 回退；首选已是 `FsCapture.rawAndXml()` | `FS` |
| `ContactSource.java:99` `viaRoot()` | `content query --uri content://com.android.contacts/data/phones ...` | 删除 | `SYSAPI`：`ContentResolver`（已是首选；无授权时走运行时授权引导） |
| `DiagHooks.java:412` `shell()` | `settings get/put`（诊断读 / 修复写） | 降级保留（函数留，能力收窄到白名单） | `SYSAPI` / `WL`：逐键按 §2.5/§2.6 迁移；其余接受 DENY |
| `BriefStateReceiver.java:59` / `BriefDetail.java:153` | `stat -c %u .../state.json && cat ...`（`BriefState.VERIFY_CMD`） | 删除 | 伴侣通道 `CompanionHooks.briefStateViaLink()`（已是首选）；DETAIL 分支需伴侣补接口或接受降级 |
| `BriefRemote.java:25` ROOT sink | `BriefControl.amCommand()` 的 `am broadcast` | 整文件删除 | 伴侣通道补 `REPLAY/SKIP/DETAIL/STOP` 四个方法；落地前晨间播报语音控制整体暂停 |
| `PcRxAndroid.java:873` `shell()` | 任意 `command`（`SYS_EXEC` / `SCRIPT_RUN`） | E 批处理（本 D 批不动 PcLink 包）；D 批后能力自动收窄到白名单 | 见 E 批清单 |
| `FastScreen.java:262–263` `ensure()` | `FsProtocol.START_TEMPLATE`（`bixby-fastscreen-start`） | 删除（root 拉起） | Shizuku 拉起（`spawnFastScreenHelper`，已在先） |
| `ScreenContextCapture.java:208–213` | `dumpsys activity`（前台）+ `uiautomator dump` + fix 复合脚本 | 删 root 分支 | `FS`：`FsCapture.xml()` + `FastScreen.top()` |
| `JobsHooks.java:219` `RootSink` | root 广播给时钟 v2 | 删除 | 伴侣通道（无接口前功能即死） |
| `PowerWhitelistHooks.java:33` | `ShellScript.exec`（`dumpsys deviceidle whitelist` 类） | 删除 | 设置页引导用户手动加白名单 |
| `IslandSmartHooks.java:228` `rootRead()` | `executePoll(cmd)` 只读命令 | 降级保留（白名单内可跑，白名单外返 null） | —（调用方已有 null 处理） |
| `IslandSmartHooks.java:401` `rootKey()` | `input keyevent <code>` | 降级保留 | —（`input keyevent` 在白名单内，除被禁键） |
| `L2LLMCompiler.java:573` | `ShellPrograms` 模板 / 复合模板回退 `shx.execute(cmd)` | 降级保留 | 按 §1/§2 逐模板迁移 |
| `S3Hooks.java:169` `whitelistByRoot()` | `dumpsys deviceidle whitelist +<pkg>` | 删除 | 设置页引导 |
| `ForegroundProbe.java:68` `viaRoot()` | `executePoll(ACTIVITY_CMD)` 读前台包名 | 删除 | `FS`：`FastScreenDriver.foregroundPkg()` / A11y 读树 |
| `MediaStoreScreenshotSource.java:104` | debug 包 `pm grant ... READ_EXTERNAL_STORAGE` | 删除 | `DENY`（release 本就不做） |
| `ProbeEngine.java:183,389` | `pm dump <pkg>` 与任意 `cmd`（探针） | 降级保留（白名单内只读可跑，其余报不可用） | UI 显示不可用而非静默 |
| `QuickNoteThumbs.java:54` | `captureCmd(p)` root screencap 回退 | 删回退（首选 `FsCapture.jpegTo`） | `FS` |
| `RootCmd.java:66` | 用户确认后任意 root 命令 | 整功能删除 | `DENY`（白名单内命令走正常能力模板） |
| `CallbackPlugin.java:381` | `ReliabilityCheck.probeSteps()` | 降级保留 | 白名单内步骤可跑，其余报不可用 |
| `S1Hooks.java:50` | `FullscreenPolicy.sShell = new ShellExecutor(svc)`（全屏检测 root 兜底） | 删兜底 | 助手 / A11y 主路径 |
| `StatusProbe.java:68,150` | `exec.execute("echo OK")` 探 `rootOk` | 删 rootOk 探测 | 改探 Shizuku 可用 + A11y 连接状态 |

## §4 迁移实施顺序（建议）

1. **先做 `INTENT` + `VIEW`（影响面最大）**：`IntentBackend` 扩 sign（`app.launch` 之外加
   `app.openUrl` / `app.openSettings` / `app.call` / `app.share` / `app.setAlarm` 等，
   参数用结构化字段而非 shell 字符串）；`startActivity` 统一走 `ShizukuCompat.viewUri()` 模式。
   完成后 §2.1–§2.4 的 `am start` 全灭。
2. **再做 `SYSAPI`（无评审成本）**：`Settings.System/Secure` 读、`AudioManager` 各流、
   `date`、`StatFs`、`AccountManager`、`NfcAdapter`、`PackageManager`、
   `ContentResolver`。完成后 §2.5 读侧、`media`、`dumpsys nfc/diskstats/account` 全灭。
3. **再做 `FS`**：`uiautomator dump` → `FsCapture.xml()`、`dumpsys activity` →
   `FastScreen.top()`、截图路径统一到助手/A11y/Shizuku 外部 cache。
4. **最后做 `WL`（逐项评审）**：`settings put global auto_time/low_power/data_roaming`、
   `svc wifi disable`。每项单独评审通过才加；不通过的改 `DENY` + 设置页引导。
5. **`DENY` 清单直接接受**：`reboot`、`secure` 键写（`location_mode` / `location_providers_allowed` /
   `doze_*`）、飞行模式、`svc data` / `svc nfc`、`input keyevent 26`、`pm grant`、
   任意 root 命令（`RootCmd`）。UI 对这些能力显示“不可用”而非静默失败。
6. **删 `ShellBackend` 文件的条件**：§2 全表每一行都有归宿（已迁移 / 已接受 DENY /
   已进白名单），且全量单测中与 `am`/`pm`/`content` 模板相关的失败为零。
   在此之前 `ShellBackend` 文件保留作 DENY 兜底与回退文案。

## §5 未核对项

- `DiagHooks` 诊断/修复逐键的 `settings get/put` 清单未逐条核对（只确认大多不在白名单内）；
  按 §2.5/§2.6 的键表逐项对。
- `IslandSmartHooks.rootRead()` 的具体只读命令未逐条核对；以“白名单内可跑、白名单外返 null”为前提。
- `PowerWhitelistHooks` 的 `ShellScript` 步骤内容未逐条核对；以“步骤为 `dumpsys deviceidle whitelist` 类”为前提。
- `IntentBackend` 扩 sign 的具体 sign 名与参数形态待实施时定；本清单只定方向。
- `am start -a VIEW` 的非 http(s)/market/geo/amapuri scheme（如 `tel:`、`smsto:`、`content://`）
  逐个评审后决定走 `VIEW` 还是 `INTENT`；`geo:`/`amapuri://` 已按 `VIEW` 列入 §1。
