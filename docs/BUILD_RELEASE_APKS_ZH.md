# 构建 lightstop 0.7.2 通用 APK

版本号为 0.7.2，版本代码为 15。项目根目录的 `gradle.properties` 已设置 `splitApks=false`。一次 APK 构建会生成一个安装包，包含 `arm64-v8a`、`armeabi-v7a` 和 `x86_64`。文件名可能不含 `universal`。

## 使用 Android Studio 签名

1. 打开包含 `settings.gradle.kts` 和 `gradlew.bat` 的项目根目录，等待 Gradle 同步完成。使用 JDK 17、Android SDK 36.1、NDK 27.0.12077973 和 CMake 3.22.1。项目已包含 OpenCV 和测光模型。
2. 选择 **Build → Generate Signed Bundle / APK → APK**，模块选 `app`。
3. 如果要覆盖安装旧版，请沿用原发布密钥和别名。将密钥库保存在项目目录之外。
4. 选择 `release`，指定一个空的输出目录，生成签名 APK。
5. 可用 Android Studio 的 **Analyze APK** 查看包内的 `lib/`，确认三个架构的目录都存在。

## 命令行验证

在项目根目录运行以下命令。

```powershell
.\gradlew.bat :app:assembleRelease -PsplitApks=false
```

默认输出到 `app/build/outputs/apk/release/`。此命令没有配置正式签名，分发前请使用上面的签名步骤。

## 上传前

发布源码请使用构建前保留的干净副本。不要打包签名密钥、密码、本机 SDK 配置、IDE 缓存或构建目录。将签名 APK 作为单独的发布附件上传。
