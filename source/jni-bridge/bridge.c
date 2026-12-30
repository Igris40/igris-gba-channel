/* JNI bridge for the GBA emulator app — milestone 3 (playable v1).
 *
 * Full bridge between the Kotlin shell (com.igris.gbaemu.NativeCore, a
 * Kotlin object, so the JNI receiver below is a jobject) and libmgba.
 * One core instance at a time, owned by statics in this file. The shell
 * drives everything from a single emulation thread; key input is the
 * only call made cross-thread in spirit (the shell funnels it through
 * its own atomic and calls nativeSetKeys from the emulation thread).
 *
 * Exposed surface:
 *   nativeVersion()          libmgba version string
 *   nativeCreate()           create + init the GBA core, video/audio setup
 *   nativeDestroy()          unload + deinit + free
 *   nativeLoadRom(path)      mCoreLoadFile + mCoreAutoloadSave + reset;
 *                            battery saves land beside the ROM via the
 *                            core's directory set (<rom name>.sav)
 *   nativeReset()
 *   nativeRunFrame()         one core->runFrame()
 *   nativeGetVideoBuffer()   direct ByteBuffer over the 240x160 mColor
 *                            framebuffer (native XBGR8: R in low byte)
 *   nativeSetKeys(mask)      GBA key bitmask (bit n = 1 << GBA_KEY_n)
 *   nativeGetSampleRate()    core audio sample rate (32768 on GBA)
 *   nativeReadAudio(buf, n)  drain interleaved int16 stereo frames into
 *                            a direct ByteBuffer; returns frames read
 *   nativeSaveState(path)    mCoreSaveStateNamed to an explicit file
 *   nativeLoadState(path)    mCoreLoadStateNamed from an explicit file
 *   nativeAddCheat(code)     GameShark/CodeBreaker/AR via mCheatDevice,
 *                            AUTODETECT format, one managed set "Igris"
 *   nativeClearCheats()      remove all cheat sets
 *   nativeGameTitle()        ROM header title ("" when none loaded)
 *   nativeFrameCounter()
 *   nativeIsRomLoaded()
 *   --- v2 additions (cheat modifier) ---
 *   nativeMemScanFirst(size, value) / nativeMemScanNext(mode, value)
 *                            exact-value scan + refine over EWRAM+IWRAM
 *                            through the core bus (see bottom of file)
 *   nativeMemScanCount() / nativeMemScanGet(i) / nativeMemRead(a, size)
 *   nativeFreezeAdd/Remove/Clear/List
 *                            freeze locks re-written after every frame
 *
 * ABI: this file MUST be compiled with the same feature defines the
 * libmgba build used (ENABLE_DIRECTORIES, ENABLE_VFS, ENABLE_VFS_FD,
 * M_CORE_GBA) or struct mCore's layout shifts under us — see
 * milestone2-notes.md chunk 2. CMakeLists.txt sets them.
 */
#include <jni.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <fcntl.h>

#include <mgba/core/cheats.h>
#include <mgba/core/config.h>
#include <mgba/core/core.h>
#include <mgba/core/serialize.h>
#include <mgba/core/version.h>
#include <mgba-util/audio-buffer.h>
#include <mgba-util/vfs.h>

#define VIDEO_WIDTH 240
#define VIDEO_HEIGHT 160
#define AUDIO_BUFFER_FRAMES 4096
/* enum GBACheatType's first value (mgba/internal/gba/cheats.h); defined
 * locally to avoid pulling internal headers into the bridge. */
#define BRIDGE_CHEAT_AUTODETECT 0
#define STATE_FLAGS (SAVESTATE_SAVEDATA | SAVESTATE_CHEATS | SAVESTATE_RTC | SAVESTATE_METADATA)

static struct mCore* g_core = NULL;
static mColor* g_video = NULL;
static struct mCheatSet* g_cheatSet = NULL;
static bool g_romLoaded = false;

