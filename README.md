# Myesim

一款基于 OpenEUICC / EasyEUICC 开发的 Android eSIM 管理工具，支持本机可插拔 eSIM（小白卡）、WiFi 无线调试读卡、蓝牙 eSIM 读卡器及 USB 读卡器，提供配置文件下载、启用/切换、删除、卡片详情查看、日志记录与多语言界面（简体中文、繁體中文、English、日本語）。

An Android eSIM manager based on OpenEUICC / EasyEUICC, supporting removable eUICC cards, WiFi wireless debugging, Bluetooth eSIM card readers, and USB CCID readers, with profile download, switching, deletion, card details, logging, and multi-language support.

## 功能特点 / Features

- **本机可插拔 eSIM（小白卡）**：支持双卡槽识别（SIM 1 / SIM 2）、热插拔自动刷新与桌面长按 STK 快捷方式。
- **WiFi 无线调试读卡**：支持通过 Android 无线调试配对码连接，读取本机物理卡槽 eSIM。
- **蓝牙 eSIM 读卡器**：支持主流蓝牙 eSIM 读卡器协议，可扫描、连接并直接管理卡内配置文件。
- **USB CCID 读卡器**：支持标准 T=0 USB CCID 读卡器。
- **配置管理**：支持扫描二维码或手动输入 LPA 码下载 eSIM、启用/停用、重命名、删除及查看 EID 与卡片能力。

## 说明 / Notes

- **蓝牙兼容性说明**：当前版本（v1.0.1）蓝牙管理功能**仅测试了 beSIM 读卡器，其它品牌暂未测试**。
- **Bluetooth Compatibility**: In the current version (v1.0.1), the Bluetooth management feature has **only been tested with the beSIM card reader; other brands have not been tested yet**.

## 下载安装 / Download

请前往本仓库的 [Releases](https://github.com/Danny149/Myesim/releases) 页面下载最新版本的 APK 安装包。

## 致谢与许可 / License

本项目基于 [OpenEUICC / EasyEUICC](https://gitea.angry.im/PeterCxy/OpenEUICC) 开发，遵循原项目开源协议（详见 `LICENSE`）。
