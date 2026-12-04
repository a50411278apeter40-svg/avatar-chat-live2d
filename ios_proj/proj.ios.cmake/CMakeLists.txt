cmake_minimum_required(VERSION 3.16)

# Set app name.
set(APP_NAME Demo)
# Set directory paths.
set(SDK_ROOT_PATH ${CMAKE_CURRENT_SOURCE_DIR}/../../../..)
set(CORE_PATH ${SDK_ROOT_PATH}/Core)
set(FRAMEWORK_PATH ${SDK_ROOT_PATH}/Framework)
set(THIRD_PARTY_PATH ${SDK_ROOT_PATH}/Samples/Metal/thirdParty)
set(STB_PATH ${THIRD_PARTY_PATH}/stb)
set(RES_PATH ${SDK_ROOT_PATH}/Samples/Resources)
set(SAMPLE_SHADER_PATH ${SDK_ROOT_PATH}/Samples/Metal/Shaders)
set(FRAMEWORK_SHADER_PATH ${FRAMEWORK_PATH}/src/Rendering/Metal/Shaders)

# Set project.
project(${APP_NAME})

# Define output directory.
set(CMAKE_RUNTIME_OUTPUT_DIRECTORY ${CMAKE_CURRENT_BINARY_DIR}/bin/${APP_NAME})
# Set configuration (Release and Debug only).
set(CMAKE_CONFIGURATION_TYPES Debug Release
  CACHE STRING "Configurations" FORCE
)
# Suppress generation of ZERO_CHECK project.
set(CMAKE_SUPPRESS_REGENERATION ON)

# Specify version of compiler.
set(CMAKE_CXX_STANDARD 14)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

set(CMAKE_XCODE_ATTRIBUTE_ENABLE_BITCODE "NO")

# Detect platform.
if(PLATFORM STREQUAL "OS64")
  if(CSM_MAC_CATALYST)
    set(PLATFORM_NAME maccatalyst)
  else()
    set(PLATFORM_NAME iphoneos)
  endif()
elseif(PLATFORM STREQUAL "SIMULATORARM64")
    set(PLATFORM_NAME iphonesimulator-arm64)
elseif(PLATFORM STREQUAL "SIMULATOR64")
    set(PLATFORM_NAME iphonesimulator-x86_64)
else()
  message(FATAL_ERROR "Invalid PLATFORM ${PLATFORM_NAME}.")
endif()

# Add Cubism Core.
# Import as static library.
add_library(Live2DCubismCore STATIC IMPORTED)
# Set library path and inlude path.
if(CSM_MAC_CATALYST)
    set_target_properties(Live2DCubismCore
      PROPERTIES
        IMPORTED_LOCATION_DEBUG
          ${CORE_PATH}/lib/experimental/catalyst/libLive2DCubismCore.a
        IMPORTED_LOCATION_RELEASE
          ${CORE_PATH}/lib/experimental/catalyst/libLive2DCubismCore.a
        INTERFACE_INCLUDE_DIRECTORIES ${CORE_PATH}/include
    )
else()
    set_target_properties(Live2DCubismCore
      PROPERTIES
        IMPORTED_LOCATION_DEBUG
          ${CORE_PATH}/lib/ios/Debug-${PLATFORM_NAME}/libLive2DCubismCore.a
        IMPORTED_LOCATION_RELEASE
          ${CORE_PATH}/lib/ios/Release-${PLATFORM_NAME}/libLive2DCubismCore.a
        INTERFACE_INCLUDE_DIRECTORIES ${CORE_PATH}/include
    )
endif()
# Get architecture.
EXECUTE_PROCESS( COMMAND uname -m COMMAND tr -d '\n' OUTPUT_VARIABLE ARCHITECTURE )
# Set library path and inlude path.
set_target_properties(Live2DCubismCore
  PROPERTIES
    IMPORTED_LOCATION ${CORE_PATH}/lib/macos/${ARCHITECTURE}/libLive2DCubismCore.a
    INTERFACE_INCLUDE_DIRECTORIES ${CORE_PATH}/include
)

# Specify Cubism Framework rendering.
set(FRAMEWORK_SOURCE Metal)
# Add Cubism Native Framework.
add_subdirectory(${FRAMEWORK_PATH} ${CMAKE_CURRENT_BINARY_DIR}/Framework)
add_subdirectory(${FRAMEWORK_SHADER_PATH} ${CMAKE_CURRENT_BINARY_DIR}/FrameworkShaders)
# Add rendering definition to framework.
target_compile_definitions(Framework PUBLIC CSM_TARGET_IPHONE_ES2)
# Add include path of GLEW to framework.
target_include_directories(Framework PUBLIC ${GLEW_PATH}/include)
# Link libraries to framework.
target_link_libraries(Framework Live2DCubismCore)

