# JC Clash v2 R8 规则：只做代码瘦身，不做混淆。
# 不混淆的原因：snakeyaml 靠反射建对象、libmihomo 的 JNI 方法名与
# AndroidManifest 里注册的类名都不能被改掉；瘦身本身已能省掉没用到的
# kotlin-stdlib 方法。
-dontobfuscate
-dontwarn **

-keepattributes Signature, InnerClasses, EnclosingMethod

# 界面与服务入口（Manifest 里按名字引用，不能裁）
-keep public class com.jcclash.MainActivity { *; }
-keep public class com.jcclash.MoreActivity { *; }
-keep public class com.jcclash.ConnectionsActivity { *; }
-keep public class com.jcclash.MiniVpnService { *; }
-keep public class com.jcclash.SubUpdateService { *; }
-keep public class com.jcclash.SubUpdateReceiver { *; }
-keepclassmembers class * extends android.app.Service { *; }
-keepclassmembers class * extends android.content.BroadcastReceiver { *; }

# 自家代码全部保留：R8 默认的类合并优化会把纯静态工具类
#（TrafficStats、CoreVerify、SubFetcher 等）的方法并进别的类，
# dex 里就找不到原类名，smoke check 失败、堆栈也难读；自家代码
# 本来就小，瘦身主要靠裁 kotlin-stdlib / snakeyaml / libmihomo，
# 保留自家类几乎不涨体积。
-keep class com.jcclash.** { *; }

# mihomo 核心 facade（含 JNI 方法）
-keep class io.github.oviron.libmihomo.** { *; }

# snakeyaml 靠反射解析 YAML，整体保留
-keep class org.yaml.snakeyaml.** { *; }
