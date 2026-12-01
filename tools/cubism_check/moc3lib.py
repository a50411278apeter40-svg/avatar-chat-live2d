"""moc3(V5_0) 파서/라이터. 비공식 스펙(AyagamiDev/docs) 기반.

파일 = 헤더(0x40) + 섹션 오프셋 표(480 x u32) + 섹션들. 섹션 0=개수표, 1=Canvas, 2~=클래스 필드별 배열.
각 필드 배열은 객체 순서대로 같은 폭의 값이 나열돼 있다. 참조(예: parent)는 '객체 번호'(없으면 -1)이고,
'forms (start,count)'처럼 다른 배열의 구간을 가리키는 필드는 그 배열의 번호를 쓴다.
"""
from __future__ import annotations
import struct, copy

ALIGN = 64
CLASSES = ["Part", "Deformer", "WarpDeformer", "RotDeformer", "ArtMesh", "Param", "PartForm", "WarpForm", "RotForm", "ArtMeshForm",
           "VertexCoord", "ParamMapRef", "ParamMapSet", "ParamMap", "Keypoint", "TexCoord", "VertexIndex", "ArtMeshRef",
           "DrawGroup", "DrawItem", "Glue", "GlueCoord", "GlueForm",
           "MultiplyColor", "ScreenColor", "BlendParamMap", "BlendFormMap", "WarpBlendFormMaps", "ArtMeshBlendFormMaps",
           "BlendWeightLimitRef", "BlendWeightLimit", "BlendWeightLimitPoint",
           "PartBlendFormMaps", "RotBlendFormMaps", "GlueBlendFormMaps"]
NCLS_V5_0 = 35

# (섹션번호, 필드이름, 포맷, 클래스)  포맷: 'u8','u32','i32','f32','u64','id'(64바이트 문자열),'u16'
# i32 로 쓰는 필드는 -1 = 없음.  문서의 섹션 번호가 곧 파일의 섹션 번호다.
F = []
def add(cls, fields, start):
    for k, (name, fmt) in enumerate(fields):
        F.append((start + k, f"{cls}.{name}", fmt, cls))
add("Part", [("hdr","u64"),("id","id"),("pms","i32"),("forms_s","i32"),("forms_c","i32"),("vis_am","i32"),("vis_def","i32"),("parent","i32")], 2)
add("Deformer", [("hdr","u64"),("id","id"),("pms","i32"),("unk","i32"),("vis","i32"),("part","i32"),("parent","i32"),("type","i32"),("i_typed","i32")], 10)
add("WarpDeformer", [("pms","i32"),("forms_s","i32"),("forms_c","i32"),("vcount","i32"),("ydiv","i32"),("xdiv","i32")], 19)
add("RotDeformer", [("pms","i32"),("forms_s","i32"),("forms_c","i32"),("angle","f32")], 25)
add("ArtMesh", [("hdr","u64"),("unk_a","u64"),("unk_b","u64"),("unk_c","u64"),("id","id"),("pms","i32"),("forms_s","i32"),("forms_c","i32"),
                ("unk1","i32"),("vis","i32"),("part","i32"),("deformer","i32"),("texture","i32"),("render","u8"),("vcount","i32"),
                ("tex_start","i32"),("idx_s","i32"),("idx_c","i32"),("clips_s","i32"),("clips_c","i32")], 29)
