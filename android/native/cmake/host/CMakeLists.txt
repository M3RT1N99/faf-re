# The build host's tools that the Android build runs (../FafAndroidLuaArchive.cmake), from the engine's
# own sources, built with the host's default compiler as DXC's table generators are (../FafAndroidDxc.cmake).

cmake_minimum_required(VERSION 3.25)
project(faf_android_host_tools LANGUAGES CXX)

if(NOT FAF_REPO)
  message(FATAL_ERROR "FAF_REPO: the repository's root, which ../FafAndroidLuaArchive.cmake passes")
endif()

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# faf-re-lua.nx2's packer (cmake/FafLuaArchive.cmake).
add_executable(faf_pack_zip "${FAF_REPO}/tools/fa-lua/pack_zip.cpp")
# One path for every generator: Visual Studio's would add its configuration's folder.
set_target_properties(faf_pack_zip PROPERTIES
  RUNTIME_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/bin"
  RUNTIME_OUTPUT_DIRECTORY_RELEASE "${CMAKE_BINARY_DIR}/bin")
