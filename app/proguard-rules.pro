# 默认不混淆（这个 App 依赖反射访问 Shizuku 与 Xposed，混淆收益低风险高）
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
