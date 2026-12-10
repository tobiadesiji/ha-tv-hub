cmake_minimum_required(VERSION 3.22.1)
project(tvhub_native CXX)

set(MF tensorflow/lite/experimental/microfrontend/lib)
add_library(microfrontend SHARED
    microfrontend_jni.cpp
    ${MF}/fft.cc ${MF}/fft_util.cc ${MF}/filterbank.cc ${MF}/filterbank_util.cc
    ${MF}/frontend.cc ${MF}/frontend_util.cc ${MF}/kiss_fft_int16.cc ${MF}/log_lut.cc
    ${MF}/log_scale.cc ${MF}/log_scale_util.cc ${MF}/noise_reduction.cc ${MF}/noise_reduction_util.cc
    ${MF}/pcan_gain_control.cc ${MF}/pcan_gain_control_util.cc ${MF}/window.cc ${MF}/window_util.cc)
target_include_directories(microfrontend PRIVATE ${CMAKE_CURRENT_SOURCE_DIR} ${CMAKE_CURRENT_SOURCE_DIR}/kissfft)
target_compile_definitions(microfrontend PRIVATE FIXED_POINT=16)
target_compile_options(microfrontend PRIVATE -O2 -fvisibility=hidden)
target_link_libraries(microfrontend log)

# Android 15+ devices may use 16 KB memory pages (required for TV apps on Google Play from August 2026).
target_link_options(microfrontend PRIVATE "-Wl,-z,max-page-size=16384")
