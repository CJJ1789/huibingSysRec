# 会兵 SysRec
 
这是一款使用ai生成的！面向安卓端快手直播伴侣的 Android 音频内录与混音注入工具。

在 Root 或 Shizuku 授权下，可将多个应用的声音、本地音频文件与真实麦克风采集混音，注入到指定目标应用的麦克风输入通道，支持多目标同时替换、固定低延迟、按音源调节音量、麦克风降噪和炸麦效果，并提供运行日志与音频链路诊断。
 
支持情况：
 
- Android 13 及以上
- Root 或 Shizuku 授权
- 多应用内录、本地音频与真实麦克风混音
- 目标应用与音频来源独立配置，固定低延迟
- 实时状态、日志与录音诊断
 
注意：本工具仅用于你拥有合法权利的音频采集与直播场景，请遵守相关法律法规及应用平台规则。

检查更新

应用启动时会静默读一次仓库根目录的 version.txt（一天最多一次），版本号比本机高就提示；设置页「关于」里也能手动检查。发布新版本时把 version.txt 第一行改成新版本号即可（第二行可选，写下载页地址），格式：

```
27.1.2
https://github.com/CJJ1789/huibingSysRec/releases
```

鸣谢
 
特别鸣谢
 
- 王会兵 —— 本应用以你命名
v.kuaishou.com/KrHX1Ehn
- 我自己
v.kuaishou.com/Jvuxkj6R

引用项目作者
 
- feice11 —— Mochi Compose / mochi-icons 作者
github.com/feice11/mochi-compose
- Kyant0 —— Capsule、AndroidLiquidGlass（圆角与玻璃效果实现）
github.com/Kyant0
- Lucide —— 图标库（mochi-icons 内置 Lucide 1.86）
lucide.dev
- MeowMic —— 降噪、噪声门与炸麦 DSP 参考
github.com/NanCheng-L/MeowMic
- liquid.refract.im —— 玻璃折射绘制方法参考
 
排名不分先后，感谢这些开源项目与作者。
