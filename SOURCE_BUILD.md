# 点击助手B 远程控制源码说明

- 基础：TouchTool（mr-bogey/TouchTool）+ DD-Remote 被控端/控制端移植。
- 新增模块：`ddadb`、`ddremote`、`ddcontroller`。
- `ddcontroller/libs/ddcore.aar` 为内容内置 Go 控制核心的预编译产物；其源码位于 `ddcontroller/go-core`，页面资源在其中的 `shell/`。
- `ddremote` 内含被控端引擎、Shizuku 启动、虚拟屏、编码器、WebRTC/TSNet 原生库等。
- 需要自行准备 `local.properties`（sdk.dir、签名信息）和 release keystore，签名密钥没有上传到仓库。
- 构建：`./gradlew :app:assembleRelease`。
- 远程更新清单：`update.json`，默认会尝试 `main/master` 的 raw 地址以及 Releases 的 latest 清单。
