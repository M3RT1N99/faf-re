# faf-re-lua.nx2: the FAF UI Lua that faf-re ships until FAF releases it (data/fa-lua; the engine
# side is src/moho/misc/FafLuaOverrides.h), packed into ${CMAKE_BINARY_DIR}/fa-lua for the app's
# assets (android/app/build.gradle.kts, stageFafAssets). The app puts it beside the program the
# command line names, where the engine mounts it (GameFiles.engineLuaArchive).
#
# Upstream's build packs it with faf_pack_zip, built for the target (cmake/FafLuaArchive.cmake),
# which a cross build cannot run: here the packer is built for the build host from the same source
# (host/CMakeLists.txt), as DXC's table generators are (FafAndroidDxc.cmake), and given the same
# entries: manifest.txt, then the files under files/, sorted.

include(ExternalProject)

set(_faf_host_root "${CMAKE_BINARY_DIR}/host-tools")
set(_faf_pack_zip "${_faf_host_root}/build/bin/faf_pack_zip${CMAKE_HOST_EXECUTABLE_SUFFIX}")
if(CMAKE_HOST_WIN32)
  set(_faf_host_generator "") # CMake's default, Visual Studio's, which finds its compiler without a developer prompt
else()
  set(_faf_host_generator -G "${CMAKE_GENERATOR}" -DCMAKE_MAKE_PROGRAM=${CMAKE_MAKE_PROGRAM})
endif()
ExternalProject_Add(faf_host_tools
  SOURCE_DIR "${FAF_ANDROID_DIR}/cmake/host"
  BINARY_DIR "${_faf_host_root}/build"
  STAMP_DIR "${_faf_host_root}/stamp"
  TMP_DIR "${_faf_host_root}/tmp"
  DOWNLOAD_COMMAND ""
  UPDATE_COMMAND ""
  # A plain configure for the host, as FafAndroidDxc.cmake's: none of this build's settings.
  CONFIGURE_COMMAND "${CMAKE_COMMAND}" -E env --unset=CMAKE_GENERATOR --unset=CMAKE_GENERATOR_PLATFORM
                    "${CMAKE_COMMAND}" ${_faf_host_generator} -S <SOURCE_DIR> -B <BINARY_DIR>
                    -DCMAKE_BUILD_TYPE=Release -DFAF_REPO=${FAF_REPO}
  BUILD_COMMAND "${CMAKE_COMMAND}" --build <BINARY_DIR> --config Release
  INSTALL_COMMAND ""
  BUILD_BYPRODUCTS "${_faf_pack_zip}")
# The source is the engine's, outside the project: a change to it builds the packer again.
ExternalProject_Add_StepDependencies(faf_host_tools build "${FAF_REPO}/tools/fa-lua/pack_zip.cpp")

set(_faf_fa_lua_dir "${FAF_REPO}/data/fa-lua")
set(FAF_ANDROID_LUA_ARCHIVE "${CMAKE_BINARY_DIR}/fa-lua/faf-re-lua.nx2")
file(GLOB_RECURSE _faf_fa_lua_files CONFIGURE_DEPENDS "${_faf_fa_lua_dir}/files/*")
list(SORT _faf_fa_lua_files)
set(_faf_fa_lua_entries "manifest.txt")
foreach(_file IN LISTS _faf_fa_lua_files)
  file(RELATIVE_PATH _entry "${_faf_fa_lua_dir}" "${_file}")
  list(APPEND _faf_fa_lua_entries "${_entry}")
endforeach()
add_custom_command(
  OUTPUT "${FAF_ANDROID_LUA_ARCHIVE}"
  COMMAND "${CMAKE_COMMAND}" -E make_directory "${CMAKE_BINARY_DIR}/fa-lua"
  COMMAND "${_faf_pack_zip}" "${FAF_ANDROID_LUA_ARCHIVE}" "${_faf_fa_lua_dir}" ${_faf_fa_lua_entries}
  DEPENDS faf_host_tools "${_faf_pack_zip}" "${_faf_fa_lua_dir}/manifest.txt" ${_faf_fa_lua_files}
  COMMENT "Packing faf-re-lua.nx2"
  VERBATIM)
add_custom_target(faf_fa_lua_archive ALL DEPENDS "${FAF_ANDROID_LUA_ARCHIVE}")
