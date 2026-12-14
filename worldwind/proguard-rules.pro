# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

# Ktor Client okhttp3
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.slf4j.**
-dontwarn javax.persistence.**

# Kotlinx Serialization
-keep,includedescriptorclasses class earth.worldwind.**$$serializer { *; }

# OrmLite models
-dontwarn com.j256.ormlite.**
-keep class com.j256.ormlite.**
-keep @com.j256.ormlite.table.DatabaseTable class * { *; }
# Rows whose table name is given at runtime carry no @DatabaseTable (GpkgBlobRow, GpkgTileUserData): keep the
# no-arg constructor OrmLite creates them with and the fields it maps.
-keepclasseswithmembers class * {
    @com.j256.ormlite.field.DatabaseField <fields>;
    <init>();
}
-keep class ** implements com.j256.ormlite.field.DataPersister { *; }
-keepclassmembers class * implements com.j256.ormlite.dao.Dao {
    public <init>(...);
}

# Proj4J projection instance creation via reflection
-keepclassmembers class * implements org.locationtech.proj4j.proj.Projection {
    public <init>(...);
}

# GeoJSON deserialization library
-keep class io.data2viz.geojson.jackson.** {
   *;
}