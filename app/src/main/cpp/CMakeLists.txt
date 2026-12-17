cmake_minimum_required(VERSION 3.18)
project(scrubengine LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

add_library(scrubengine SHARED
    native_scrub_scheduler.cpp
    native_scrub_decoder.cpp
)

target_compile_options(scrubengine PRIVATE -Wall -Wextra)

find_library(android-lib android)
find_library(log-lib log)
find_library(mediandk-lib mediandk)

target_link_libraries(scrubengine ${android-lib} ${log-lib} ${mediandk-lib})
