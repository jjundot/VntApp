# VNT Android

把手机、电脑和服务器连到同一个虚拟网络，通过虚拟 IP 访问其他设备。

本项目基于原作者的 [vnt-dev/VntApp](https://github.com/vnt-dev/VntApp)，使用 [jjundot/vnt](https://github.com/jjundot/vnt) 核心。

## 这个版本的改进

- **直连优化**：CGNAT 下公网打洞受限，因此优先尝试 IPv6 直连，也优化了同一局域网的 IPv4 直连。切换 Wi‑Fi 或移动网络后会自动重新探测。
- **安卓 DNS 接管**：可在「网络设置」开启或关闭，也可自定义 IPv4 DNS。
- **热点接入（需 root）**：连接手机热点的设备也可以访问 VNT 网络及已配置的子网。
- **状态与诊断**：可查看直连或中继状态，并在网络总览底部导出诊断日志。

## 下载与使用

1. 在 [GitHub Releases](https://github.com/jjundot/VntApp/releases/latest) 下载并安装 APK。大多数手机选 **ARM64**，不确定架构时选**通用版**。
2. 打开「组网配置」，填写服务器地址和网络编号，或粘贴 VNTS 订阅链接。
3. 回到「网络总览」点击「启动」。首次启动时按系统提示允许 VPN 连接。
4. 连接成功后，在设备列表查看对端虚拟 IP，用它访问对方的服务。

支持 Android 7.0 及以上系统。项目采用 [Apache License 2.0](LICENSE)。
