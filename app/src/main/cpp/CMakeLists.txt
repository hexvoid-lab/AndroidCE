cmake_minimum_required(VERSION 3.22.1)
project("ce_core")

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# ---- Capstone 5.0.3 (только ARM64 + ARM/Thumb), собираем статически ----
set(CAPSTONE_DIR ${CMAKE_CURRENT_SOURCE_DIR}/capstone)
add_library(capstone_arm STATIC
    ${CAPSTONE_DIR}/cs.c
    ${CAPSTONE_DIR}/MCInst.c
    ${CAPSTONE_DIR}/MCInstrDesc.c
    ${CAPSTONE_DIR}/MCRegisterInfo.c
    ${CAPSTONE_DIR}/SStream.c
    ${CAPSTONE_DIR}/utils.c
    ${CAPSTONE_DIR}/Mapping.c
    ${CAPSTONE_DIR}/arch/AArch64/AArch64BaseInfo.c
    ${CAPSTONE_DIR}/arch/AArch64/AArch64Disassembler.c
    ${CAPSTONE_DIR}/arch/AArch64/AArch64InstPrinter.c
    ${CAPSTONE_DIR}/arch/AArch64/AArch64Mapping.c
    ${CAPSTONE_DIR}/arch/AArch64/AArch64Module.c
    ${CAPSTONE_DIR}/arch/ARM/ARMDisassembler.c
    ${CAPSTONE_DIR}/arch/ARM/ARMInstPrinter.c
    ${CAPSTONE_DIR}/arch/ARM/ARMMapping.c
    ${CAPSTONE_DIR}/arch/ARM/ARMModule.c
)
target_compile_definitions(capstone_arm PRIVATE
    CAPSTONE_HAS_ARM CAPSTONE_HAS_ARM64 CAPSTONE_USE_SYS_DYN_MEM)
target_include_directories(capstone_arm PUBLIC ${CAPSTONE_DIR}/include PRIVATE ${CAPSTONE_DIR})
set_target_properties(capstone_arm PROPERTIES POSITION_INDEPENDENT_CODE ON C_STANDARD 99)
target_compile_options(capstone_arm PRIVATE -w -O2)

add_library(ce_core SHARED
    MemoryIO.cpp
    Scanner.cpp
    PointerScan.cpp
    Disasm.cpp
    Commands.cpp
    jni_bridge.cpp
)

target_compile_options(ce_core PRIVATE -Wall -Wextra -fvisibility=hidden -O2)

# Android 15 устройства могут быть с 16 KB страницами
target_link_options(ce_core PRIVATE -Wl,-z,max-page-size=16384)

# log-lib больше не нужен, но оставим линковку на случай отладочных логов
find_library(log-lib log)
target_link_libraries(ce_core capstone_arm ${log-lib})
