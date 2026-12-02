package me.apika.apikaprobe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class NativeTargetTest {

  @Test
  void mapsSupportedOsAndArchPairs() {
    assertEquals(RustBridge.NATIVE_MACOS, NativeTarget.nativeResourceFor("Mac OS X", "aarch64"));
    assertEquals(RustBridge.NATIVE_MACOS, NativeTarget.nativeResourceFor("Mac OS X", "x86_64"));
    assertEquals(RustBridge.NATIVE_MACOS, NativeTarget.nativeResourceFor("Darwin", "arm64"));
    assertEquals(RustBridge.NATIVE_WINDOWS, NativeTarget.nativeResourceFor("Windows 11", "amd64"));
    assertEquals(RustBridge.NATIVE_LINUX, NativeTarget.nativeResourceFor("Linux", "amd64"));
    assertEquals(RustBridge.NATIVE_LINUX_AARCH64, NativeTarget.nativeResourceFor("Linux", "aarch64"));
  }

  @Test
  void rejectsUnsupportedOsOrArchPairs() {
    assertNull(NativeTarget.nativeResourceFor("Windows 11", "aarch64"));
    assertNull(NativeTarget.nativeResourceFor("Linux", "riscv64"));
    assertNull(NativeTarget.nativeResourceFor("FreeBSD", "amd64"));
  }
}
