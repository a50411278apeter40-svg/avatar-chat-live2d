import sys; sys.path.insert(0, "/tmp/liv5/app")
from stream_parser import StreamParser, looks_like_reasoning
NAMES = ["datetime_info","google_search","weather","wikipedia","calculator","read_file","Python_REPL","avatar_gesture","arxiv","translate_text"]
def run(text, chunk=7):
    p = StreamParser(tool_names=NAMES); out = []
    for i in range(0, len(text), chunk): out += list(p.feed(text[i:i+chunk]))
    out += list(p.flush()); return [(s.kind, s.text) for s in out if s.text]
# (입력, 기대: 모든 문장이 'think' 인지 / 'say' 인지)
cases = [
 ("사용자 실제 사례", '현재 시간이 몇 시인지 묻는 질문이네요. 시간 정보를 확인해야겠어요. datetime_info 도구를 사용해서 현재 시간을 확인해야겠어요. datetime_info(action="now")', "mixed"),
 ("도구 호출 문법만", 'datetime_info(action="now")', "think"),
 ("계획+도구", "google_search 도구를 사용해서 검색해야겠어요.", "think"),
 ("정상 인사", "안녕하세요! 오늘은 날씨가 정말 좋네요.", "say"),
 ("weather 가 단어로만", "오늘 weather 가 좋아서 기분이 좋아요.", "say"),
 ("정상: 계산 얘기", "계산이 필요하면 말씀해 주세요. 도와드릴게요.", "say"),
 ("정상: 위키 언급", "위키피디아에서 본 적 있어요. 재미있었어요.", "say"),
 ("정상: 번역 얘기", "번역은 제가 잘해요. 영어로 말해 보세요.", "say"),
 ("호출 단어만(도구 없음)", "전화를 호출해야겠어요.", "say"),
 ("도구 이름 일부 단어", "calculators 는 많아요. 사용해서 써 봤어요.", "say"),
 ("정상: 도구 결과 설명", "지금은 오후 8시 30분이에요. 저녁 드셨어요?", "say"),
]
bad = 0
for name, text, want in cases:
    segs = run(text); kinds = {k for k, _ in segs}
    ok = (want == "think" and kinds == {"think"}) or (want == "say" and kinds == {"say"}) or (want == "mixed" and "think" in kinds and "say" in kinds)
    bad += (not ok)
    print(("통과" if ok else "실패"), name, "→", segs if not ok else [(k, t[:22]) for k, t in segs])
# 사용자 사례는 '묻는 질문이네요'(말로 남을 수 있음) + 나머지 추론은 생각이어야 한다
segs = run(cases[0][1]); say = [t for k, t in segs if k == "say"]; think = [t for k, t in segs if k == "think"]
print("\n사례 분리 → 말:", say, "| 생각:", think)
print("도구 호출 글이 말로 남았나?", any("datetime_info" in t for t in say))
# 청크 크기와 무관한지(스트리밍 경계)
base = run(cases[0][1], 1000)
same = all(run(cases[0][1], n) == base for n in (1, 2, 3, 5, 11, 40))
print("스트리밍 조각 크기 1~40 에서 같은 결과:", same)
print("실패", bad)
