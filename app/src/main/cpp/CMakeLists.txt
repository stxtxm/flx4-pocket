cmake_minimum_required(VERSION 3.18.1)
project(flx4audio LANGUAGES CXX)

add_library(flx4audio SHARED aaudio_output.cpp)
set_target_properties(flx4audio PROPERTIES CXX_STANDARD 17 CXX_STANDARD_REQUIRED ON)

find_library(log-lib log)
target_link_libraries(flx4audio ${log-lib} dl)