add("Param", [("hdr","u64"),("id","id"),("max","f32"),("min","f32"),("default","f32"),("repeat","i32"),("snap","i32"),("maps_s","i32"),("maps_c","i32")], 49)
add("PartForm", [("depth","f32")], 58)
add("WarpForm", [("opacity","f32"),("start","i32")], 59)
add("RotForm", [("opacity","f32"),("angle","f32"),("px","f32"),("py","f32"),("scale","f32"),("flipx","i32"),("flipy","i32")], 61)
add("ArtMeshForm", [("opacity","f32"),("depth","f32"),("start","i32")], 68)
add("VertexCoord", [("v","f32")], 71)
add("ParamMapRef", [("map","i32")], 72)
add("ParamMapSet", [("refs_s","i32"),("refs_c","i32")], 73)
add("ParamMap", [("kp_s","i32"),("kp_c","i32")], 75)
add("Keypoint", [("v","f32")], 77)
add("TexCoord", [("v","f32")], 78)
add("VertexIndex", [("v","u16")], 79)
add("ArtMeshRef", [("artmesh","i32")], 80)
add("DrawGroup", [("items_s","i32"),("items_c","i32"),("total","i32"),("maxd","f32"),("mind","f32")], 81)
add("DrawItem", [("type","i32"),("i_child","i32"),("group","i32")], 86)
add("Glue", [("hdr","u64"),("id","id"),("pms","i32"),("forms_s","i32"),("forms_c","i32"),("am1","i32"),("am2","i32"),("coords_s","i32"),("coords_c","i32")], 89)
add("GlueCoord", [("weight","f32"),("vindex","i32")], 98)
add("GlueForm", [("compat","f32")], 100)
add("WarpDeformer", [("bilinear","i32")], 101)
add("Param", [("unk0","u64"),("kp_s","i32"),("kp_c","i32")], 102)
add("WarpDeformer", [("icolor","i32")], 105)
add("RotDeformer", [("icolor","i32")], 106)
add("ArtMesh", [("icolor","i32")], 107)
add("MultiplyColor", [("r","f32"),("g","f32"),("b","f32")], 108)
add("ScreenColor", [("r","f32"),("g","f32"),("b","f32")], 111)
add("Param", [("blendshape","i32"),("bmaps_s","i32"),("bmaps_c","i32")], 114)
add("BlendParamMap", [("kp_s","i32"),("kp_c","i32"),("neutral","i32")], 117)
add("BlendFormMap", [("param_map","i32"),("i_forms","i32"),("cnt_forms","i32"),("bl_s","i32"),("bl_c","i32")], 120)
add("WarpBlendFormMaps", [("warp","i32"),("maps_s","i32"),("maps_c","i32")], 125)
add("ArtMeshBlendFormMaps", [("artmesh","i32"),("maps_s","i32"),("maps_c","i32")], 128)
add("BlendWeightLimitRef", [("limit","i32")], 131)
add("BlendWeightLimit", [("param","i32"),("pts_s","i32"),("pts_c","i32")], 132)
add("BlendWeightLimitPoint", [("value","f32"),("weight","f32")], 135)
add("WarpForm", [("mcolor","i32"),("scolor","i32")], 137)
add("RotForm", [("mcolor","i32"),("scolor","i32")], 139)
add("ArtMeshForm", [("mcolor","i32"),("scolor","i32")], 141)
add("PartBlendFormMaps", [("part","i32"),("maps_s","i32"),("maps_c","i32")], 143)
add("RotBlendFormMaps", [("rot","i32"),("maps_s","i32"),("maps_c","i32")], 146)
add("GlueBlendFormMaps", [("glue","i32"),("maps_s","i32"),("maps_c","i32")], 149)

WIDTH = {"u8": 1, "u16": 2, "u32": 4, "i32": 4, "f32": 4, "u64": 8, "id": 64}
STRUCT = {"u8": "B", "u16": "H", "u32": "I", "i32": "i", "f32": "f", "u64": "Q"}


