# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# disable obfuscation
-dontobfuscate

# Keep JNI interface
-keep class org.fcitx.fcitx5.android.core.* { *; }
# LearningNative callbacks are only invoked from native code (JNI GetStaticMethodID),
# so R8 would otherwise strip them in minified release builds.
-keep class org.fcitx.fcitx5.android.learning.LearningNative { *; }
-keep class org.fcitx.fcitx5.android.data.pinyin.customphrase.PinyinCustomPhrase {
    public <init>(...);
}

# Keep dependency magic
-keep class ** extends org.mechdancer.dependency.Component {
    int hashCode();
    boolean equals(java.lang.Object);
}

# Keep ClipCascade kotlinx.serialization models & serializers
-keep,includedescriptorclasses class org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeCustomHeader,
    org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeRegexRule,
    org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.WireClipboardMetadata,
    org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.WireClipboardMessage,
    org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.EncryptedEnvelope,
    org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.PersistedCookie {
    *;
}
-keep,includedescriptorclasses class org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.*$Companion {
    *** serializer();
}
-keep,includedescriptorclasses class org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.*$$serializer {
    *;
}

# remove kotlin null checks
-processkotlinnullchecks remove

# Uncomment this to preserve the line number information for
# debugging stack traces.
-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile
