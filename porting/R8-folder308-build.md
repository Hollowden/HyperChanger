# R8 Folder Animation Build

This branch contains the HyperChanger source used for the 1.2.3-kzg.8 folder308-r2-R8 APK.

The 308 folder backdrop follows the stock folder progress and measured icon/grid bounds. Icon and expanded-grid layout scales are converted separately. The native animation has passed build and binary contract checks. Runtime verification across folder sizes and positions remains pending.

Build with JDK 17 and Android SDK 37 using the existing release R8 configuration. Supply your own release signing properties. The current local ndkPath in app/build.gradle.kts points to .build-tmp/android-ndk-r30; install NDK 30.0.16248370 there or configure ndkPath for your environment.

The distributed APK additionally contains two legacy relocated WeChat/HeyBox DEX overlays. Gradle alone does not include those overlays. Their existing reconstruction instructions and patches are in porting/superliquid-port. The full external original SuperLiquid implementation is not included in this repository. Rebuilding the complete distributed overlay payload requires the original inputs described there.

The cancelled experimental iOS system app-launch spring prototype is not integrated. This build does not include the later discussed background polling power optimization.

The application version remains 1.2.3-kzg.8 / 1020309. The folder308-r2-R8 filename suffix identifies this packaging revision.
