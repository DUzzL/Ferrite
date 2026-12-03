package me.apika.apikaprobe.gametest;

import java.util.Locale;

import net.minecraft.gametest.framework.GameTestHelper;

import me.apika.apikaprobe.RustBridge;

/** Decides whether a test that needs the native library can run. */
final class Native {
	private Native() {}

	/**
	 * True if the library is loaded. A build without a library for this
	 * platform skips the test; a bundled library that did not load fails it.
	 */
	static boolean availableOrSkip(GameTestHelper helper) {
		if (RustBridge.NATIVE_AVAILABLE) {
			return true;
		}
		String resource = hostResource();
		if (resource != null && RustBridge.class.getResource(resource) != null) {
			helper.fail("native library is bundled but did not load");
		}
		helper.succeed();
		return false;
	}

	// Same folders the build stages the libraries in.
	private static String hostResource() {
		String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
		String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
		boolean arm = arch.contains("aarch64") || arch.contains("arm64");
		String base = "/assets/ferrite/natives/";
		if (os.contains("mac") || os.contains("darwin")) return base + "macos/librust_mod.dylib";
		if (os.contains("linux")) return base + (arm ? "linux-aarch64" : "linux") + "/librust_mod.so";
		if (os.contains("windows")) return base + "windows/rust_mod.dll";
		return null;
	}
}