/* ---- v2: memory search + freeze (cheat modifier) ----
 * Scan state lives in two parallel arrays (address, value at last scan),
 * sized for the worst case: an 8-bit scan matches at most one entry per
 * byte of EWRAM (256 KiB) + IWRAM (32 KiB) = 294912 entries. Freeze
 * entries are re-written through the bus after every runFrame. */
#define EWRAM_BASE 0x02000000u
#define EWRAM_SIZE 0x00040000u
#define IWRAM_BASE 0x03000000u
#define IWRAM_SIZE 0x00008000u
#define SCAN_MAX (EWRAM_SIZE + IWRAM_SIZE)
#define FREEZE_MAX 64

static uint32_t* g_scanAddrs = NULL;
static uint32_t* g_scanPrev = NULL;
static size_t g_scanCount = 0;
static int g_scanSize = 0; /* bytes per value in the active scan: 1, 2 or 4 */

struct FreezeEntry {
	uint32_t addr;
	uint32_t value;
	int size;
	bool active;
};
static struct FreezeEntry g_freezes[FREEZE_MAX];

static uint32_t bridgeSizeMask(int size) {
	return size == 1 ? 0xFFu : size == 2 ? 0xFFFFu : 0xFFFFFFFFu;
}

static uint32_t bridgeReadMem(uint32_t addr, int size) {
	switch (size) {
	case 1:
		return g_core->busRead8(g_core, addr);
	case 2:
		return g_core->busRead16(g_core, addr);
	default:
		return g_core->busRead32(g_core, addr);
	}
}

static void bridgeWriteMem(uint32_t addr, int size, uint32_t value) {
	switch (size) {
	case 1:
		g_core->busWrite8(g_core, addr, (uint8_t) value);
		break;
	case 2:
		g_core->busWrite16(g_core, addr, (uint16_t) value);
		break;
	default:
		g_core->busWrite32(g_core, addr, value);
		break;
	}
}

static void bridgeClearScanAndFreezes(void) {
	g_scanCount = 0;
	g_scanSize = 0;
	memset(g_freezes, 0, sizeof(g_freezes));
}

static void bridgeApplyFreezes(void) {
	int i;
	for (i = 0; i < FREEZE_MAX; ++i) {
		if (g_freezes[i].active) {
			bridgeWriteMem(g_freezes[i].addr, g_freezes[i].size, g_freezes[i].value);
		}
	}
}

JNIEXPORT jstring JNICALL
Java_com_igris_gbaemu_NativeCore_nativeVersion(JNIEnv* env, jobject thiz) {
	(void) thiz;
	char buf[128];
	snprintf(buf, sizeof(buf), "%s (%s)", projectVersion, gitCommitShort);
	return (*env)->NewStringUTF(env, buf);
}