class Moc:
    """파싱된 moc3. self.cols[섹션번호] = 값 리스트(객체 순서). self.counts[클래스] = 개수."""
    def __init__(self, data: bytes):
        self.data = data
        self.version = data[4]
        assert data[:4] == b"MOC3" and self.version == 5, "V5_0 moc3 만 지원"
        self.offs = list(struct.unpack_from("<480I", data, 0x40))
        self.counts = dict(zip(CLASSES, struct.unpack_from(f"<{NCLS_V5_0}I", data, self.offs[0])))
        self.canvas = struct.unpack_from("<5f", data, self.offs[1])
        self.cols = {}
        known = {f[0] for f in F}
        for sec, name, fmt, cls in F:
            n = self.counts[cls]
            o = self.offs[sec]
            w = WIDTH[fmt]
            if fmt == "id":
                vals = [data[o + i * 64:o + (i + 1) * 64].split(b"\0", 1)[0].decode("utf-8") for i in range(n)]
            else:
                vals = list(struct.unpack_from(f"<{n}{STRUCT[fmt]}", data, o)) if n else []
            self.cols[sec] = vals
        # 해석하지 않는 섹션(미지정/빈 섹션)은 원본 바이트를 그대로 보관한다
        self.raw = {}
        nz = [(i, o) for i, o in enumerate(self.offs) if o]
        self.order = [i for i, _ in nz]
        for k, (i, o) in enumerate(nz):
            end = nz[k + 1][1] if k + 1 < len(nz) else len(data)
            if i not in known and i != 0 and i != 1:
                self.raw[i] = data[o:end]
        self.head = data[:0x40 + 480 * 4]           # 헤더+오프셋표(오프셋은 다시 계산)
        self.sec_names = {f[0]: f[1] for f in F}

    # ---- 접근 도우미
    def col(self, name):
        for sec, n, fmt, cls in F:
            if n == name:
                return self.cols[sec]
        raise KeyError(name)

    def sec_of(self, name):
        for sec, n, fmt, cls in F:
            if n == name:
                return sec
        raise KeyError(name)

    # ---- 직렬화
    def pack(self) -> bytes:
        out = bytearray(self.head[:0x40])
        known = {f[0]: f for f in F}
        chunks = {}
        # 섹션 0: 개수표(256바이트, 35개 + 패딩)
        cnt = struct.pack(f"<{NCLS_V5_0}I", *[self.counts[c] for c in CLASSES]).ljust(0x100, b"\0")
        chunks[0] = cnt
        chunks[1] = struct.pack("<5f", *self.canvas).ljust(64, b"\0")
        for sec, name, fmt, cls in F:
            vals = self.cols[sec]
            if fmt == "id":
                b = b"".join(v.encode("utf-8")[:63].ljust(64, b"\0") for v in vals)
            else:
                b = struct.pack(f"<{len(vals)}{STRUCT[fmt]}", *vals) if vals else b""
            chunks[sec] = b
        for sec, b in self.raw.items():
            chunks[sec] = b
        # 오프셋표 다시 만들기: 원래 섹션 순서·정렬 규칙을 따른다(식별자 섹션은 4, 나머지는 64바이트 정렬)
        offs = [0] * 480
        body = bytearray()
        base = 0x40 + 480 * 4
        pos = base
        for sec in self.order:
            b = chunks[sec]
            al = 4 if (sec in known and known[sec][2] == "id") else 64
            pad = (-pos) % al
            body += b"\0" * pad; pos += pad
            offs[sec] = pos
            # 섹션 끝은 다음 섹션 시작 전에 정렬되므로 여기선 그대로 둔다
            body += b; pos += len(b)
        # 마지막 섹션 뒤의 패딩은 원본 파일처럼 64 정렬로 맞춘다
        pad = (-pos) % 64
        body += b"\0" * pad
        out += struct.pack("<480I", *offs)
        out += body
        return bytes(out)


