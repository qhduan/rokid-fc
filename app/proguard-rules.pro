# 保留 NES 模拟器库的 JNI 类和方法不被混淆
-keep class com.ym.library.** { *; }
-dontwarn com.ym.library.**
