#import "Avatar.h"
#include <vector>
#include <string>
#include <map>
#include <cmath>
#include <algorithm>
#include <mutex>

namespace {
struct Expr { std::vector<int> p; std::vector<double> v; double eyeOpen = 1.0, mouthBase = 0.0, shiftX = 0.0, shiftY = 0.0; };
struct Gesture { std::string name; double dur = 0; std::vector<int> p; std::vector<double> times; std::vector<std::vector<double>> vals; };
struct Active { const Gesture *g = nullptr; double t = 0; double inten = 0; };
}

@implementation Avatar {
    AvatarSink _sink;
    std::map<std::string, int> _index;
    std::vector<std::string> _names;
    std::vector<const char *> _cnames;
    std::vector<float> _out;
    std::vector<double> _sum;
    std::map<std::string, Expr> _expressions;
    std::vector<double> _exprTarget, _exprCur;
    double _eyeOpenTarget, _eyeOpenCur, _mouthBaseTarget, _mouthBaseCur;
    double _shiftXTarget, _shiftYTarget, _shiftXCur, _shiftYCur;
    double _blinkT, _nextBlink;
    std::map<std::string, Gesture> _gestures;
    Active _active[8];
    int _activeN;
    float _mouth;
    BOOL _speaking;
    double _clock;
    int iBreath, iAngleX, iAngleZ, iBodyX, iEyeBallX, iEyeBallY, iEyeLOpen, iEyeROpen, iMouthOpen;
    std::mutex _lock;
}

- (int)idx:(const std::string &)name {
    auto it = _index.find(name);
    if (it != _index.end()) return it->second;
    int i = (int)_names.size();
    _index[name] = i; _names.push_back(name);
    return i;
}

- (instancetype)initWithMotionData:(NSData *)json sink:(AvatarSink)sink {
    if ((self = [super init])) {
        _sink = [sink copy];
        _eyeOpenTarget = _eyeOpenCur = 1.0; _mouthBaseTarget = _mouthBaseCur = 0;
        _shiftXTarget = _shiftYTarget = _shiftXCur = _shiftYCur = 0;
        _blinkT = -1; _nextBlink = 2.5; _activeN = 0; _mouth = 0; _speaking = NO; _clock = 0;
        iBreath = [self idx:"ParamBreath"]; iAngleX = [self idx:"ParamAngleX"]; iAngleZ = [self idx:"ParamAngleZ"]; iBodyX = [self idx:"ParamBodyAngleX"];
        iEyeBallX = [self idx:"ParamEyeBallX"]; iEyeBallY = [self idx:"ParamEyeBallY"]; iEyeLOpen = [self idx:"ParamEyeLOpen"]; iEyeROpen = [self idx:"ParamEyeROpen"];
        iMouthOpen = [self idx:"ParamMouthOpenY"];

        NSDictionary *root = [NSJSONSerialization JSONObjectWithData:json options:0 error:nil];
        NSDictionary *ex = root[@"expressions"];
        for (NSString *name in ex) {
            NSDictionary *o = ex[name]; Expr e;
            for (NSString *p in o) {
                id v = o[p];
                if ([p isEqualToString:@"eyeShift"] && [v isKindOfClass:NSArray.class]) { e.shiftX = [v[0] doubleValue]; e.shiftY = [v[1] doubleValue]; }
                else if ([p isEqualToString:@"eyeOpen"] && [v isKindOfClass:NSNumber.class]) e.eyeOpen = [v doubleValue];
                else if ([p isEqualToString:@"mouthBase"] && [v isKindOfClass:NSNumber.class]) e.mouthBase = [v doubleValue];
                else if ([v isKindOfClass:NSNumber.class]) { e.p.push_back([self idx:p.UTF8String]); e.v.push_back([v doubleValue]); }
            }
            _expressions[name.UTF8String] = e;
        }
        NSDictionary *g = root[@"gestures"];
        for (NSString *name in g) {
            NSDictionary *def = g[name]; NSArray *keys = def[@"keys"];
            Gesture gs; gs.name = name.UTF8String; gs.dur = [def[@"dur"] doubleValue];
            NSMutableArray<NSString *> *pn = [NSMutableArray array];
            for (NSArray *kf in keys) for (NSString *p in kf[1]) if ([p hasPrefix:@"Param"] && ![pn containsObject:p]) [pn addObject:p];
            for (NSString *p in pn) gs.p.push_back([self idx:p.UTF8String]);
            for (NSArray *kf in keys) {
                gs.times.push_back([kf[0] doubleValue]);
                NSDictionary *o = kf[1]; std::vector<double> row;
                for (NSString *p in pn) row.push_back(o[p] ? [o[p] doubleValue] : 0.0);
                gs.vals.push_back(row);
            }
            _gestures[name.UTF8String] = gs;
        }
        size_t n = _names.size();
        _out.assign(n, 0.f); _sum.assign(n, 0.0); _exprTarget.assign(n, 0.0); _exprCur.assign(n, 0.0);
        for (auto &s : _names) _cnames.push_back(s.c_str());
        [self setExpression:@"neutral" intensity:1.0];
    }
    return self;
}

- (BOOL)hasExpression:(NSString *)n { return _expressions.count(n.UTF8String) > 0; }
- (BOOL)hasGesture:(NSString *)n { return _gestures.count(n.UTF8String) > 0; }

