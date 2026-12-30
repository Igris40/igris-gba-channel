cmake_minimum_required(VERSION 3.22.1)
project(gbabridge C)

# Paths supplied on the configure command line:
#   MGBA_SRC   - mGBA source tree (public headers in include/)
#   MGBA_BUILD - libmgba build tree (generated headers in include/, libmgba.a)
#   MGBA_LIB   - full path to the built libmgba.a
if(NOT DEFINED MGBA_SRC OR NOT DEFINED MGBA_BUILD OR NOT DEFINED MGBA_LIB)
	message(FATAL_ERROR "Pass -DMGBA_SRC=... -DMGBA_BUILD=... -DMGBA_LIB=...")
endif()

add_library(gbabridge SHARED bridge.c)
target_include_directories(gbabridge PRIVATE
	${MGBA_BUILD}/include
	${MGBA_SRC}/include)
# CRITICAL (milestone 2 chunk 2 pitfall): struct mCore's layout depends on
# these defines; libmgba was compiled with them, so every consumer must be
# too, or function pointers after the `dirs` field land at wrong offsets.
target_compile_definitions(gbabridge PRIVATE
	ENABLE_DIRECTORIES ENABLE_VFS ENABLE_VFS_FD M_CORE_GBA)
target_link_libraries(gbabridge ${MGBA_LIB} z log m)
