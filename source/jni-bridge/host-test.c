/* Host smoke test for the v2 bridge memory search + freeze.
 *
 * Links the real bridge.c against the host (x86_64) libmgba build from
 * milestone 2, with a minimal fake JNIEnv (only the three functions the
 * exercised code paths call). Loads the milestone-2 hand-built test ROM,
 * then checks: scan-first finds the sea of zero bytes, scan-next filters
 * behave, a freeze lock survives frames, and the freeze list renders.
 */
#include <jni.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

/* Bridge entry points exercised here (C names are the JNI exports). */
extern jboolean Java_com_igris_gbaemu_NativeCore_nativeCreate(JNIEnv*, jobject);
extern jboolean Java_com_igris_gbaemu_NativeCore_nativeLoadRom(JNIEnv*, jobject, jstring);
extern void Java_com_igris_gbaemu_NativeCore_nativeRunFrame(JNIEnv*, jobject);
extern jint Java_com_igris_gbaemu_NativeCore_nativeMemScanFirst(JNIEnv*, jobject, jint, jlong);
extern jint Java_com_igris_gbaemu_NativeCore_nativeMemScanNext(JNIEnv*, jobject, jint, jlong);
extern jint Java_com_igris_gbaemu_NativeCore_nativeMemScanCount(JNIEnv*, jobject);
extern jlong Java_com_igris_gbaemu_NativeCore_nativeMemScanGet(JNIEnv*, jobject, jint);
extern jlong Java_com_igris_gbaemu_NativeCore_nativeMemRead(JNIEnv*, jobject, jint, jint);
extern jboolean Java_com_igris_gbaemu_NativeCore_nativeFreezeAdd(JNIEnv*, jobject, jint, jint, jlong);
extern jboolean Java_com_igris_gbaemu_NativeCore_nativeFreezeRemove(JNIEnv*, jobject, jint);
extern jstring Java_com_igris_gbaemu_NativeCore_nativeFreezeList(JNIEnv*, jobject);
extern void Java_com_igris_gbaemu_NativeCore_nativeDestroy(JNIEnv*, jobject);

/* --- fake JNIEnv: only what the called paths touch --- */
static const char* stubGetStringUTFChars(JNIEnv* env, jstring str, jboolean* copy) {
	(void) env;
	(void) copy;
	return (const char*) str; /* our "jstring" is just a char* */
}
static void stubReleaseStringUTFChars(JNIEnv* env, jstring str, const char* chars) {
	(void) env;
	(void) str;
	(void) chars;
}
static jstring stubNewStringUTF(JNIEnv* env, const char* str) {
	(void) env;
	return (jstring) strdup(str); /* test reads it back as char* */
}

static int failures = 0;
#define CHECK(cond, msg) do { \
	if (cond) { printf("PASS: %s\n", msg); } \
	else { printf("FAIL: %s\n", msg); ++failures; } \
} while (0)

int main(int argc, char** argv) {
	if (argc < 2) {
		fprintf(stderr, "usage: host-test <test.gba>\n");
		return 2;
	}
	struct JNINativeInterface_ tbl;
	memset(&tbl, 0, sizeof(tbl));
	tbl.GetStringUTFChars = stubGetStringUTFChars;
	tbl.ReleaseStringUTFChars = stubReleaseStringUTFChars;
	tbl.NewStringUTF = stubNewStringUTF;
	/* In C, JNIEnv is the table pointer; the bridge takes JNIEnv*. */
	static JNIEnv envStorage;
	envStorage = (JNIEnv) &tbl;
	JNIEnv* env = &envStorage;

	CHECK(Java_com_igris_gbaemu_NativeCore_nativeCreate(env, NULL) == JNI_TRUE, "nativeCreate");
	CHECK(Java_com_igris_gbaemu_NativeCore_nativeLoadRom(env, NULL, (jstring) argv[1]) == JNI_TRUE, "nativeLoadRom(test.gba)");
	int i;
	for (i = 0; i < 10; ++i) {
		Java_com_igris_gbaemu_NativeCore_nativeRunFrame(env, NULL);
	}

	/* 8-bit scan for 0: EWRAM+IWRAM start zeroed and the test ROM never
	 * writes work RAM, so nearly all 294912 bytes should match. */
	jint zeros = Java_com_igris_gbaemu_NativeCore_nativeMemScanFirst(env, NULL, 1, 0);
	printf("scan-first 8-bit ==0 -> %d matches\n", zeros);
	CHECK(zeros > 250000, "scan-first finds the zero-filled RAM");
	CHECK(Java_com_igris_gbaemu_NativeCore_nativeMemScanCount(env, NULL) == zeros, "scan count consistent");
	jlong first = Java_com_igris_gbaemu_NativeCore_nativeMemScanGet(env, NULL, 0);
	CHECK((uint32_t) (first >> 32) == 0x02000000u && (uint32_t) first == 0, "scan get[0] = EWRAM base, value 0");

	/* Unchanged filter keeps everything (nothing writes RAM); changed
	 * filter then empties the list. */
	jint unchanged = Java_com_igris_gbaemu_NativeCore_nativeMemScanNext(env, NULL, 2, 0);
	CHECK(unchanged == zeros, "scan-next unchanged keeps all");
	jint changed = Java_com_igris_gbaemu_NativeCore_nativeMemScanNext(env, NULL, 1, 0);
	CHECK(changed == 0, "scan-next changed empties the list");

	/* Freeze: lock EWRAM[0] (16-bit) at 99; it must read back 99 after
	 * more frames run (bridge re-writes locks after every frame). */
	CHECK(Java_com_igris_gbaemu_NativeCore_nativeFreezeAdd(env, NULL, 0x02000000, 2, 99) == JNI_TRUE, "freeze add");
	for (i = 0; i < 5; ++i) {
		Java_com_igris_gbaemu_NativeCore_nativeRunFrame(env, NULL);
	}
	jlong locked = Java_com_igris_gbaemu_NativeCore_nativeMemRead(env, NULL, 0x02000000, 2);
	printf("locked read-back -> %lld\n", (long long) locked);
	CHECK(locked == 99, "frozen value holds across frames");

	char* list = (char*) Java_com_igris_gbaemu_NativeCore_nativeFreezeList(env, NULL);
	printf("freeze list -> \"%s\"\n", list);
	CHECK(list && strstr(list, "02000000,2,99") != NULL, "freeze list renders the lock");
	free(list);

	CHECK(Java_com_igris_gbaemu_NativeCore_nativeFreezeRemove(env, NULL, 0x02000000) == JNI_TRUE, "freeze remove");

	/* A fresh first scan after the freeze experiments still works. */
	jint again = Java_com_igris_gbaemu_NativeCore_nativeMemScanFirst(env, NULL, 2, 0);
	printf("scan-first 16-bit ==0 -> %d matches\n", again);
	CHECK(again > 100000, "second scan-first (16-bit) works");

	Java_com_igris_gbaemu_NativeCore_nativeDestroy(env, NULL);
	printf(failures ? "RESULT: %d FAILURE(S)\n" : "RESULT: ALL PASS\n", failures);
	return failures ? 1 : 0;
}
