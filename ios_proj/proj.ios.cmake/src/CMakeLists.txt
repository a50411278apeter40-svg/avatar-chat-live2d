target_sources(${APP_NAME}
  PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/AppDelegate.h
    ${CMAKE_CURRENT_SOURCE_DIR}/AppDelegate.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/SceneDelegate.h
    ${CMAKE_CURRENT_SOURCE_DIR}/SceneDelegate.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/LAppAllocator.h
    ${CMAKE_CURRENT_SOURCE_DIR}/LAppAllocator.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/LAppDefine.h
    ${CMAKE_CURRENT_SOURCE_DIR}/LAppDefine.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/LAppLive2DManager.h
    ${CMAKE_CURRENT_SOURCE_DIR}/LAppLive2DManager.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/LAppModel.h
    ${CMAKE_CURRENT_SOURCE_DIR}/LAppModel.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/LAppPal.h
    ${CMAKE_CURRENT_SOURCE_DIR}/LAppPal.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/LAppSprite.h
    ${CMAKE_CURRENT_SOURCE_DIR}/LAppSprite.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/LAppSprite.h
    ${CMAKE_CURRENT_SOURCE_DIR}/LAppSprite.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/LAppModelSprite.h
    ${CMAKE_CURRENT_SOURCE_DIR}/LAppModelSprite.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/LAppTextureManager.h
    ${CMAKE_CURRENT_SOURCE_DIR}/LAppTextureManager.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/main.m
    ${CMAKE_CURRENT_SOURCE_DIR}/TouchManager.h
    ${CMAKE_CURRENT_SOURCE_DIR}/TouchManager.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/ViewController.h
    ${CMAKE_CURRENT_SOURCE_DIR}/ViewController.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/MetalUIView.h
    ${CMAKE_CURRENT_SOURCE_DIR}/MetalUIView.m
    ${CMAKE_CURRENT_SOURCE_DIR}/MetalView.h
    ${CMAKE_CURRENT_SOURCE_DIR}/MetalView.m
    ${CMAKE_CURRENT_SOURCE_DIR}/Shaders
    ${CMAKE_CURRENT_SOURCE_DIR}/ChatAssets/system_prompt.txt
    ${CMAKE_CURRENT_SOURCE_DIR}/ChatAssets/motion_data.json
    # ---- AI 챗봇 계층 (Gemini 스트리밍, 도구, 아바타 동작) ----
    ${CMAKE_CURRENT_SOURCE_DIR}/Chat/StreamParser.h
    ${CMAKE_CURRENT_SOURCE_DIR}/Chat/StreamParser.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/Chat/Avatar.h
    ${CMAKE_CURRENT_SOURCE_DIR}/Chat/Avatar.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/Chat/Tool.h
    ${CMAKE_CURRENT_SOURCE_DIR}/Chat/Tool.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/Chat/GeminiClient.h
    ${CMAKE_CURRENT_SOURCE_DIR}/Chat/GeminiClient.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/Chat/Tools.h
    ${CMAKE_CURRENT_SOURCE_DIR}/Chat/Tools.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/Chat/ChatStore.h
    ${CMAKE_CURRENT_SOURCE_DIR}/Chat/ChatStore.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/Chat/ChatController.h
    ${CMAKE_CURRENT_SOURCE_DIR}/Chat/ChatController.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/Chat/ChatOverlay.h
    ${CMAKE_CURRENT_SOURCE_DIR}/Chat/ChatOverlay.mm
)

# 샘플은 ARC 가 꺼져 있다(수동 retain/release). 새로 만든 Chat 파일은 ARC 로 작성했으므로 파일 단위로만 켠다.
set_source_files_properties(
    ${CMAKE_CURRENT_SOURCE_DIR}/Chat/StreamParser.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/Chat/Avatar.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/Chat/Tool.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/Chat/GeminiClient.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/Chat/Tools.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/Chat/ChatStore.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/Chat/ChatController.mm
    ${CMAKE_CURRENT_SOURCE_DIR}/Chat/ChatOverlay.mm
  PROPERTIES COMPILE_FLAGS "-fobjc-arc")

set_source_files_properties(${CMAKE_CURRENT_SOURCE_DIR}/Shaders PROPERTIES MACOSX_PACKAGE_LOCATION Shaders)

set(RESOURCE_FILES
  ${CMAKE_CURRENT_SOURCE_DIR}/Shaders
  ${CMAKE_CURRENT_SOURCE_DIR}/ChatAssets/system_prompt.txt
  ${CMAKE_CURRENT_SOURCE_DIR}/ChatAssets/motion_data.json
)

set_target_properties(${APP_NAME} PROPERTIES
  MACOSX_BUNDLE TRUE
  MACOSX_FRAMEWORK_IDENTIFIER org.cmake.ExecutableTarget
  RESOURCE "${RESOURCE_FILES}"
)