# =================================================================== 편집: 아트메시 추가
def add_artmesh(m: "Moc", name: str, verts, uvs, indices, texture: int, part: int = 0, template: int = 83,
                opacity: float = 1.0, depth: float = 500.0, render: int = 4):
    """template(광고 사각형처럼 디포머·파라미터 바인딩이 없는 단순 메시)을 복제해 새 아트메시를 맨 위(그리기 순서 마지막)에 추가한다.
    verts: [(x,y)...] 모델 좌표, uvs: [(u,v)...] 텍스처 좌표(0~1), indices: 삼각형 인덱스 평탄 리스트.
    반환: 새 아트메시 번호."""
    C = m.col
    n = len(verts)
    assert len(uvs) == n and all(0 <= i < n for i in indices) and len(indices) % 3 == 0
    k = m.counts["ArtMesh"]
    # --- 가변 배열 끝에 데이터를 붙인다(기존 객체의 번호/오프셋은 그대로 유지된다)
    vstart = len(C("VertexCoord.v"))
    for x, y in verts: C("VertexCoord.v").extend([x, y])
    tstart = len(C("TexCoord.v"))
    for u, v in uvs: C("TexCoord.v").extend([u, v])
    istart = len(C("VertexIndex.v")); C("VertexIndex.v").extend(indices)
    # --- 색 배열(곱/스크린 색): 새 폼 1개당 1쌍
    ci = len(C("MultiplyColor.r"))
    for cl in ("MultiplyColor", "ScreenColor"):
        base = (1.0, 1.0, 1.0) if cl == "MultiplyColor" else (0.0, 0.0, 0.0)
        for ch, val in zip("rgb", base): C(f"{cl}.{ch}").append(val)
    # --- ArtMeshForm
    fi = len(C("ArtMeshForm.opacity"))
    C("ArtMeshForm.opacity").append(opacity); C("ArtMeshForm.depth").append(depth); C("ArtMeshForm.start").append(vstart)
    C("ArtMeshForm.mcolor").append(ci); C("ArtMeshForm.scolor").append(ci)
    # --- ArtMesh 본체: 템플릿의 모든 필드를 복사한 뒤 바뀌는 값만 덮어쓴다
    for sec, nm, fmt, cls in F:
        if cls == "ArtMesh":
            f = nm.split(".")[1]
            C(nm).append(C(nm)[template])
    def setf(f, v): C("ArtMesh." + f)[k] = v
    C("ArtMesh.id")[k] = name
    setf("pms", C("ArtMesh.pms")[template])        # 파라미터 바인딩 없음(템플릿과 동일)
    setf("forms_s", fi); setf("forms_c", 1)
    setf("part", part); setf("deformer", -1); setf("texture", texture); setf("render", render)
    setf("vcount", n); setf("tex_start", tstart); setf("idx_s", istart); setf("idx_c", len(indices))
    setf("clips_s", C("ArtMesh.clips_s")[template]); setf("clips_c", 0)
    setf("icolor", ci)
    # --- 개수 갱신
    m.counts["ArtMesh"] += 1; m.counts["ArtMeshForm"] += 1
    m.counts["VertexCoord"] += 2 * n; m.counts["TexCoord"] += 2 * n; m.counts["VertexIndex"] += len(indices)
    m.counts["MultiplyColor"] += 1; m.counts["ScreenColor"] += 1
    # --- 그리기 순서: DrawItem 한 칸 추가(맨 뒤 = 맨 위에 그려짐), DrawGroup 개수 갱신
    C("DrawItem.type").append(0); C("DrawItem.i_child").append(k); C("DrawItem.group").append(-1)
    m.counts["DrawItem"] += 1
    C("DrawGroup.items_c")[0] += 1; C("DrawGroup.total")[0] += 1
    return k


# =================================================================== 편집: 파라미터 추가 + 회전 디포머 분리
def add_param(m: "Moc", pid: str, pmin: float, pmax: float, pdefault: float, keys):
    """새 파라미터 1개와 그 파라미터 전용 ParamMap(키포인트 keys)을 만든다. 아직 어떤 디포머에도 연결되지 않는다.
    반환: (새 파라미터 번호, 새 ParamMap 번호)."""
    C = m.col
    n = len(keys)
    # --- 키포인트(파라미터 값이 이 지점들에서 폼이 정의됨)
    kp0 = len(C("Keypoint.v")); C("Keypoint.v").extend(keys); m.counts["Keypoint"] += n
    # --- ParamMap: 이 키포인트 구간을 가리킨다
    pm = len(C("ParamMap.kp_s")); C("ParamMap.kp_s").append(kp0); C("ParamMap.kp_c").append(n); m.counts["ParamMap"] += 1
    # --- Param: 기존 파라미터의 필드를 템플릿(마지막 것)으로 복사
    p = m.counts["Param"]
    tmpl = C("Param.id").index("Param13")
    for sec, nm, fmt, cls in F:
        if cls == "Param":
            C(nm).append(C(nm)[tmpl])
    C("Param.id")[p] = pid
    C("Param.min")[p] = pmin; C("Param.max")[p] = pmax; C("Param.default")[p] = pdefault
    C("Param.maps_s")[p] = pm; C("Param.maps_c")[p] = 1          # ParamMap 은 Param 번호 순서대로 이어져야 한다(아래 주의)
    C("Param.kp_s")[p] = kp0; C("Param.kp_c")[p] = n
    C("Param.blendshape")[p] = 0; C("Param.bmaps_s")[p] = 0; C("Param.bmaps_c")[p] = 0
    m.counts["Param"] += 1
    return p, pm


