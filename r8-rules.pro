# R8 收缩规则（回声 Echo）
# 说明：依赖里有 kotlin-reflect / coroutines / stdlib，但 app 自己只用 gson；
# litertlm 与 sherpa 经 JNI 按类名、方法名访问，反射拿不到，必须整包保留。

-keepattributes Signature,*Annotation*,EnclosingMethod,InnerClasses,SourceFile,LineNumberTable

# app 自身：Model* 经 Gson 反射序列化（依赖泛型签名），其余保留便于崩溃堆栈可读
-keep class dev.echo.app.** { *; }

# JNI 桥接层
-keep class com.google.ai.edge.litertlm.** { *; }
-keep class com.k2fsa.sherpa.onnx.** { *; }

# Gson：TypeToken 的匿名子类靠泛型签名工作
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken

# 第三方库引用了编译期才有/可选的类，缺了不影响运行
-dontwarn **
