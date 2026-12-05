/**
 * Copyright(c) Live2D Inc. All rights reserved.
 *
 * Use of this source code is governed by the Live2D Open Software license
 * that can be found at https://www.live2d.com/eula/live2d-open-software-license-agreement_en.html.
 */

#include "LAppMinimumLive2DManager.hpp"
#include "JniBridgeC.hpp"
#include <string>
#include <GLES2/gl2.h>
#include <vector>
#include <cstdio>
#include <Rendering/CubismRenderer.hpp>
#include <Rendering/OpenGL/CubismOffscreenManager_OpenGLES2.hpp>
#include "LAppPal.hpp"
#include "LAppDefine.hpp"
#include "LAppMinimumDelegate.hpp"
#include "LAppMinimumModel.hpp"
#include "LAppMinimumView.hpp"

using namespace Csm;
using namespace LAppDefine;
using namespace std;

namespace {
    LAppMinimumLive2DManager* s_instance = nullptr;
}

LAppMinimumLive2DManager* LAppMinimumLive2DManager::GetInstance()
{
    if (!s_instance)
    {
        s_instance = new LAppMinimumLive2DManager();
    }

    return s_instance;
}

LAppMinimumLive2DManager* LAppMinimumLive2DManager::PeekInstance()
{
    return s_instance;
}

void LAppMinimumLive2DManager::ReleaseInstance()
{
    if (s_instance)
    {
        delete s_instance;
    }

    s_instance = nullptr;
}

LAppMinimumLive2DManager::LAppMinimumLive2DManager()
{
    _viewMatrix = new CubismMatrix44();
    LoadModel(_modelDirectoryName);
}

LAppMinimumLive2DManager::~LAppMinimumLive2DManager()
{
    ReleaseModel();
    delete _viewMatrix;
    Csm::Rendering::CubismOffscreenManager_OpenGLES2::ReleaseInstance();
}

void LAppMinimumLive2DManager::ReleaseModel()
{
    delete _model;
}

LAppMinimumModel* LAppMinimumLive2DManager::GetModel() const
{
    return _model;
}

void LAppMinimumLive2DManager::SetRenderTargetSize(csmUint32 width, csmUint32 height)
{
    if (_model)
    {
        _model->SetRenderTargetSize(width, height);
    }
}

void LAppMinimumLive2DManager::OnDrag(csmFloat32 x, csmFloat32 y) const
{
    LAppMinimumModel* model = GetModel();
    model->SetDragging(x, y);
}

