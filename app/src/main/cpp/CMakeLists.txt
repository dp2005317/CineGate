cmake_minimum_required(VERSION 3.22.1)
project("cinemaraw" LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(
    cinemaraw
    SHARED
    raw_writer.cpp
)

find_library(log-lib log)

target_compile_options(
    cinemaraw
    PRIVATE
    -O3
    -Wall
    -Wextra
)

target_link_libraries(
    cinemaraw
    ${log-lib}
)
