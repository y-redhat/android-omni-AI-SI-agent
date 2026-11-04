cmake_minimum_required(VERSION 3.22.1)
project("agent-native")

if(NOT EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp/CMakeLists.txt")
    message(FATAL_ERROR "llama.cpp が見つかりません: git submodule update --init")
endif()

add_subdirectory(llama.cpp)

add_library(agent-native SHARED native-lib.cpp)
add_library(send_icon_detector SHARED send_icon_detector.cpp)

find_library(log-lib log)
find_library(jnigraphics-lib jnigraphics)
target_link_libraries(agent-native llama android ${log-lib})
target_link_libraries(send_icon_detector android ${log-lib} ${jnigraphics-lib})
