# Kotlin / Android 默认规则即可，本工程未开启混淆。
# 保留 OkHttp 平台类（防止 okhttp 反射初始化被裁剪，release 若开混淆需保留）
-keep class okhttp3.internal.platform.** { *; }
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
