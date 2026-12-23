# Add project specific ProGuard / R8 keep rules here.
# For more details, see https://developer.android.com/studio/build/shrink-code

# Keep Gson data models so reflection-based serialization works properly
-keepclassmembers class * {
    @com.google.gson.annotations.SerializedName <fields>;
}
-keep class com.sumiri.gss.data.model.** { *; }

# smbj & mbassy optional Java SE references
-dontwarn javax.el.**
-dontwarn org.ietf.jgss.**
-dontwarn com.hierynomus.**
-dontwarn net.engio.mbassy.**

# OkHttp & Okio
-dontwarn okhttp3.**
-dontwarn okio.**