add_dependencies(Framework FrameworkShaders)

# Find libraries.
find_library(COREGRAPHICS_LIBRARY CoreGraphics)
find_library(FOUNDATION_LIBRARY Foundation)
find_library(METALKIT_LIBRARY MetalKit)
find_library(METAL_LIBRARY Metal)
find_library(QUARTZCORE_LIBRARY QuartzCore)
find_library(UIKIT_LIBRARY UIKit)
find_library(AVFOUNDATION_LIBRARY AVFoundation)          # 영상 프레임·소리(IosMedia)
find_library(PDFKIT_LIBRARY PDFKit)                      # PDF 페이지 그리기(IosMedia)
find_library(PHOTOSUI_LIBRARY PhotosUI)                  # 사진·영상 선택기(ChatOverlay)
find_library(UTTYPES_LIBRARY UniformTypeIdentifiers)     # 파일 선택기 형식(ChatOverlay)
find_library(COREMEDIA_LIBRARY CoreMedia)


# ---------------------------------------------------------------------------
# AI 챗봇 계층(OpenAI 형식 서버 스트리밍·도구·아바타 동작·채팅 UI)은 ARC 로 작성했다.
# 샘플 앱 타깃은 ARC 가 꺼져 있으므로(아래 CLANG_ENABLE_OBJC_ARC NO) 별도 정적 라이브러리로 분리해 타깃 단위로 ARC 를 켠다.
# ---------------------------------------------------------------------------
add_library(ChatKit STATIC
  ${CMAKE_CURRENT_SOURCE_DIR}/src/Chat/StreamParser.mm
  ${CMAKE_CURRENT_SOURCE_DIR}/src/Chat/Avatar.mm
  ${CMAKE_CURRENT_SOURCE_DIR}/src/Chat/Tool.mm
  ${CMAKE_CURRENT_SOURCE_DIR}/src/Chat/GeminiClient.mm
  ${CMAKE_CURRENT_SOURCE_DIR}/src/Chat/Tools.mm
  ${CMAKE_CURRENT_SOURCE_DIR}/src/Chat/ChatStore.mm
  ${CMAKE_CURRENT_SOURCE_DIR}/src/Chat/ChatController.mm
  ${CMAKE_CURRENT_SOURCE_DIR}/src/Chat/ChatOverlay.mm
  ${CMAKE_CURRENT_SOURCE_DIR}/src/Chat/ReactText.mm
  ${CMAKE_CURRENT_SOURCE_DIR}/src/Chat/CloudShape.mm
  ${CMAKE_CURRENT_SOURCE_DIR}/src/Chat/ThoughtCloudView.mm
  ${CMAKE_CURRENT_SOURCE_DIR}/src/Chat/ConversationManager.mm
  ${CMAKE_CURRENT_SOURCE_DIR}/src/Chat/MiniZip.mm
  ${CMAKE_CURRENT_SOURCE_DIR}/src/Chat/FileReader.mm
  ${CMAKE_CURRENT_SOURCE_DIR}/src/Chat/Attachments.mm
  ${CMAKE_CURRENT_SOURCE_DIR}/src/Chat/MoreTools.mm
  ${CMAKE_CURRENT_SOURCE_DIR}/src/Chat/IosMedia.mm
)
target_include_directories(ChatKit PUBLIC ${CMAKE_CURRENT_SOURCE_DIR}/src/Chat)
# 챗봇 계층은 Live2D/Cubism 헤더를 전혀 쓰지 않는다(모델 연결은 앱이 넘겨 주는 블록으로만 한다). Foundation/UIKit 만 필요하다.
set_target_properties(ChatKit PROPERTIES
  XCODE_ATTRIBUTE_CLANG_ENABLE_OBJC_ARC YES
  XCODE_ATTRIBUTE_CLANG_ENABLE_MODULES YES
)
set_target_properties(ChatKit PROPERTIES
  XCODE_ATTRIBUTE_IPHONEOS_DEPLOYMENT_TARGET ${CMAKE_OSX_DEPLOYMENT_TARGET}
)

