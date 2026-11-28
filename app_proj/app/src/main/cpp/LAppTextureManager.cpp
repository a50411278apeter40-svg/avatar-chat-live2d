/**
 * Copyright(c) Live2D Inc. All rights reserved.
 *
 * Use of this source code is governed by the Live2D Open Software license
 * that can be found at https://www.live2d.com/eula/live2d-open-software-license-agreement_en.html.
 */

#include "LAppTextureManager.hpp"
#include "JniBridgeC.hpp"
#include <vector>
#include <cstdio>
#include <iostream>
#define STBI_NO_STDIO
#define STBI_ONLY_PNG
#define STB_IMAGE_IMPLEMENTATION
#include "stb_image.h"
#include "LAppPal.hpp"

LAppTextureManager::LAppTextureManager() : LAppTextureManager_Common()
{
}

LAppTextureManager::~LAppTextureManager()
{
    ReleaseTextures();
}

LAppTextureManager::TextureInfo* LAppTextureManager::CreateTextureFromPngFile(std::string fileName)
{
    //search loaded texture already.
    for (Csm::csmUint32 i = 0; i < _texturesInfo.GetSize(); i++)
    {
        if (_texturesInfo[i]->fileName == fileName)
        {
            return _texturesInfo[i];
        }
    }

    GLuint textureId;
    int width, height, channels;
    unsigned int size;
    unsigned char* png;
    unsigned char* address;

    address = LAppPal::LoadFileAsBytes(fileName, &size);
    if (address == nullptr || size == 0)
    {
        JniBridgeC::ReportDiag(("텍스처 파일 로드 실패: " + fileName).c_str());
        return nullptr;
    }

    // png情報を取得する
    png = stbi_load_from_memory(
        address,
        static_cast<int>(size),
        &width,
        &height,
        &channels,
        STBI_rgb_alpha);
    if (png == nullptr)
    {
        JniBridgeC::ReportDiag(("텍스처 PNG 디코드 실패(메모리 부족 가능): " + fileName).c_str());
        LAppPal::ReleaseBytes(address);
        return nullptr;
    }

    // GPU 가 지원하는 최대 크기를 넘으면 절반씩 줄여서 올린다 (검은 화면 방지)
    GLint maxTex = 2048;
    glGetIntegerv(GL_MAX_TEXTURE_SIZE, &maxTex);
    {
        char b[160]; snprintf(b, sizeof(b), "GL_MAX_TEXTURE_SIZE=%d, 텍스처=%dx%d", (int)maxTex, width, height);
        JniBridgeC::ReportDiag(b);
    }
    while ((width > maxTex || height > maxTex) && width > 2 && height > 2)
    {
        const int nw = width / 2, nh = height / 2;
        unsigned char* half = static_cast<unsigned char*>(malloc(static_cast<size_t>(nw) * nh * 4));
        if (!half) break;
        for (int y = 0; y < nh; y++)
            for (int x = 0; x < nw; x++)
                for (int c = 0; c < 4; c++)
                {
                    const int sx = x * 2, sy = y * 2;
                    int sum = png[((sy) * width + sx) * 4 + c] + png[((sy) * width + sx + 1) * 4 + c]
                            + png[((sy + 1) * width + sx) * 4 + c] + png[((sy + 1) * width + sx + 1) * 4 + c];
                    half[(y * nw + x) * 4 + c] = static_cast<unsigned char>(sum / 4);
                }
        stbi_image_free(png);
        png = half; width = nw; height = nh;
        // 위에서 stbi_image_free 로 해제하면 안 되는 malloc 메모리이므로 아래 해제 단계에서 구분
        JniBridgeC::ReportDiag("텍스처를 GL 한도에 맞춰 축소함");
    }
    {
#ifdef PREMULTIPLIED_ALPHA_ENABLE
        unsigned int* fourBytes = reinterpret_cast<unsigned int*>(png);
        for (int i = 0; i < width * height; i++)
        {
            unsigned char* p = png + i * 4;
            fourBytes[i] = LAppTextureManager_Common::Premultiply(p[0], p[1], p[2], p[3]);
        }
#endif
    }

    // OpenGL用のテクスチャを生成する
    glGenTextures(1, &textureId);
    glBindTexture(GL_TEXTURE_2D, textureId);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, width, height, 0, GL_RGBA, GL_UNSIGNED_BYTE, png);
    {
        const GLenum err = glGetError();
        if (err != GL_NO_ERROR)
        {
            char b[120]; snprintf(b, sizeof(b), "glTexImage2D 오류 0x%x (%dx%d)", (int)err, width, height);
            JniBridgeC::ReportDiag(b);
        }
    }
    glGenerateMipmap(GL_TEXTURE_2D);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glBindTexture(GL_TEXTURE_2D, 0);

    // 解放処理
    stbi_image_free(png);
    LAppPal::ReleaseBytes(address);

    LAppTextureManager::TextureInfo* textureInfo = new LAppTextureManager::TextureInfo();
    if (textureInfo != NULL)
    {
        textureInfo->fileName = fileName;
        textureInfo->width = width;
        textureInfo->height = height;
        textureInfo->id = textureId;

        _texturesInfo.PushBack(textureInfo);
    }

    return textureInfo;

}

void LAppTextureManager::ReleaseTextures()
{
    for (Csm::csmUint32 i = 0; i < _texturesInfo.GetSize(); i++)
    {
        glDeleteTextures(1, &(_texturesInfo[i]->id));
    }

    ReleaseTexturesInfo();
}

void LAppTextureManager::ReleaseTexture(Csm::csmUint32 textureId)
{
    for (Csm::csmUint32 i = 0; i < _texturesInfo.GetSize(); i++)
    {
        if (_texturesInfo[i]->id != textureId)
        {
            continue;
        }
        glDeleteTextures(1, &(_texturesInfo[i]->id));
        delete _texturesInfo[i];
        _texturesInfo.Remove(i);
        break;
    }
}

void LAppTextureManager::ReleaseTexture(std::string fileName)
{
    for (Csm::csmUint32 i = 0; i < _texturesInfo.GetSize(); i++)
    {
        if (_texturesInfo[i]->fileName == fileName)
        {
            glDeleteTextures(1, &(_texturesInfo[i]->id));
            delete _texturesInfo[i];
            _texturesInfo.Remove(i);
            break;
        }
    }
}
