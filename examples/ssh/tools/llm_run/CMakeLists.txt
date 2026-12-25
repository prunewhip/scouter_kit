# tools/llm_run: the app's language models on a PC (main.cpp). LLAMA_DIR: the llama.cpp folder fetch_llama.sh unpacked.
cmake_minimum_required(VERSION 3.22)
project(llm_run C CXX)
set(CMAKE_CXX_STANDARD 17)
set(LLAMA_DIR "" CACHE PATH "fetch_llama.sh's OUT/llama.cpp")
foreach(o LLAMA_BUILD_COMMON LLAMA_BUILD_TESTS LLAMA_BUILD_TOOLS LLAMA_BUILD_EXAMPLES LLAMA_BUILD_SERVER LLAMA_BUILD_APP
          LLAMA_OPENSSL LLAMA_SUBPROCESS LLAMA_BUILD_MTMD GGML_BACKEND_DL BUILD_SHARED_LIBS LLAMA_ALL_WARNINGS)
  set(${o} OFF CACHE BOOL "" FORCE)
endforeach()
add_subdirectory(${LLAMA_DIR} llama EXCLUDE_FROM_ALL)
add_executable(llm_run main.cpp)
target_link_libraries(llm_run PRIVATE llama ggml)