# Make executable app.
add_executable(${APP_NAME})
# Add source files.
add_subdirectory(src)
# Link libraries to app.
target_link_libraries(${APP_NAME}
  ChatKit
  Framework
  ${COREGRAPHICS_LIBRARY}
  ${FOUNDATION_LIBRARY}
  ${METALKIT_LIBRARY}
  ${METAL_LIBRARY}
  ${QUARTZCORE_LIBRARY}
  ${UIKIT_LIBRARY}
  ${AVFOUNDATION_LIBRARY}
  ${PDFKIT_LIBRARY}
  ${PHOTOSUI_LIBRARY}
  ${UTTYPES_LIBRARY}
  ${COREMEDIA_LIBRARY}
)
target_link_libraries(ChatKit PUBLIC ${FOUNDATION_LIBRARY} ${UIKIT_LIBRARY} ${QUARTZCORE_LIBRARY}
  ${AVFOUNDATION_LIBRARY} ${PDFKIT_LIBRARY} ${PHOTOSUI_LIBRARY} ${UTTYPES_LIBRARY} ${COREMEDIA_LIBRARY} z)   # z: zip 해제(MiniZip)
# Specify include directories.
target_include_directories(${APP_NAME} PRIVATE ${STB_PATH})
# 정적 라이브러리의 Objective-C 클래스/카테고리를 링크 시 버리지 않도록 한다.
target_link_options(${APP_NAME} PRIVATE -ObjC)

# Copy resource directory to build directory.
# NOTE: In iOS, "Resources" is a reserved word of Xcode.
# Therefore, copy destination directory name to "Res".
target_sources(${APP_NAME} PUBLIC ${RES_PATH})
target_sources(${APP_NAME} PUBLIC ${FRAMEWORK_SHADER_PATH})

if(CSM_MAC_CATALYST)
  set_source_files_properties(${RES_PATH} PROPERTIES MACOSX_PACKAGE_LOCATION Resources)
else()
  set_source_files_properties(${RES_PATH} PROPERTIES MACOSX_PACKAGE_LOCATION Res)
endif()

# Add information aboud XCode project.
set_xcode_property(${APP_NAME}
  INFOPLIST_FILE
  "${CMAKE_CURRENT_SOURCE_DIR}/src/Info.plist"
  "All"
)
set_xcode_property(${APP_NAME} DEVELOPMENT_TEAM "" "All")
set_xcode_property(${APP_NAME} CODE_SIGN_IDENTITY "iPhone Developer" "All")
if(CSM_MAC_CATALYST)
    set_xcode_property(${APP_NAME}
      PRODUCT_BUNDLE_IDENTIFIER "com.live2d.demo-catalyst" "All"
    )
else()
    set_xcode_property(${APP_NAME}
      PRODUCT_BUNDLE_IDENTIFIER "com.live2d.demo-5-r.2" "All"
    )
endif()
set_xcode_property(${APP_NAME} TARGETED_DEVICE_FAMILY "1,2" "All")
if(PLATFORM STREQUAL "OS64" OR PLATFORM STREQUAL "SIMULATORARM64")
  set_xcode_property(${APP_NAME} ARCHS "arm64" "All")
elseif(PLATFORM STREQUAL "SIMULATOR64")
  set_xcode_property(${APP_NAME} ARCHS "x86_64" "All")
endif()

if(CSM_MAC_CATALYST)
  add_custom_command(
    TARGET ${APP_NAME}
    POST_BUILD
    COMMAND ${CMAKE_COMMAND} -E copy_directory ${CMAKE_CURRENT_BINARY_DIR}/FrameworkShaders/FrameworkMetallibs $<TARGET_FILE_DIR:${APP_NAME}>/Contents/Resources/FrameworkMetallibs
  )
else()
  add_custom_command(
    TARGET ${APP_NAME}
    POST_BUILD
    COMMAND ${CMAKE_COMMAND} -E copy_directory ${CMAKE_CURRENT_BINARY_DIR}/FrameworkShaders/FrameworkMetallibs $<TARGET_FILE_DIR:${APP_NAME}>/FrameworkMetallibs
  )
endif()

# Disable ARC
set_target_properties(
    ${APP_NAME}
    PROPERTIES
    MACOSX_BUNDLE YES
    XCODE_ATTRIBUTE_CLANG_ENABLE_OBJC_ARC NO
)

# You can change target that renderer draws by enabling following definition.
#
# * USE_RENDER_TARGET
#   Renderer draws to target of LAppView.
# * USE_MODEL_RENDER_TARGET
#   Renderer draws to target of each LAppModel.
# * default
#   Renderer draws to default main framebuffer.
#
# INFO: USE_RENDER_TARGET has higher priority than USE_MODEL_RENDER_TARGET.
#
# target_compile_definitions(${APP_NAME}
#   PRIVATE
#     USE_RENDER_TARGET
#     USE_MODEL_RENDER_TARGET
# )
