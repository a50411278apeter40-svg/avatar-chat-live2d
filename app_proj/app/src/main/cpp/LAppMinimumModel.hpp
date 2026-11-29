/**
 * Copyright(c) Live2D Inc. All rights reserved.
 *
 * Use of this source code is governed by the Live2D Open Software license
 * that can be found at https://www.live2d.com/eula/live2d-open-software-license-agreement_en.html.
 */

#pragma once

#include <string>
#include <map>
#include <mutex>
#include <CubismFramework.hpp>
#include <CubismModelSettingJson.hpp>
#include <Type/csmRectF.hpp>
#include <Rendering/OpenGL/CubismRenderTarget_OpenGLES2.hpp>
#include "LAppModel_Common.hpp"

/**
 * @brief ユーザーが実際に使用するモデルの実装クラス<br>
 *         モデル生成、機能コンポーネント生成、更新処理とレンダリングの呼び出しを行う。
 *
 */
class LAppMinimumModel : public LAppModel_Common
{
public:
    /**
     * @brief コンストラクタ
     */
    LAppMinimumModel();

    /**
    * @brief コンストラクタ
    */
    LAppMinimumModel(const std::string modelDirectoryName, const std::string currentModelDirectory);

    /**
     * @brief デストラクタ
     *
     */
    virtual ~LAppMinimumModel();

    /**
    * @brief パスを作成
    *
    * アセットのパスを作成する
    */
    std::string MakeAssetPath(const std::string & assetFileName);

    /**
     * @brief model3.jsonが置かれたディレクトリとファイルパスからモデルを生成する
     *
     */
    void LoadAssets(const std::string & fiileName, const std::function<void(Csm::csmByte*, Csm::csmSizeInt)>& afterLoadCallback);

    /**
     * @brief レンダラを再構築する
     *
     */
    void ReloadRenderer();

    /**
     * @brief   モデルの更新処理。モデルのパラメータから描画状態を決定する。
     *
     */
    void Update();

    /**
     * @brief   モデルを描画する処理。モデルを描画する空間のView-Projection行列を渡す。
     *
     * @param[in]  matrix  View-Projection行列
     */
    void Draw(Csm::CubismMatrix44& matrix);

    /**
     * @brief   引数で指定したモーションの再生を開始する。
     *
     * @param[in]   group                       モーショングループ名
     * @param[in]   no                          グループ内の番号
     * @param[in]   priority                    優先度
     * @return                                  開始したモーションの識別番号を返す。個別のモーションが終了したか否かを判定するIsFinished()の引数で使用する。開始できない時は「-1」
     */
    Csm::CubismMotionQueueEntryHandle StartMotion(const Csm::csmChar* group, Csm::csmInt32 no, Csm::csmInt32 priority);

    /**
     * @brief   引数で指定した表情モーションをセットする
     *
     * @param   expressionID    表情モーションのID
     */
    void SetExpression(const Csm::csmChar* expressionID);

    /**
    * @brief   イベントの発火を受け取る
    *
    */
    virtual void MotionEventFired(const Live2D::Cubism::Framework::csmString& eventValue);

    /**
    * @brief model3.jsonからモデルを生成する。<br>
    *         model3.jsonの記述に従ってモデル生成、モーション、物理演算などのコンポーネント生成を行う。
    */
    void SetupModel();

    /**
    * @brief   別ターゲットに描画する際に使用するバッファの取得
    */
    Csm::Rendering::CubismRenderTarget_OpenGLES2& GetRenderBuffer();

public:
    /** 한 프레임 분량을 한 번에 설정(락 1회). names/values 는 n 개. */
    void SetOverrides(const char* const* names, const float* values, int n);
    void SetOverride(const char* paramId, float value);   ///< 파라미터를 지정값으로 고정(매 프레임 마지막에 적용)
    void ClearOverride(const char* paramId);
private:
    void ApplyOverrides();
    // 파라미터 오버라이드. 이름 문자열을 매 프레임 해시로 다시 찾지 않도록 핸들을 처음 한 번만 얻어 캐시한다.
    struct OverrideEntry { Csm::CubismIdHandle id; float value; };
    std::map<std::string, OverrideEntry> _overrides;
    // 광고(배너) 파츠 인덱스 캐시(-2: 아직 안 찾음, -1: 없음)
    int _adPartIndex = -2;
    std::mutex _overrideMutex;
private:
    /**
     * @brief OpenGLのテクスチャユニットにテクスチャをロードする
     *
     */
    void SetupTextures();

    /**
     * @brief   モーションデータをグループ名から一括でロードする。<br>
     *           モーションデータの名前は内部でModelSettingから取得する。
     *
     * @param[in]   group  モーションデータのグループ名
     */
    void PreloadMotionGroup(const Csm::csmChar* group);

    /**
     * @brief   モーションデータをグループ名から一括で解放する。<br>
     *           モーションデータの名前は内部でModelSettingから取得する。
     *
     * @param[in]   group  モーションデータのグループ名
     */
    void ReleaseMotionGroup(const Csm::csmChar* group) const;

    /**
    * @brief すべてのモーションデータの解放
    *
    * すべてのモーションデータを解放する。
    */
    void ReleaseMotions();

    /**
    * @brief すべての表情データの解放
    *
    * すべての表情データを解放する。
    */
    void ReleaseExpressions();

    Csm::CubismModelSettingJson* _modelJson; ///< モデルセッティング情報
    std::string _modelDirName; ///< モデルセッティングが置かれたディレクトリの名称
    std::string _currentModelDirectory; ///< モデルセッティングが置かれたディレクトリ
    Csm::csmFloat32 _userTimeSeconds; ///< デルタ時間の積算値[秒]
    Csm::csmVector<Csm::CubismIdHandle> _eyeBlinkIds; ///< モデルに設定されたまばたき機能用パラメータID
    Csm::csmMap<Csm::csmString, Csm::ACubismMotion*>   _motions; ///< 読み込まれているモーションのリスト
    Csm::csmMap<Csm::csmString, Csm::ACubismMotion*>   _expressions; ///< 読み込まれている表情のリスト
    const Csm::CubismId* _idParamAngleX; ///< パラメータID: ParamAngleX
    const Csm::CubismId* _idParamAngleY; ///< パラメータID: ParamAngleX
    const Csm::CubismId* _idParamAngleZ; ///< パラメータID: ParamAngleX
    const Csm::CubismId* _idParamBodyAngleX; ///< パラメータID: ParamBodyAngleX
    const Csm::CubismId* _idParamEyeBallX; ///< パラメータID: ParamEyeBallX
    const Csm::CubismId* _idParamEyeBallY; ///< パラメータID: ParamEyeBallXY
    Csm::csmBool _motionUpdated; ///< モーション更新フラグ

    Csm::Rendering::CubismRenderTarget_OpenGLES2  _renderBuffer;   ///< フレームバッファ以外の描画先
};
