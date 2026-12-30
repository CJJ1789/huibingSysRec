# 王会兵伴侣内录 —— R8 规则
#
# release 开启 minify + shrinkResources：没用到的 UI 组件（mochi / Compose / 字体等）
# 以及没引用的资源会被裁掉，减小安装包和运行内存占用。
# 这里只保留「运行时靠字符串 / 反射才能找到」的类。

# 1) 守护进程整包：由 app_process 通过类名字符串 com.micloop.app.daemon.MicServerMain 启动，
#    内部还有大量隐藏 API 反射（ActivityThread / AudioSystem / AudioManager 等），不能混淆不能删
-keep class com.micloop.app.daemon.** { *; }

# 2) Shizuku：ShizukuBridge 反射调用 Shizuku.newProcess(String[], String[], String)
#    （Shizuku 13.x 把它标成了 private）；库本身也依赖 Binder 代理不被裁掉
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }

# 3) 清单里声明的组件（Activity / Service / Receiver）由 AAPT 自动生成 keep 规则，这里不用再写

# 4) 包体精简：丢掉行号表与局部变量表。R8 默认会保留这两张表（占用 dex 很大一块），
#    我们的诊断信息都写在日志文本里、不依赖堆栈行号，可以安全去掉。
-keepattributes SourceFile
-keepattributes !LineNumberTable,!LocalVariableTable
