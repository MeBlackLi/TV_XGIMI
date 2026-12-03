# 极米投影仪「巨幕模式」支持（XGIMI Giant Screen）

本分支在 NewTV2（FongMi/TV 5.8.7 fork）基础上增加了极米投影仪的「巨幕模式」：
播放 **21:9 宽银幕（宽高比 ≥ 2.21）** 片源时，自动调用极米固件几何引擎，把投影画面从 16:9
重算为 **21:9 最大内接矩形**，让宽银幕电影用满投影面积；暂停/退出/比例不符时自动恢复 16:9。

## 原理

极米固件把 `com.xgimi.api.jar` 放进 BOOTCLASSPATH，提供：

- `com.xgimi.gmpf.api.DisplayManager#doKeystoneRatio(int)`
  - `0=CHECK`（计算当前侧投姿态下合法的 21:9 最大四边形）
  - `1=OPEN`（切换到 21:9 巨幕）
  - `2=CLOSE`（恢复 16:9）
  - `3=IS_OPEN`
- `com.xgimi.gmpf.api.SystemManager#registerLiveMonitor(int)`（feature 0 = 巨幕开关监控）
- `com.xgimi.gmpf.api.ProjectorFocusManager` 事件回调：604=CHECK / 605=OPEN / 606=CLOSE

`doKeystoneRatio(1)` 之后，HAL 会把 16:9 framebuffer 横向拉伸 **21/16 ≈ 1.3125** 倍，
因此播放器需要先给视频加 padding 做预补偿（`GiantScreenController#paddingFor`）：

```
ratio > 21/9 : padTop = padBottom = W * (1 - (21/9)/ratio) / 2
否则          : padLeft = padRight = W * (1 - ratio/(21/9)) / 2
```

判定阈值与系统播放器/爱奇艺一致：`AR ≥ 42/19 ≈ 2.2105`。

## 代码改动

- 新增 `app/src/main/java/com/fongmi/android/tv/giantscreen/`：
  - `XgimiGiantScreen.java`：反射桥（探测、`doKeystoneRatio`、`registerLiveMonitor`、焦点事件代理），
    非极米设备上全部安全降级为 no-op；
  - `GiantScreenController.java`：状态机（IDLE/OPENING/OPENED/CLOSING）、300ms 去抖、异步串行 HAL 调用、
    `onVideoSize` 判定、`onActivityPause`/`release` 恢复、padding 计算。
- `PlaybackActivity.java`：`onVideoSizeChanged` 喂控制器；`onPause`/`onDestroy` 触发关闭/释放；
  `onGiantScreenScale` 对播放器做 padding/resizeMode 的保存与恢复。
- `PlayerSetting.java`：新增 `giant_screen` 开关（`Prefers.getBoolean("giant_screen", true)`，默认开）。

## 构建

```bash
./gradlew :app:assembleLeanbackDebug -PappApplicationId=com.fongmi.android.tv.fm
```

- `app/libs` 需要 NewTV2 仓库自带的 media3 fork AAR（`lib-*.aar`，52MB，本仓库 `.gitignore` 忽略，
  需自行放入；来源见 `ctowl2018/NewTV2` 的 `app/libs`）；
- 产物：`app/build/outputs/apk/leanback/debug/app-leanback-{arm64-v8a,armeabi-v7a}-debug.apk`
  （投影仪用 armeabi-v7a，Pad 用 arm64-v8a）。

## 测试条件与预期日志

- 投影仪需 **侧投（斜投）、不吊装、不用幕布**，且 `adb shell getenforce` 为 `Permissive`
  （固件升级脚本会传 `androidboot.selinux permissive`，否则第三方 App 无法访问 HAL）；
- 片源宽高比 ≥ 2.21（如 1920x816 / 2.35～2.39 的电影）。

```bash
adb push test21x9.mp4 /sdcard/Download/
adb shell am start -a android.intent.action.VIEW \
  -d file:///sdcard/Download/test21x9.mp4 -t video/mp4 \
  -n com.fongmi.android.tv.fm/com.fongmi.android.tv.ui.activity.HomeActivity
adb logcat | grep -E "GiantScreen|XgimiGiant"
```

预期：

```
I GiantScreen: onVideoSize 1920x816 ratio=2.3529413 xgimi=true enabled=true
I GiantScreen: CHECK=true
I GiantScreen: OPEN=true
（暂停/退出）I GiantScreen: CLOSE
```

非极米设备上会打印 `I/XgimiGiantScreen: not a XGIMI device: ...` 并正常降级，不影响播放。

> 实测：本分支构建的 armeabi-v7a APK 已在极米投影仪上成功触发巨幕模式（2026-12-03）。