void LAppMinimumLive2DManager::OnUpdate() const
{
    int width = LAppMinimumDelegate::GetInstance()->GetWindowWidth();
    int height = LAppMinimumDelegate::GetInstance()->GetWindowHeight();

    // モデルで使用するオフスクリーン管理の開始処理
    Csm::Rendering::CubismOffscreenManager_OpenGLES2::GetInstance()->BeginFrameProcess();

    CubismMatrix44 projection;

    LAppMinimumModel* model = GetModel();

    float displayRatio = static_cast<float>(height) / static_cast<float>(width);
    float canvasRatio = model->GetModel()->GetCanvasHeight() / model->GetModel()->GetCanvasWidth();
    if (canvasRatio < displayRatio)
    {
        // 横に長いモデルを縦長ウィンドウに表示する際モデルの横サイズでscaleを算出する
        model->GetModelMatrix()->SetWidth(2.0f);
        projection.Scale(1.0f, static_cast<float>(width) / static_cast<float>(height));
    }
    else
    {
        model->GetModelMatrix()->SetHeight(2.0f);
        projection.Scale(static_cast<float>(height) / static_cast<float>(width), 1.0f);
    }

    // 必要があればここで乗算
    if (_viewMatrix)
    {
        projection.MultiplyByMatrix(_viewMatrix);
    }

    // モデル1体描画前コール
    LAppMinimumDelegate::GetInstance()->GetView()->PreModelDraw(*model);

    static bool s_first = true;
    if (s_first) JniBridgeC::Trace("8.첫 프레임 Update");
    model->Update();
    if (s_first) JniBridgeC::Trace("9.첫 프레임 Draw");
    model->Draw(projection);

    // HEADPOS: 그려진 화면에서 모델의 머리끝·아래 끝·가로 중심을 비율로 재서 자바(생각 풍선 위치)로 보낸다.
    // 배경이 불투명 검정이라 '검정과 다른 픽셀'을 모델로 본다(파이썬 판의 solid 모드와 같은 방법, 임계값 20~120 에서 같은 결과를 확인).
    // 부담을 줄이려고 처음 30프레임 중 몇 번과 화면 크기가 바뀔 때만 읽는다.
    {
        static int s_hp_frame = 0, s_hp_w = 0, s_hp_h = 0, s_hp_ok = 0;
        s_hp_frame++;
        bool sizeChanged = (width != s_hp_w || height != s_hp_h);
        if (sizeChanged) { s_hp_w = width; s_hp_h = height; s_hp_frame = 0; s_hp_ok = 0; }
        if (width > 40 && height > 40 && s_hp_ok < 3 && (s_hp_frame == 5 || s_hp_frame == 15 || s_hp_frame == 30))
        {
            std::vector<unsigned char> px((size_t)width * height * 4);
            glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, px.data());
            int top = -1, bot = -1; long long sx = 0, sn = 0;
            std::vector<int> rowCount(height, 0);
            for (int gy = 0; gy < height; gy++)                       // GL 은 아래 행이 0 이다
            {
                const unsigned char* row = &px[(size_t)gy * width * 4];
                int cnt = 0;
                for (int x = 0; x < width; x += 2)                    // 가로는 2칸마다만 본다
                    if ((int)row[x * 4] + row[x * 4 + 1] + row[x * 4 + 2] > 40) cnt++;
                rowCount[gy] = cnt;
            }
            for (int gy = height - 1; gy >= 0; gy--)                  // 화면 위에서부터(= GL 행 번호가 큰 쪽부터) 처음 2칸 이상 그려진 행
                if (rowCount[gy] >= 2) { top = height - 1 - gy; break; }
            for (int gy = 0; gy < height; gy++)
                if (rowCount[gy] >= 2) { bot = height - 1 - gy; break; }
            if (top >= 0 && bot > top && (bot - top) > height / 30)      // 모델이 작게 그려져도(폭 기준 스케일) 측정한다: 화면 높이의 3% 넘으면
            {
                int headEnd = top + (int)((bot - top) * 0.563f);       // 머리(턱까지) 구간의 가로 중심(폰 실측 턱 비율)
                for (int ty = top; ty < headEnd && ty < height; ty += 2)
                {
                    const unsigned char* row = &px[(size_t)(height - 1 - ty) * width * 4];
                    for (int x = 0; x < width; x += 2)
                        if ((int)row[x * 4] + row[x * 4 + 1] + row[x * 4 + 2] > 40) { sx += x; sn++; }
                }
                float cx = sn > 0 ? (float)sx / (float)sn / (float)width : 0.5f;
                char buf[160];
                snprintf(buf, sizeof(buf), "HEADPOS top=%.4f bottom=%.4f cx=%.4f w=%d h=%d", (float)top / height, (float)bot / height, cx, width, height);
                JniBridgeC::ReportDiag(buf);
                JniBridgeC::Trace(buf);
                s_hp_ok++;
            }
        }
    }

    // FRAMEDUMP: 디버그용. 60번째 프레임에서 화면을 90x200 으로 줄여 base64 로 trace 파일에 기록(에뮬레이터 시험에서 복원해 확인)
    static int s_frame = 0; s_frame++;
    if (s_frame == 3 && width > 0 && height > 0)
    {
        std::vector<unsigned char> px((size_t)width * height * 4);
        glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, px.data());
        const int OW = 90, OH = 200;
        static const char* B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        std::string rgb; rgb.reserve(OW * OH * 3);
        for (int y = 0; y < OH; y++) for (int x = 0; x < OW; x++)
        {
            int sx = x * width / OW, sy = (OH - 1 - y) * height / OH; // GL 은 아래부터라 뒤집는다
            const unsigned char* q = &px[((size_t)sy * width + sx) * 4];
            rgb.push_back((char)q[0]); rgb.push_back((char)q[1]); rgb.push_back((char)q[2]);
        }
        std::string out; out.reserve(rgb.size() * 4 / 3 + 8);
        for (size_t i = 0; i < rgb.size(); i += 3)
        {
            unsigned v = ((unsigned char)rgb[i] << 16) | ((i + 1 < rgb.size() ? (unsigned char)rgb[i + 1] : 0) << 8) | (i + 2 < rgb.size() ? (unsigned char)rgb[i + 2] : 0);
            out.push_back(B64[(v >> 18) & 63]); out.push_back(B64[(v >> 12) & 63]); out.push_back(B64[(v >> 6) & 63]); out.push_back(B64[v & 63]);
        }
        std::string line = std::string("FRAMEDUMP ") + std::to_string(width) + "x" + std::to_string(height) + " " + out;
        JniBridgeC::Trace(line.c_str());
    }
    if (s_first) { JniBridgeC::Trace("10.첫 프레임 완료"); s_first = false; }///< 参照渡しなのでprojectionは変質する

    // モデル1体描画前コール
    LAppMinimumDelegate::GetInstance()->GetView()->PostModelDraw(*model);

    // モデルで使用するオフスクリーン管理の終了処理
    Csm::Rendering::CubismOffscreenManager_OpenGLES2::GetInstance()->EndFrameProcess();
    // もし余っているオフスクリーンのリソースを解放したい場合行う処理
    Csm::Rendering::CubismOffscreenManager_OpenGLES2::GetInstance()->ReleaseStaleRenderTextures();
}

void LAppMinimumLive2DManager::SetAssetDirectory(const std::string &path)
{
    _currentModelDirectory = path;
}

void LAppMinimumLive2DManager::LoadModel(const std::string modelDirectoryName)
{
    // モデルのディレクトリを指定
    SetAssetDirectory(LAppDefine::ResourcesPath + modelDirectoryName + "/");

    // モデルデータの新規生成
    _model = new LAppMinimumModel(modelDirectoryName, _currentModelDirectory);

    // モデルデータの読み込み及び生成とセットアップを行う
    static_cast<LAppMinimumModel*>(_model)->SetupModel();
}


