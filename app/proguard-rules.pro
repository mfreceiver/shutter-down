# SPDX-License-Identifier: GPL-3.0-only
# R8 keep rules for shutter-down release builds.
# Only rules needed to keep reflectively-loaded or bytecode-generated entry points intact;
# everything else is shrunk/obfuscated by design.

# --- smbj / smbc ---
# smbj resolves SMB dialects, authentication and transport providers via java.util.ServiceLoader
# (META-INF/services files are consumed by name at runtime), so SPI implementation classes and
# their no-arg constructors must survive shrinking and keep their original names.
-keep class com.hierynomus.smbj.** { *; }
-keep class com.hierynomus.smbj.share.** { *; }
-keep class com.hierynomus.mssmb2.** { *; }
-keep class com.hierynomus.msdtyp.** { *; }
-keep class com.hierynomus.spnego.** { *; }
-keep class com.hierynomus.security.jar.** { *; }
-keep class com.rapid7.client.dcerpc.** { *; }
-keep class bcpkixhome.** { *; }
# smbc (jcifs-style) also loads transports/providers reflectively.
-keep class jcifs.** { *; }
# Generic safety net: keep all ServiceLoader registrations from third-party libs.
-keepdirectories META-INF/services/**
-keepnames class ** implements javax.security.auth.spi.LoginModule

# --- BouncyCastle ---
# SMBJ 0.15.0 uses the lightweight BC API directly through BCSecurityProvider.
# Let R8 trace those calls. Recheck the minified APK's SMB paths on upgrades,
# especially if a future client starts looking up a JCA provider by name.
-keepnames class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**

# --- Room ---
# Room generates implementation classes at compile time and instantiates them reflectively
# (Class.forName on generated *_Impl names), plus validates entities/DAOs by name.
-keep class androidx.room.RoomDatabase { *; }
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao class * { *; }
-dontwarn androidx.room.paging.**

# --- kotlinx.coroutines ---
# Internal classes are accessed via @InternalCoroutinesApi-marked paths and debug agent probes;
# keep names so exceptions/probes stay resolvable, let R8 shrink bodies.
-keepnames class kotlinx.coroutines.internal.** { *; }
-keepnames class kotlinx.coroutines.debug.** { *; }
-dontwarn kotlinx.coroutines.debug.**

# --- Compose / generated code ---
# Compose tooling and preview lookup uses reflection on generated classes; keep names only.
-keepnames class cn.vectory.shutterdown.** { *; }
# Enum values are looked up via values()/valueOf() generated reflectively by Room and serialization.
-keepclassmembers enum cn.vectory.shutterdown.** { *; }

# --- Third-party noise ---
# smbj optional deps (netty, proxylib) are not on the classpath.
-dontwarn com.beust.jcommander.**
-dontwarn org.slf4j.impl.**
-dontwarn javax.security.sasl.**
# mbassy (via smbj) has an optional EL filter path using javax.el, not present on Android.
-dontwarn javax.el.**
# --- mbassador (smbj event bus) ---
# SMBEventBus/MBassador discovers @Handler methods and reflectively instantiates the
# matching handler wrapper classes (requires a SubscriptionContext constructor);
# R8 shrinking/obfuscation breaks that reflective instantiation (0.0.2 release crash:
# "The provided handler invocation did not specify the necessary constructor ... (SubscriptionContext)").
-keep class net.engio.mbassy.** { *; }
# org.ietf.jgss (SPNEGO/Kerberos path of smbj) is not resolvable on the Android compile classpath.
-dontwarn org.ietf.jgss.**
