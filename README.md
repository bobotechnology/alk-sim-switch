# ALK切卡

Android 应用：连接设备 WiFi 后，通过管理页面切换外置 SIM 卡或内置 SIM 卡。

设备指 ALK / MF783 便携式 WiFi 设备（下文简称「设备」）。本应用在 ALK（MF783）上验证；同固件其他机型未逐一测试。

![主界面（浅色 / 深色）](docs/screenshot.png)

## 系统要求

- Android 8.0（API 26）及以上
- 手机已连接设备 WiFi
- 可访问管理地址（默认 `http://192.168.100.1`）

## 安装

1. 从 [Releases](https://github.com/Dylan-rev/alk-sim-switch/releases/latest) 下载最新签名正式包（`alk-sim-switch-*.apk`）
2. 侧载安装
3. 连接设备 WiFi

## 使用

1. 打开应用，等待状态显示「已连接设备」
2. 如需修改管理地址或管理密码，打开「设备设置」（管理密码默认 `admin`）
3. 选择「切到外置 SIM 卡」或「切到内置 SIM 卡」，确认后等待流程结束

切卡期间设备 WiFi 会中断。流程约需 10 秒（含指令间隔）。若完成后手机仍无网络，请重新连接设备 WiFi。

## AT 指令

| 步骤 | 指令 | 说明 |
|------|------|------|
| 1 | 管理页面登录 | `goformId=LOGIN`，密码为 Base64 |
| 2 | 切卡 | `AT+ZCARDSWITCH=0` 外置 SIM 卡；`=1` 内置 SIM 卡 |
| 3 | 关闭射频 | `AT+CFUN=0` |
| 4 | 打开射频 | `AT+CFUN=1` |

指令经管理页面接口 `ALK_EXC_AT_CMD1` 下发。

## 已知限制

- 「上次切到」仅为本应用本地记录，不是从设备实时读取
- 管理密码使用 EncryptedSharedPreferences 存储；若系统无法提供加密存储，密码仅保存在内存中，进程结束后失效
- 切卡结果不持久：设备重启后卡选择可能恢复为固件默认值（需再次切卡）
- 未验证非 MF783 / 非同固件机型

## 编译

- JDK 17
- Android SDK（含 `platforms;android-35`）

```bash
cp keystore.properties.example keystore.properties
# 填写签名配置后：

./gradlew assembleRelease
./gradlew assembleDebug
```

`main` 分支的 GitHub Actions 构建签名正式包，产物位于 Actions Artifacts；发版时上传至 Releases。

## License

[MIT](LICENSE)
