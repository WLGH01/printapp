# 无线打印 2.1.0

**[下载 Android 安装包](https://github.com/WLGH01/printapp/releases/download/v2.1.0/WirelessPrint-v2.1.0.apk)** · [最新发布](https://github.com/WLGH01/printapp/releases/latest) · [版本记录](https://github.com/WLGH01/printapp/releases)

在 Android 7.0 及以上设备上预览文档，确认后由应用直接向 CUPS 队列发送 IPP Print-Job。无需启用系统打印服务或安装打印插件。

## 界面预览

| 选择内容与查看任务 | 四点裁切文档 | 选页、份数与打印预览 |
| :---: | :---: | :---: |
| ![无线打印首页](docs/screenshots/home.png) | ![拖动四角拉正文档](docs/screenshots/scan.png) | ![A4 文档预览与确认打印](docs/screenshots/preview.png) |

截图由 Android 界面测试渲染，队列状态、任务和文档使用示例数据。点击图片可查看大图。

## 安装与升级

- **本机签名的 2.0.0 和 2.1.0 测试版**可直接安装本次正式包。显示版本为 2.1.0，内部版本号已升至 5。
- **GitHub Releases 的 1.0.0、1.0.1** 使用了不同的临时签名。请先记下打印机地址，保存需要的文件，再卸载旧版并安装本次 APK。卸载会清除本地配置和任务记录。旧版 Actions 测试包若提示签名冲突，也需这样处理。
- 从本版开始，正式版固定使用同一签名。日常更新请从 [Releases](https://github.com/WLGH01/printapp/releases/latest) 下载。

## 连接打印机

1. 将手机连到打印服务器所在的局域网。默认队列为 `ipp://192.168.3.200:631/printers/Samsung_M2020`。
2. 在首页右上角打开设置。可输入完整的 IPP、IPPS、HTTP 或 HTTPS 地址，也可填服务器 IP 并点「查找服务器上的队列」。只输入 IP 时默认采用 631 端口和原有三星队列路径。
3. 保存后查看状态。点首页打印机名称可切换已保存的队列，选「新增」可再保存一台打印机。首页读取队列是否接受任务、是否暂停以及是否支持 PDF。服务器可用时，打印机仍可能缺纸、断电或断开 USB。
4. 点「打印测试页」进入预览，点「确认打印」后才会发送。收到任务号表示服务器已接收，首页可见时每 5 秒查询当前队列中的未完成记录。点任务可以手动查看状态或请求取消。

## 支持的内容

- PDF 原文件直传。加密文档请先解密。
- 照片和扫描件可每页拼 1、2、4 或 9 张。点「整理」调整顺序、旋转或移除，再点「应用」生成新预览。原图不变。点「添加」可继续导入相册图片。
- 文档扫描支持四点拉正、旋转、漂白、黑白、灰度、多页追加和导出。
- 身份证正反面按 85.6 × 54 mm 卡位排在同一页。须先裁去背景，实际尺寸受驱动缩放影响。
- 文字支持标题、字号、居中、分页与时间页脚。
- 网页按加载后的画面分页，登录、动态加载或悬浮内容可能影响结果，请检查预览。
- 从其他应用分享图片、PDF、文字与链接，仍需在预览中确认。

## 打印与保存

支持 A4、1 至 99 份、当前页、全部页、奇数页、偶数页或自定义页码，如 `1,3-5`。点页码可跳转，点预览后可双击放大、双指缩放和拖动。重排图片后请重新选页。奇偶页按排版后的纸面编号选择，每次发送一组页码，手动双面请先用两页确认翻纸方向和出纸顺序。黑白、方向和铺满偏好自动记忆。保存 PDF 会输出所有页，打印份数、页码与颜色请求仅用于打印。

需使用可直接接收 PDF 的队列。暂不支持要求账号认证的队列。部分驱动会调整颜色、份数和缩放。若队列未声明支持页码范围，应用会阻止发送指定页任务。IPP 和 HTTP 为明文连接，请仅在可信局域网使用，支持 TLS 的服务器可使用 IPPS 或 HTTPS。提交后若未收到有效回执，先到 CUPS 检查任务，避免重复打印。

## 本地构建

使用 JDK 17、Gradle 8.9 和 Android SDK 35，在项目根目录执行以下命令。

```sh
gradle :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

调试包在 `app/build/outputs/apk/debug/app-debug.apk`。测试使用本地模拟 IPP 服务和 Robolectric，不会向实体打印机发送文档。运行界面测试可在 `app/build/` 生成上面的三张截图。

### 正式版签名与发布

维护者把原签名文件 `release.p12` 和密码文件 `store.pass` 保存在个人目录 `~/.android/wirelessprint/`，也可用环境变量 `WIRELESSPRINT_KEY_DIR` 指定目录。请将这两个文件安全备份，切勿提交。仓库只保存[证书 SHA-256 指纹](gradle/release-cert.sha256)。

1. 更新 `app/build.gradle.kts` 中的 `versionName`，并递增 `versionCode`。
2. 运行 `gradle :app:testDebugUnitTest :app:lintRelease :app:assembleRelease`。维护者的 Debug 和 Release 包共用固定签名。签名缺失或指纹不符时，正式构建会失败。普通开发环境仍可使用自己的调试签名。
3. 将 `app/build/outputs/apk/release/app-release.apk` 命名为 `WirelessPrint-v版本号.apk`，随对应的 `v版本号` 标签发布到 GitHub Releases。GitHub Actions 在推送时检查无签名构建和测试，发布后下载并核对包名、版本、签名和调试标志。私钥仅在本地使用。
