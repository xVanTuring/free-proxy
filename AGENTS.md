# FreeProxy 项目构建与发布约定

本文档记录本项目的打包环境要求、发布流程以及 F-Droid 官方仓库的维护规范，供后续在构建机（如 `bazzite`）上继续开发与发版时遵循。

## 1. 构建环境要求

- **JDK 版本**：打包 Release APK 必须使用 **OpenJDK 21**（与 F-Droid 构建服务器对齐；`app/build.gradle.kts` 中 `sourceCompatibility`、`targetCompatibility` 与 `jvmTarget` 均为 21）。使用其他主版本 JDK 可能导致可复现构建校验出现字节差异。
- **Android SDK**：安装 **Android SDK Platform 36** 及对应的 Build-Tools（当前 `compileSdk = 36`、`targetSdk = 36`、`minSdk = 24`）。
- **工具链版本约束**：当前停留在 **Gradle 9.1.0 + AGP 8.13.2 + compileSdk 36**。升级更高版本的 AndroidX（如 `androidx.core` 1.19+、`androidx.lifecycle` 2.11+）会要求 AGP 9.1 / compileSdk 37，升级前需先确认 F-Droid 构建环境支持。
- **本机路径配置**：在仓库根目录配置 `local.properties`（不纳入 Git）：
  ```properties
  sdk.dir=/path/to/android-sdk
  ```
- **常用命令**：
  ```bash
  ./gradlew testDebugUnitTest   # 单元测试
  ./gradlew assembleDebug       # 调试包
  ./gradlew clean assembleRelease  # 发布包（开启 R8 与资源压缩）
  ```

## 2. 发布签名配置

- 签名配置放在仓库根目录的 `keystore.properties`（已在 `.gitignore` 中忽略，**切勿提交到版本库**）：
  ```properties
  storeFile=/path/to/xVanTuring.jks
  storePassword=<密码>
  keyAlias=key0
  keyPassword=<密码>
  ```
- 当 `keystore.properties` 不存在时（例如 F-Droid 构建服务器），Gradle 会产出未签名 Release APK，供 F-Droid 与 GitHub Release 中的已签名 APK 进行可复现性比对。
- **签名证书指纹必须保持不变**（与 `fdroiddata` 中的 `AllowedAPKSigningKeys` 一致）：
  - SHA-256：`1ddc10dc11d6c241638844173423952365615f2e641fdfe9a8da001e86481021`
- 打包后可用以下命令验证证书指纹：
  ```bash
  apksigner verify --print-certs FreeProxy-<versionName>.apk
  ```

## 3. F-Droid 上架现状与自动更新机制

