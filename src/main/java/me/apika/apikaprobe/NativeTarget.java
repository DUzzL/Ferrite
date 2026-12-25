package me.apika.apikaprobe;

import java.util.Locale;

// Pure OS/arch -> jar resource mapping kept separate from RustBridge so unit
// tests can exercise it without triggering RustBridge's static native load.
final class NativeTarget {
  private NativeTarget() {}

  static String nativeResourceFor(String osName, String osArch) {
    if (osName == null || osArch == null) return null;
    String os = osName.toLowerCase(Locale.ROOT);
    String arch = osArch.toLowerCase(Locale.ROOT);
    boolean isX64 = arch.equals("amd64") || arch.equals("x86_64");
    boolean isArm64 = arch.equals("aarch64") || arch.equals("arm64");

    // Check macOS/Darwin before Windows because "darwin" contains "win".
    if (os.contains("mac") || os.contains("darwin")) {
      return (isArm64 || isX64) ? RustBridge.NATIVE_MACOS : null;
    }
    if (os.startsWith("windows")) {
      return isX64 ? RustBridge.NATIVE_WINDOWS : null;
    }
    if (os.contains("linux")) {
      if (isX64) return RustBridge.NATIVE_LINUX;
      if (isArm64) return RustBridge.NATIVE_LINUX_AARCH64;
      return null;
    }
    return null;
  }
}