- (void)setExpression:(NSString *)name intensity:(double)intensity {
    std::lock_guard<std::mutex> lk(_lock);
    auto it = _expressions.find(name.UTF8String);
    if (it == _expressions.end()) return;
    const Expr &e = it->second;
    std::fill(_exprTarget.begin(), _exprTarget.end(), 0.0);
    _eyeOpenTarget = 1.0 + (e.eyeOpen - 1.0) * intensity;
    _mouthBaseTarget = e.mouthBase * intensity;
    _shiftXTarget = e.shiftX * intensity; _shiftYTarget = e.shiftY * intensity;
    for (size_t i = 0; i < e.p.size(); i++) _exprTarget[e.p[i]] = e.v[i] * intensity;
}

- (void)playGesture:(NSString *)name intensity:(double)intensity {
    std::lock_guard<std::mutex> lk(_lock);
    auto it = _gestures.find(name.UTF8String);
    if (it == _gestures.end()) return;
    Active *a;
    if (_activeN < 8) a = &_active[_activeN++]; else a = &_active[7];     // 가득 차면 마지막 칸 교체
    a->g = &it->second; a->t = 0; a->inten = intensity;
}

- (void)setSpeaking:(BOOL)s { _speaking = s; if (!s) _mouth = 0; }
- (void)setMouth:(float)v { _mouth = std::max(0.f, std::min(1.f, v)); }

- (void)run:(ChatAction *)a {
    if ([a.type isEqualToString:@"expression"]) [self setExpression:a.name intensity:a.intensity];
    else if ([a.type isEqualToString:@"gesture"]) [self playGesture:a.name intensity:a.intensity];
}

// 제스처의 한 시점 값을 키프레임 사이 smoothstep 보간으로 계산해 _sum 에 더한다.
- (void)addGesture:(const Gesture &)g t:(double)t scale:(double)scale {
    size_t nk = g.times.size();
    for (size_t q = 0; q < g.p.size(); q++) {
        double prevT = 0, prevV = 0, nextT = g.dur, nextV = 0; bool found = false;
        for (size_t i = 0; i < nk; i++) {
            double kt = g.times[i], v = g.vals[i][q];
            if (kt <= t) { prevT = kt; prevV = v; }
            else { nextT = kt; nextV = v; found = true; break; }
        }
        double val;
        if (!found) val = prevV;
        else { double u = (nextT - prevT) <= 1e-9 ? 1 : (t - prevT) / (nextT - prevT); double e = u * u * (3 - 2 * u); val = prevV + (nextV - prevV) * e; }
        _sum[g.p[q]] += val * scale;
    }
}

- (void)tick:(double)dt {
    std::lock_guard<std::mutex> lk(_lock);
    if (dt <= 0 || dt > 0.5) dt = 1.0 / 60.0;
    _clock += dt;
    std::fill(_sum.begin(), _sum.end(), 0.0);
    double k = 1 - std::exp(-dt / 0.18);
    for (size_t i = 0; i < _exprCur.size(); i++) {
        double t = _exprTarget[i];
        if (t == 0.0 && _exprCur[i] == 0.0) continue;
        _exprCur[i] += (t - _exprCur[i]) * k;
        _sum[i] += _exprCur[i];
    }
    _eyeOpenCur += (_eyeOpenTarget - _eyeOpenCur) * k;
    _mouthBaseCur += (_mouthBaseTarget - _mouthBaseCur) * k;
    _shiftXCur += (_shiftXTarget - _shiftXCur) * k; _shiftYCur += (_shiftYTarget - _shiftYCur) * k;
    _sum[iEyeBallX] += _shiftXCur + 0.12 * std::sin(_clock * 0.7);
    _sum[iEyeBallY] += _shiftYCur + 0.08 * std::sin(_clock * 0.5 + 1.3);
    _nextBlink -= dt;
    if (_blinkT < 0 && _nextBlink <= 0) { _blinkT = 0; _nextBlink = 2.2 + 3.0 * (0.5 + 0.5 * std::sin(_clock * 1.7 + 0.3)); }
    double blinkMul = 1.0;
    if (_blinkT >= 0) {
        _blinkT += dt;
        if (_blinkT < 0.085) blinkMul = 1.0 - _blinkT / 0.085;
        else if (_blinkT < 0.255) blinkMul = (_blinkT - 0.085) / 0.17;
        else _blinkT = -1;
    }
    double eyeOpen = std::max(0.0, std::min(1.2, _eyeOpenCur)) * blinkMul;
    for (int i = _activeN - 1; i >= 0; i--) {
        Active &a = _active[i]; a.t += dt;
        if (a.t >= a.g->dur) { std::swap(_active[i], _active[_activeN - 1]); _activeN--; continue; }
        [self addGesture:*a.g t:a.t scale:a.inten / 0.6];
    }
    _sum[iBreath] += 0.5 + 0.5 * std::sin(_clock * 1.9);
    _sum[iAngleX] += 2.2 * std::sin(_clock * 0.55);
    _sum[iAngleZ] += 1.4 * std::sin(_clock * 0.4 + 1.0);
    _sum[iBodyX] += 1.2 * std::sin(_clock * 0.45 + 2.0);
    _sum[iEyeLOpen] = eyeOpen; _sum[iEyeROpen] = eyeOpen;
    _sum[iMouthOpen] = _speaking ? std::max(_mouth, (float)_mouthBaseCur) : (float)_mouthBaseCur;
    for (size_t i = 0; i < _sum.size(); i++) _out[i] = (float)_sum[i];
    if (_sink) _sink(_cnames.data(), _out.data(), (int)_out.size());
}
@end
