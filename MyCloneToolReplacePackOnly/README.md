# MyCloneTool

一个在 Android 设备上直接“改包名 + 重签名 + 安装”的小工具。

## 功能

主界面通过 `PackageManager` 自动读取所有可启动的已安装应用，弹出列表展示“应用图标 + 应用名 + 包名”，支持输入关键字过滤和直接选择；也可以点击“从图标列表选择应用”打开带搜索框的弹窗选择，或手动输入包名。点击“修改包名并安装”后：

1. 通过 `ApplicationInfo.sourceDir` / `splitSourceDirs` 取出所选应用的 base APK 和所有已安装的 split APK。
2. 生成随机新包名：`com.<随机字符串>`。
3. 对每个 APK：
   - 解析二进制 `AndroidManifest.xml`，把 `package`、应用自定义权限名、provider authorities、process / taskAffinity 改成新包名。
   - 组件类名（`android:name` 等）保持原包名，因为 `classes.dex` 没有重命名。
   - 删除旧签名，重建 ZIP，并对未压缩的 `.so` 做 4096 字节页对齐。
   - 使用 apksig 重新进行 v2 + v3 签名。
4. 用 `PackageInstaller` 在一个安装会话中同时写入 base + 所有 split，然后交给系统安装确认界面。

## 关键文件

```text
app/src/main/java/com/tool/myclonetool/MainActivity.java          # 主界面
app/src/main/java/com/tool/myclonetool/CloneManager.java          # 查找 APK、生成新包名、安装
app/src/main/java/com/tool/myclonetool/ApkRenamer.java            # AXML 修改 + ZIP 重写 + 签名
app/src/main/java/com/tool/myclonetool/InstallResultReceiver.java # 安装结果回调
app/src/main/assets/clone_key.p12                                 # 签名证书（alias: low_flutter，密码: android）
```

## 权限

- `QUERY_ALL_PACKAGES`：读取其他已安装应用的 APK 路径。
- `REQUEST_INSTALL_PACKAGES`：通过 PackageInstaller 安装新 APK。
- 首次使用需要在系统设置中允许“安装未知应用”。
- 应用 minSdk 为 26（apksig 依赖的部分 Java API 需要 API 26）。

## 构建

```bash
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

注意：`clone_key.p12` 是演示用签名密钥，正式产品应换成自己的密钥，并注意不要在客户端泄露生产签名密钥。
