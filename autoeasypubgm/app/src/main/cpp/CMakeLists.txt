cmake_minimum_required(VERSION 3.22.1)
project(ae_native LANGUAGES C)

add_library(ae_native SHARED ae_native.c)
target_compile_options(ae_native PRIVATE -O2 -Wall -Wextra -Werror)
target_link_options(ae_native PRIVATE "-Wl,-z,max-page-size=16384")
