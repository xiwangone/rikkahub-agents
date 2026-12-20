cmake_minimum_required(VERSION 3.22.1)
project(llamajni CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

option(LLAMAJNI_ENABLE_OPENCL "Build the OpenCL backend for Adreno GPUs" OFF)

set(LLAMA_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/../../../native/llama.cpp)

# Everything we do not need. Each of these adds build time or binary size.
set(LLAMA_BUILD_TESTS    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS    OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL           OFF CACHE BOOL "" FORCE)
# common carries chat templates, grammar-constrained tool calling and parsing.
set(LLAMA_BUILD_COMMON   ON  CACHE BOOL "" FORCE)

set(GGML_OPENMP    OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)

if(LLAMAJNI_ENABLE_OPENCL)
    # Backends as dynamic modules: the OpenCL backend then loads via dlopen at
    # runtime, so a device with no vendor libOpenCL.so skips the GPU backend
    # instead of failing to load the whole JNI library. The app passes its native
    # library directory to ggml_backend_load_all_from_path (see llama_jni.cpp).
    # Kept on for every ABI so backend loading behaves identically; the OpenCL
    # backend itself is arm64-only - x86_64 has no Adreno GPU and must not carry
    # the embedded Adreno kernels.
    set(GGML_BACKEND_DL ON CACHE BOOL "" FORCE)
endif()
if(LLAMAJNI_ENABLE_OPENCL AND ANDROID_ABI STREQUAL "arm64-v8a")
    set(GGML_OPENCL ON CACHE BOOL "" FORCE)
    set(GGML_OPENCL_EMBED_KERNELS ON CACHE BOOL "" FORCE)
    set(GGML_OPENCL_USE_ADRENO_KERNELS ON CACHE BOOL "" FORCE)
    # The NDK ships no OpenCL headers or import library. Headers are vendored
    # (Khronos OpenCL-Headers, Apache-2.0, see opencl-headers/LICENSE) and the
    # import library is a local stub whose SONAME matches the vendor library.
    add_library(opencl_stub SHARED opencl_stub.cpp)
    target_include_directories(opencl_stub PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/opencl-headers)
    set_target_properties(opencl_stub PROPERTIES
        OUTPUT_NAME OpenCL
        LIBRARY_OUTPUT_DIRECTORY ${CMAKE_BINARY_DIR}/opencl-stub
    )
    target_link_options(opencl_stub PRIVATE -Wl,-soname,libOpenCL.so)
    set(OpenCL_INCLUDE_DIR ${CMAKE_CURRENT_SOURCE_DIR}/opencl-headers CACHE PATH "" FORCE)
    set(OpenCL_LIBRARY ${CMAKE_BINARY_DIR}/opencl-stub/libOpenCL.so CACHE FILEPATH "" FORCE)
endif()

add_subdirectory(${LLAMA_ROOT} ${CMAKE_CURRENT_BINARY_DIR}/llama.cpp)

if(LLAMAJNI_ENABLE_OPENCL AND ANDROID_ABI STREQUAL "arm64-v8a" AND TARGET ggml-opencl)
    # The backend links the stub by file path, which creates no build-order edge.
    add_dependencies(ggml-opencl opencl_stub)
endif()

add_library(llamajni SHARED llama_jni.cpp)

target_include_directories(llamajni PRIVATE
    ${LLAMA_ROOT}/include
    ${LLAMA_ROOT}/ggml/include
    ${LLAMA_ROOT}/common
)

find_library(ANDROID_LOG_LIB log)

target_link_options(llamajni PRIVATE
    -Wl,--gc-sections
    -Wl,--icf=safe
    -Wl,--exclude-libs,ALL
)

target_link_libraries(llamajni PRIVATE llama llama-common ${ANDROID_LOG_LIB})
