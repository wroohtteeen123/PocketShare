# 源码交付说明

版本：PocketShare 1.4.3（versionCode 28）
整理日期：2026-12-13

## 内容与调整

本目录为独立发布源码副本，包含应用源码和资源、ARM64 Samba 运行库、已有第三方许可证、Gradle Wrapper、自定义 C 源码和维护工具。未包含签名密钥、密码文件、本机 SDK 配置、Git 历史、IDE 私有配置、构建缓存、APK、日志、工具链安装包、旧版本副本或独立宣传网站。

app/src 文件与整理时原工程逐一比较 SHA-256，文件数为 622，内容匹配。发布副本的 release 配置仅在证书和签名环境变量均存在时启用签名；无私钥时生成未签名 APK。Windows 发布脚本不依赖原作者的 DPAPI 密码文件。WSL 脚本从自身位置定位项目；原生维护仍需要额外工具链和上游源码。

SHA256SUMS.txt 列出本交付目录所有文件的 SHA-256（不含该清单自身）。

## 许可状态

应用源码尚未声明开源许可证；未擅自替著作权人选择 LICENSE。公开作为开源项目发布前，应由著作权人确定授权条款。

随附 app/src/main/assets/licenses/native-components.txt 明确说明现有原生组件清单并非完整许可审计。现有许可文件已保留，各预编译组件的精确来源、适用声明与所需对应源码仍待补齐。本目录没有包含 Samba 及所有第三方库的完整对应源码，不能将本次整理视为这些发布事项已经完成。

## 验证

- Windows 正式版 assembleRelease 构建成功，release lint 检查通过。
- APK 清单版本为 1.4.3（versionCode 28），APK Signature Scheme v2 签名验证通过。
- 未进行设备端安装及 SMB 运行测试。