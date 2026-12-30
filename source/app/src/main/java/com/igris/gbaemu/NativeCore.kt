package com.igris.gbaemu

import java.nio.ByteBuffer

/**
 * JNI facade over libgbabridge.so (mGBA core). All core-touching calls
 * except the ones funnelled through the emulation thread's command queue
 * must happen on the emulation thread — MainActivity enforces that.
 */
object NativeCore {
    init {
        System.loadLibrary("gbabridge")
    }

    external fun nativeVersion(): String
    external fun nativeCreate(): Boolean
    external fun nativeDestroy()
    external fun nativeLoadRom(path: String): Boolean
    external fun nativeReset()
    external fun nativeRunFrame()

    /** Direct buffer over the 240x160 mColor framebuffer (XBGR8). */
    external fun nativeGetVideoBuffer(): ByteBuffer?
    external fun nativeSetKeys(mask: Int)
    external fun nativeGetSampleRate(): Int

    /** Drain up to [maxFrames] stereo int16 frames into [buffer]; returns frames read. */
    external fun nativeReadAudio(buffer: ByteBuffer, maxFrames: Int): Int
    external fun nativeSaveState(path: String): Boolean
    external fun nativeLoadState(path: String): Boolean
    external fun nativeAddCheat(code: String): Boolean
    external fun nativeClearCheats()
    external fun nativeGameTitle(): String
    external fun nativeFrameCounter(): Int
    external fun nativeIsRomLoaded(): Boolean

    // ---- v2: memory search + freeze (cheat modifier) ----

    /** First exact-value scan over EWRAM+IWRAM. Returns match count, -1 on error. */
    external fun nativeMemScanFirst(sizeBytes: Int, value: Long): Int

    /**
     * Refine the active scan. Modes: 0 = equal to [value], 1 = changed,
     * 2 = unchanged, 3 = increased, 4 = decreased. Returns new count.
     */
    external fun nativeMemScanNext(mode: Int, value: Long): Int
    external fun nativeMemScanCount(): Int

    /** Packed (address shl 32) or current value for result [index]; -1 if invalid. */
    external fun nativeMemScanGet(index: Int): Long

    /** Current value at [address] for [sizeBytes] (1/2/4); -1 on error. */
    external fun nativeMemRead(address: Int, sizeBytes: Int): Long

    /** Lock [address] at [value]; the bridge re-writes it after every frame. */
    external fun nativeFreezeAdd(address: Int, sizeBytes: Int, value: Long): Boolean
    external fun nativeFreezeRemove(address: Int): Boolean
    external fun nativeFreezeClear()

    /** "HEXADDR,size,value;..." — empty string when no locks. */
    external fun nativeFreezeList(): String
}
