# Gson 反射与泛型签名规则
-keepattributes Signature
-keepattributes *Annotation*
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken

# 通信报文及持久化模型由 Gson 反射解析，需保留字段名与无参构造
-keep class com.phoneconsole.client.model.** { *; }
-keep class com.phoneconsole.client.net.ChannelStore$Channel { *; }
-keep class com.phoneconsole.client.net.ConnectionManager$UsbUnlockState { *; }
-keep class com.phoneconsole.client.camera.CameraConfig { *; }