JNIEXPORT jboolean JNICALL
Java_com_igris_gbaemu_NativeCore_nativeCreate(JNIEnv* env, jobject thiz) {
	(void) env;
	(void) thiz;
	if (g_core) {
		return JNI_TRUE;
	}
	struct mCore* core = mCoreCreate(mPLATFORM_GBA);
	if (!core) {
		return JNI_FALSE;
	}
	if (!core->init(core)) {
		core->deinit(core);
		return JNI_FALSE;
	}
	mCoreInitConfig(core, "igrisgba");
	mCoreLoadConfig(core);

	g_video = calloc((size_t) VIDEO_WIDTH * VIDEO_HEIGHT, sizeof(mColor));
	if (!g_video) {
		core->deinit(core);
		return JNI_FALSE;
	}
	core->setVideoBuffer(core, g_video, VIDEO_WIDTH);
	core->setAudioBufferSize(core, AUDIO_BUFFER_FRAMES);
	g_core = core;
	g_romLoaded = false;
	g_cheatSet = NULL;
	return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_igris_gbaemu_NativeCore_nativeDestroy(JNIEnv* env, jobject thiz) {
	(void) env;
	(void) thiz;
	if (g_core) {
		g_core->unloadROM(g_core);
		g_core->deinit(g_core);
		g_core = NULL;
	}
	free(g_video);
	g_video = NULL;
	g_cheatSet = NULL;
	g_romLoaded = false;
	bridgeClearScanAndFreezes();
}

JNIEXPORT jboolean JNICALL
Java_com_igris_gbaemu_NativeCore_nativeLoadRom(JNIEnv* env, jobject thiz, jstring path) {
	(void) thiz;
	if (!g_core) {
		return JNI_FALSE;
	}
	const char* cpath = (*env)->GetStringUTFChars(env, path, NULL);
	if (!cpath) {
		return JNI_FALSE;
	}
	bool ok = mCoreLoadFile(g_core, cpath);
	(*env)->ReleaseStringUTFChars(env, path, cpath);
	if (!ok) {
		g_romLoaded = false;
		return JNI_FALSE;
	}
	/* Battery save: opens/creates <rom dir>/<rom base>.sav through the
	 * core's directory set, which mCoreLoadFile derived from the path. */
	mCoreAutoloadSave(g_core);
	g_core->reset(g_core);
	g_cheatSet = NULL; /* cheat device state does not carry across loads */
	bridgeClearScanAndFreezes(); /* scan/freeze addresses are per-ROM */
	g_romLoaded = true;
	return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_igris_gbaemu_NativeCore_nativeReset(JNIEnv* env, jobject thiz) {
	(void) env;
	(void) thiz;
	if (g_core && g_romLoaded) {
		g_core->reset(g_core);
	}
}

JNIEXPORT void JNICALL
Java_com_igris_gbaemu_NativeCore_nativeRunFrame(JNIEnv* env, jobject thiz) {
	(void) env;
	(void) thiz;
	if (g_core && g_romLoaded) {
		g_core->runFrame(g_core);
		/* Freeze locks win the inter-frame gap: whatever the game wrote
		 * this frame is restored before the next frame executes. */
		bridgeApplyFreezes();
	}
}

JNIEXPORT jobject JNICALL
Java_com_igris_gbaemu_NativeCore_nativeGetVideoBuffer(JNIEnv* env, jobject thiz) {
	(void) thiz;
	if (!g_video) {
		return NULL;
	}
	return (*env)->NewDirectByteBuffer(env, g_video,
	                                   (jlong) VIDEO_WIDTH * VIDEO_HEIGHT * (jlong) sizeof(mColor));
}

JNIEXPORT void JNICALL
Java_com_igris_gbaemu_NativeCore_nativeSetKeys(JNIEnv* env, jobject thiz, jint mask) {
	(void) env;
	(void) thiz;
	if (g_core) {
		g_core->setKeys(g_core, (uint32_t) mask);
	}
}

JNIEXPORT jint JNICALL
Java_com_igris_gbaemu_NativeCore_nativeGetSampleRate(JNIEnv* env, jobject thiz) {
	(void) env;
	(void) thiz;
	if (!g_core) {
		return 32768;
	}
	return (jint) g_core->audioSampleRate(g_core);
}

JNIEXPORT jint JNICALL
Java_com_igris_gbaemu_NativeCore_nativeReadAudio(JNIEnv* env, jobject thiz, jobject buffer, jint maxFrames) {
	(void) thiz;
	if (!g_core || !buffer) {
		return 0;
	}
	void* addr = (*env)->GetDirectBufferAddress(env, buffer);
	jlong capacity = (*env)->GetDirectBufferCapacity(env, buffer);
	if (!addr || capacity < 4) {
		return 0;
	}
	struct mAudioBuffer* ab = g_core->getAudioBuffer(g_core);
	if (!ab) {
		return 0;
	}
	size_t avail = mAudioBufferAvailable(ab);
	size_t want = (size_t) maxFrames;
	if (want > avail) {
		want = avail;
	}
	/* Stereo int16: 4 bytes per frame. */
	size_t capFrames = (size_t) capacity / 4;
	if (want > capFrames) {
		want = capFrames;
	}
	if (!want) {
		return 0;
	}
	return (jint) mAudioBufferRead(ab, (int16_t*) addr, want);
}

JNIEXPORT jboolean JNICALL
Java_com_igris_gbaemu_NativeCore_nativeSaveState(JNIEnv* env, jobject thiz, jstring path) {
	(void) thiz;
	if (!g_core || !g_romLoaded) {
		return JNI_FALSE;
	}
	const char* cpath = (*env)->GetStringUTFChars(env, path, NULL);
	if (!cpath) {
		return JNI_FALSE;
	}
	struct VFile* vf = VFileOpen(cpath, O_CREAT | O_WRONLY | O_TRUNC);
	(*env)->ReleaseStringUTFChars(env, path, cpath);
	if (!vf) {
		return JNI_FALSE;
	}
	bool ok = mCoreSaveStateNamed(g_core, vf, STATE_FLAGS);
	vf->close(vf);
	return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_igris_gbaemu_NativeCore_nativeLoadState(JNIEnv* env, jobject thiz, jstring path) {
	(void) thiz;
	if (!g_core || !g_romLoaded) {
		return JNI_FALSE;
	}
	const char* cpath = (*env)->GetStringUTFChars(env, path, NULL);
	if (!cpath) {
		return JNI_FALSE;
	}
	struct VFile* vf = VFileOpen(cpath, O_RDONLY);
	(*env)->ReleaseStringUTFChars(env, path, cpath);
	if (!vf) {
		return JNI_FALSE;
	}
	bool ok = mCoreLoadStateNamed(g_core, vf, STATE_FLAGS);
	vf->close(vf);
	return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_igris_gbaemu_NativeCore_nativeAddCheat(JNIEnv* env, jobject thiz, jstring code) {
	(void) thiz;
	if (!g_core) {
		return JNI_FALSE;
	}
	struct mCheatDevice* device = g_core->cheatDevice(g_core);
	if (!device) {
		return JNI_FALSE;
	}
	if (!g_cheatSet) {
		g_cheatSet = device->createSet(device, "Igris");
		if (!g_cheatSet) {
			return JNI_FALSE;
		}
		mCheatAddSet(device, g_cheatSet);
	}
	const char* cline = (*env)->GetStringUTFChars(env, code, NULL);
	if (!cline) {
		return JNI_FALSE;
	}
	bool ok = mCheatAddLine(g_cheatSet, cline, BRIDGE_CHEAT_AUTODETECT);
	(*env)->ReleaseStringUTFChars(env, code, cline);
	g_cheatSet->enabled = true;
	return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_igris_gbaemu_NativeCore_nativeClearCheats(JNIEnv* env, jobject thiz) {
	(void) env;
	(void) thiz;
	if (!g_core) {
		return;
	}
	struct mCheatDevice* device = g_core->cheatDevice(g_core);
	if (device) {
		mCheatDeviceClear(device);
	}
	g_cheatSet = NULL;
}

JNIEXPORT jstring JNICALL
Java_com_igris_gbaemu_NativeCore_nativeGameTitle(JNIEnv* env, jobject thiz) {
	(void) thiz;
	if (!g_core || !g_romLoaded) {
		return (*env)->NewStringUTF(env, "");
	}
	struct mGameInfo info = {0};
	g_core->getGameInfo(g_core, &info);
	return (*env)->NewStringUTF(env, info.title);
}

JNIEXPORT jint JNICALL
Java_com_igris_gbaemu_NativeCore_nativeFrameCounter(JNIEnv* env, jobject thiz) {
	(void) env;
	(void) thiz;
	if (!g_core) {
		return 0;
	}
	return (jint) g_core->frameCounter(g_core);
}

JNIEXPORT jboolean JNICALL
Java_com_igris_gbaemu_NativeCore_nativeIsRomLoaded(JNIEnv* env, jobject thiz) {
	(void) env;
	(void) thiz;
	return (g_core && g_romLoaded) ? JNI_TRUE : JNI_FALSE;
}

/* ================= v2: memory search + freeze =================
 * All of these run on the shell's emulation thread (posted through the
 * command queue), so they never race runFrame. Values are unsigned and
 * masked to the scan width. Scan modes for nativeMemScanNext:
 *   0 = equal to value, 1 = changed since last scan, 2 = unchanged,
 *   3 = increased, 4 = decreased. */

JNIEXPORT jint JNICALL
Java_com_igris_gbaemu_NativeCore_nativeMemScanFirst(JNIEnv* env, jobject thiz, jint sizeBytes, jlong value) {
	(void) env;
	(void) thiz;
	if (!g_core || !g_romLoaded) {
		return -1;
	}
	if (sizeBytes != 1 && sizeBytes != 2 && sizeBytes != 4) {
		return -1;
	}
	if (!g_scanAddrs) {
		g_scanAddrs = malloc(SCAN_MAX * sizeof(uint32_t));
		g_scanPrev = malloc(SCAN_MAX * sizeof(uint32_t));
		if (!g_scanAddrs || !g_scanPrev) {
			free(g_scanAddrs);
			free(g_scanPrev);
			g_scanAddrs = g_scanPrev = NULL;
			return -1;
		}
	}
	uint32_t mask = bridgeSizeMask(sizeBytes);
	uint32_t target = (uint32_t) value & mask;
	size_t count = 0;
	static const struct { uint32_t base; uint32_t size; } regions[2] = {
		{ EWRAM_BASE, EWRAM_SIZE },
		{ IWRAM_BASE, IWRAM_SIZE },
	};
	int r;
	for (r = 0; r < 2; ++r) {
		uint32_t off;
		for (off = 0; off + (uint32_t) sizeBytes <= regions[r].size; off += (uint32_t) sizeBytes) {
			uint32_t addr = regions[r].base + off;
			uint32_t v = bridgeReadMem(addr, sizeBytes) & mask;
			if (v == target) {
				g_scanAddrs[count] = addr;
				g_scanPrev[count] = v;
				++count;
			}
		}
	}
	g_scanCount = count;
	g_scanSize = sizeBytes;
	return (jint) count;
}

JNIEXPORT jint JNICALL
Java_com_igris_gbaemu_NativeCore_nativeMemScanNext(JNIEnv* env, jobject thiz, jint mode, jlong value) {
	(void) env;
	(void) thiz;
	if (!g_core || !g_romLoaded || !g_scanSize || !g_scanAddrs) {
		return -1;
	}
	uint32_t mask = bridgeSizeMask(g_scanSize);
	uint32_t target = (uint32_t) value & mask;
	size_t out = 0;
	size_t i;
	for (i = 0; i < g_scanCount; ++i) {
		uint32_t addr = g_scanAddrs[i];
		uint32_t prev = g_scanPrev[i];
		uint32_t cur = bridgeReadMem(addr, g_scanSize) & mask;
		bool keep;
		switch (mode) {
		case 0:
			keep = (cur == target);
			break;
		case 1:
			keep = (cur != prev);
			break;
		case 2:
			keep = (cur == prev);
			break;
		case 3:
			keep = (cur > prev);
			break;
		case 4:
			keep = (cur < prev);
			break;
		default:
			return -1;
		}
		if (keep) {
			g_scanAddrs[out] = addr;
			g_scanPrev[out] = cur;
			++out;
		}
	}
	g_scanCount = out;
	return (jint) out;
}

JNIEXPORT jint JNICALL
Java_com_igris_gbaemu_NativeCore_nativeMemScanCount(JNIEnv* env, jobject thiz) {
	(void) env;
	(void) thiz;
	return (jint) g_scanCount;
}

/* Returns (address << 32) | current value, or -1 when out of range. */
JNIEXPORT jlong JNICALL
Java_com_igris_gbaemu_NativeCore_nativeMemScanGet(JNIEnv* env, jobject thiz, jint index) {
	(void) env;
	(void) thiz;
	if (!g_core || !g_romLoaded || !g_scanSize || index < 0 || (size_t) index >= g_scanCount) {
		return -1;
	}
	uint32_t addr = g_scanAddrs[index];
	uint32_t cur = bridgeReadMem(addr, g_scanSize) & bridgeSizeMask(g_scanSize);
	return (jlong) (((uint64_t) addr << 32) | cur);
}

JNIEXPORT jlong JNICALL
Java_com_igris_gbaemu_NativeCore_nativeMemRead(JNIEnv* env, jobject thiz, jint address, jint sizeBytes) {
	(void) env;
	(void) thiz;
	if (!g_core || !g_romLoaded) {
		return -1;
	}
	if (sizeBytes != 1 && sizeBytes != 2 && sizeBytes != 4) {
		return -1;
	}
	return (jlong) (bridgeReadMem((uint32_t) address, sizeBytes) & bridgeSizeMask(sizeBytes));
}

JNIEXPORT jboolean JNICALL
Java_com_igris_gbaemu_NativeCore_nativeFreezeAdd(JNIEnv* env, jobject thiz, jint address, jint sizeBytes, jlong value) {
	(void) env;
	(void) thiz;
	if (!g_core || !g_romLoaded) {
		return JNI_FALSE;
	}
	if (sizeBytes != 1 && sizeBytes != 2 && sizeBytes != 4) {
		return JNI_FALSE;
	}
	uint32_t addr = (uint32_t) address;
	int i;
	/* Re-adding the same address updates it in place. */
	for (i = 0; i < FREEZE_MAX; ++i) {
		if (g_freezes[i].active && g_freezes[i].addr == addr) {
			g_freezes[i].size = sizeBytes;
			g_freezes[i].value = (uint32_t) value & bridgeSizeMask(sizeBytes);
			bridgeWriteMem(addr, sizeBytes, g_freezes[i].value);
			return JNI_TRUE;
		}
	}
	for (i = 0; i < FREEZE_MAX; ++i) {
		if (!g_freezes[i].active) {
			g_freezes[i].addr = addr;
			g_freezes[i].size = sizeBytes;
			g_freezes[i].value = (uint32_t) value & bridgeSizeMask(sizeBytes);
			g_freezes[i].active = true;
			bridgeWriteMem(addr, sizeBytes, g_freezes[i].value);
			return JNI_TRUE;
		}
	}
	return JNI_FALSE; /* freeze list full */
}

JNIEXPORT jboolean JNICALL
Java_com_igris_gbaemu_NativeCore_nativeFreezeRemove(JNIEnv* env, jobject thiz, jint address) {
	(void) env;
	(void) thiz;
	uint32_t addr = (uint32_t) address;
	int i;
	for (i = 0; i < FREEZE_MAX; ++i) {
		if (g_freezes[i].active && g_freezes[i].addr == addr) {
			g_freezes[i].active = false;
			return JNI_TRUE;
		}
	}
	return JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_igris_gbaemu_NativeCore_nativeFreezeClear(JNIEnv* env, jobject thiz) {
	(void) env;
	(void) thiz;
	memset(g_freezes, 0, sizeof(g_freezes));
}

/* "HEXADDR,size,value;HEXADDR,size,value;..." ("" when no locks). */
JNIEXPORT jstring JNICALL
Java_com_igris_gbaemu_NativeCore_nativeFreezeList(JNIEnv* env, jobject thiz) {
	(void) thiz;
	static char buf[FREEZE_MAX * 28];
	buf[0] = '\0';
	size_t used = 0;
	int i;
	for (i = 0; i < FREEZE_MAX; ++i) {
		if (!g_freezes[i].active) {
			continue;
		}
		int n = snprintf(buf + used, sizeof(buf) - used, "%s%08X,%d,%u",
		                 used ? ";" : "", g_freezes[i].addr, g_freezes[i].size,
		                 g_freezes[i].value);
		if (n < 0 || (size_t) n >= sizeof(buf) - used) {
			break;
		}
		used += (size_t) n;
	}
	return (*env)->NewStringUTF(env, buf);
}