- **已上架官方主仓库**：
  - 首次上架 MR：[fdroid/fdroiddata!44911](https://gitlab.com/fdroid/fdroiddata/-/merge_requests/44911)（已于 2026-08-12 合并）
  - 线上元数据文件：[metadata/tech.xvanturing.freeproxy.yml](https://gitlab.com/fdroid/fdroiddata/-/blob/master/metadata/tech.xvanturing.freeproxy.yml)
  - F-Droid 包信息接口：`https://f-droid.org/api/v1/packages/tech.xvanturing.freeproxy`
- **自动更新机制（通常无需手动向 `fdroiddata` 提 MR）**：
  - `fdroiddata` 元数据已配置：
    - `AutoUpdateMode: Version`
    - `UpdateCheckMode: Tags`
    - `Binaries: https://github.com/xVanTuring/free-proxy/releases/download/v%v/FreeProxy-%v.apk`
    - `AllowedAPKSigningKeys: 1ddc10dc11d6c241638844173423952365615f2e641fdfe9a8da001e86481021`
  - 每次向 GitHub 推送 `vX.Y.Z` 标签并发布对应 Release 后，F-Droid 的 `checkupdates-bot` 会自动检测新标签并在 `fdroid/fdroiddata` 创建更新 MR，经 CI 构建与可复现校验通过后自动合入发布。
- **仓库内模板文件说明**：本仓库的 `fdroid/tech.xvanturing.freeproxy.yml` 仅作参考，F-Droid 实际读取的是 `fdroid/fdroiddata` 仓库里的同名文件。

## 4. 必须持续遵守的 F-Droid 合规要求（对应 MR !44911）

1. **可复现构建（Reproducible Builds）**：
   - 保持 `app/build.gradle.kts` 中 `vcsInfo { include = false }`，避免将构建时机相关的 git commit 信息写入 APK。
   - 保持 `app/build.gradle.kts` 中 `dependenciesInfo { includeInApk = false; includeInBundle = false }`，禁止写入 Google Play 专有的 `Dependency metadata` 签名块（`0x504b4453`），否则 F-Droid 扫描器会以 `extra signing block 'Dependency metadata'` 拒绝。
   - 使用 **OpenJDK 21** 在对应版本 tag 的干净工作区执行发布构建。
   - GitHub Release 附件 URL 必须严格符合 `https://github.com/xVanTuring/free-proxy/releases/download/v<versionName>/FreeProxy-<versionName>.apk`。
   - 签名证书 SHA-256 指纹必须与 `AllowedAPKSigningKeys` 一致。
2. **开源与 Inclusion Policy**：
   - 不得引入非自由/闭源依赖，不得向代码库提交预编译二进制文件（`.jar`、`.so`、`.aar` 等）。
   - 应用内更新检查（`UpdateChecker.kt`）只允许查询版本号并引导跳转到 GitHub 发布页，**不得**自动下载或安装 APK，**不得**申请 `REQUEST_INSTALL_PACKAGES` 权限。
3. **Fastlane 商店元数据规范**（位于 `fastlane/metadata/android/{en-US,zh-CN}/`）：
   - F-Droid 会直接从本仓库抓取应用标题、简介、完整描述、更新日志、图标与截图。
   - 每次发布新版本必须新增双语更新日志 `changelogs/<versionCode>.txt`（单文件不超过 500 字符）。
   - `short_description.txt` 不超过 80 字符；`full_description.txt` 不超过 4000 字符。
   - 若修改图标，运行 `art/render-icon.sh` 重新导出 512×512 的 `images/icon.png`。

## 5. 新版本发布标准步骤

1. 确认当前分支工作区干净，运行 `./gradlew testDebugUnitTest` 通过全部测试。
2. 在 `app/build.gradle.kts` 中递增 `versionCode` 并更新 `versionName`（`X.Y.Z`）。
3. 在 `fastlane/metadata/android/en-US/changelogs/` 和 `fastlane/metadata/android/zh-CN/changelogs/` 下新增 `<versionCode>.txt`；如有功能变化同步更新 `full_description.txt` 和 README。
4. 提交发布 commit，打标签 `vX.Y.Z`，并推送分支和标签到 `origin`。
5. 确认当前使用 **JDK 21** 后，执行 `./gradlew clean assembleRelease`，将 `app/build/outputs/apk/release/app-release.apk` 复制并重命名为 `FreeProxy-<versionName>.apk`。
6. 上传前核查 APK：
   - `aapt2 dump badging FreeProxy-<versionName>.apk` 确认 `versionCode` 和 `versionName` 正确。
   - `apksigner verify --print-certs FreeProxy-<versionName>.apk` 确认 SHA-256 指纹为 `1ddc10dc11d6c241638844173423952365615f2e641fdfe9a8da001e86481021`。
   - 确认 APK 签名块中不含 `0x504b4453`（Google Play Dependency Metadata）。
7. 在 GitHub 创建 `vX.Y.Z` Release 并上传 `FreeProxy-<versionName>.apk`。
8. 等待 F-Droid `checkupdates-bot` 自动创建更新 MR，跟进其 CI 流水线中的 `fdroid build` 与 `check apk` 结果。

## 6. 当前待跟进事项（2026-12-29）

- `v1.1.0`（`versionCode = 5`）已发布 GitHub Release，`checkupdates-bot` 已自动创建 [fdroid/fdroiddata!64857](https://gitlab.com/fdroid/fdroiddata/-/merge_requests/64857)。
- 在新打包机环境就绪后，请查看 MR !64857 对应流水线（[Pipeline #3258639756](https://gitlab.com/fdroid/checkupdates-bot-fdroiddata/-/pipelines/3258639756)）的结果：
  - 若流水线全部通过，等待 F-Droid 合并并发布即可。
  - 若 `fdroid build` 报可复现构建不一致，确认是否因旧机器 JDK 版本差异引起，在 `bazzite` 上使用 OpenJDK 21 重新构建并按需处理（同时留意 `UpdateChecker.kt` 是否收到维护者意见）。