def make_bound_set(m: "Moc", pm: int) -> int:
    """ParamMap pm 하나만 참조하는 새 ParamMapSet 을 만든다. 반환: 새 ParamMapSet 번호."""
    C = m.col
    ref = len(C("ParamMapRef.map")); C("ParamMapRef.map").append(pm); m.counts["ParamMapRef"] += 1
    s = len(C("ParamMapSet.refs_s")); C("ParamMapSet.refs_s").append(ref); C("ParamMapSet.refs_c").append(1); m.counts["ParamMapSet"] += 1
    return s


# =================================================================== 편집: 회전 디포머 끼워 넣기(원본 구조는 그대로 두고 부모 자리에 삽입)
def insert_rot_deformer(m: "Moc", child_name: str, new_id: str, pms_set: int, key_angles, px=None, py=None):
    """child_name 회전/워프 디포머 '위'(부모 쪽)에 새 회전 디포머를 끼운다. 원본 디포머의 키폼·파라미터는 건드리지 않는다.
    key_angles: 새 파라미터 키포인트(3개)에 대응하는 각도(도). px,py: 회전 중심(부모 좌표계). 없으면 child 의 첫 폼 값을 쓴다.
    반환: 새 디포머 번호."""
    C = m.col
    did = C("Deformer.id")
    cd = did.index(child_name)
    parent = C("Deformer.parent")[cd]
    # 회전 중심 기본값: 자식이 회전 디포머면 그 첫 폼의 중심
    if px is None or py is None:
        assert C("Deformer.type")[cd] == 1, "중심을 직접 지정하세요"
        cr = C("Deformer.i_typed")[cd]; cf = C("RotDeformer.forms_s")[cr]
        px = C("RotForm.px")[cf] if px is None else px; py = C("RotForm.py")[cf] if py is None else py
    nk = len(key_angles)
    # --- 색 배열: 폼마다 1쌍
    def new_color():
        i = len(C("MultiplyColor.r"))
        for cl, base in (("MultiplyColor", (1.0, 1.0, 1.0)), ("ScreenColor", (0.0, 0.0, 0.0))):
            for ch, v in zip("rgb", base): C(f"{cl}.{ch}").append(v)
        m.counts["MultiplyColor"] += 1; m.counts["ScreenColor"] += 1
        return i
    # --- 색 번호는 [디포머 색, 그 디포머의 폼 색들...] 순서로 배정해야 한다(공식 검사가 요구하는 구조).
    dci = new_color()
    # --- RotForm nk 개
    f0 = len(C("RotForm.opacity"))
    for a in key_angles:
        ci = new_color()
        for nm, v in (("opacity", 1.0), ("angle", float(a)), ("px", px), ("py", py), ("scale", C("RotForm.scale")[C("RotDeformer.forms_s")[C("Deformer.i_typed")[cd]]] if C("Deformer.type")[cd] == 1 else 0.0),
                      ("flipx", 0), ("flipy", 0), ("mcolor", ci), ("scolor", ci)):
            C("RotForm." + nm).append(v)
    m.counts["RotForm"] += nk
    # --- RotDeformer
    r = m.counts["RotDeformer"]
    C("RotDeformer.pms").append(pms_set); C("RotDeformer.forms_s").append(f0); C("RotDeformer.forms_c").append(nk)
    C("RotDeformer.angle").append(0.0); C("RotDeformer.icolor").append(dci)
    m.counts["RotDeformer"] += 1
    # --- Deformer 본체(자식의 필드를 복사한 뒤 바꿀 것만 덮어쓴다)
    d = m.counts["Deformer"]
    for sec, nm, fmt, cls in F:
        if cls == "Deformer":
            C(nm).append(C(nm)[cd])
    C("Deformer.id")[d] = new_id
    C("Deformer.pms")[d] = pms_set; C("Deformer.parent")[d] = parent
    C("Deformer.type")[d] = 1; C("Deformer.i_typed")[d] = r
    m.counts["Deformer"] += 1
    # --- 자식의 부모를 새 디포머로 교체
    C("Deformer.parent")[cd] = d
    return d
