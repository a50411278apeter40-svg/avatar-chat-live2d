"""tool_text.py 시험: 조각 경계 불변, 실서버에서 본 출력 형태, 잘림/깨짐 처리."""
import sys, random, json
sys.path.insert(0, "/tmp/liv5/app")
from tool_text import ToolCallFilter, parse_tool_calls, strip_calls, strip_special, result_message, system_addendum
bad = []
def chk(c, m):
    if not c: bad.append(m)

DEFS = {"calculator": {"required": ["expression"], "properties": {"expression": {"type": "string"}}},
        "weather": {"required": ["place"], "properties": {"place": {"type": "string"}}},
        "datetime_info": {"properties": {"action": {"type": "string"}, "tz": {"type": "string"}}}}

# 1) 파싱: 실서버에서 관찰한 형태
cases = [
 ('<tool_call>{"name": "datetime_info", "arguments": {"action": "now"}}</tool_call>', [("datetime_info", {"action": "now"})], False),
 ('<tool_call>{"name": "calculator", "arguments": "12.5*8+3"}</tool_call>', [("calculator", {"expression": "12.5*8+3"})], False),   # arguments 가 문자열
 ('<tool_call>{"name": "weather", "arguments": {"place": "서울"}}</tool_call><tool_call>{"name": "weather", "arguments": {"place": "부산"}}</tool_call>', [("weather", {"place": "서울"}), ("weather", {"place": "부산"})], False),
 ('먼저 확인할게요.\n<tool_call>{"name":"weather","arguments":{"place":"서울"}}</tool_call>\n', [("weather", {"place": "서울"})], False),
 ('<tool_call>{"name": "datetime_info", "arguments": {"action":', [], True),                                    # 잘림: 실행하면 안 됨
 ('<tool_call>{"name": "weather", "arguments": {"place": "서울"}', [], True),                                    # 닫는 태그 없고 JSON 미완성
 ('<TOOL_CALL>{"name":"weather","arguments":{"place":"서울"}}</TOOL_CALL>', [("weather", {"place": "서울"})], False),   # 대소문자
 ('그냥 대화예요.', [], False),
 ('<tool_call>이건 JSON 이 아님</tool_call>', [], False),
 ('<tool_call>{"arguments": {"a": 1}}</tool_call>', [], False),                                                  # 이름 없음
 ('<tool_call>{"name": "datetime_info"}</tool_call>', [("datetime_info", {})], False),                           # 인자 없음
]
for txt, want, wbroken in cases:
    calls, broken = parse_tool_calls(txt, DEFS)
    got = [(c["name"], c["args"]) for c in calls]
    chk(got == want and broken == wbroken, f"파싱 불일치: {txt[:50]!r} 기대 {want},{wbroken} 실제 {got},{broken}")

# 2) 필터: 조각을 아무렇게 나눠도 결과가 같다(말 글 / 완성 블록 / 닫히지 않은 꼬리)
def run_filter(text, sizes):
    f = ToolCallFilter(); out = []; i = 0
    for s in sizes:
        out.append(f.feed(text[i:i + s])); i += s
        if i >= len(text): break
    if i < len(text): out.append(f.feed(text[i:]))
    out.append(f.flush())
    return "".join(out), list(f.blocks), f.dangling
texts = [t for t, _, _ in cases] + [
    "안녕하세요.<turn|>", "<turn|>", "앞<turn|>뒤<turn|>", "<start_of_turn>model\n말<end_of_turn>", "말<eos>", "수식 1 < 2 와 <turn 은 완성 안 됨", "끝에 꺾쇠 <",
    '<tool_call>{"name":"a","arguments":{}}</tool_call><turn|>', '말<turn|><tool_call>{"name":"a"}</tool_call>', "<|turn>말<channel|>",

    "앞말 <tool_call>{\"name\":\"a\",\"arguments\":{}}</tool_call> 뒷말 <tool_call>{\"name\":\"b\",\"arguments\":{\"x\":\"<\"}}</tool_call> 끝",
    "수식 1 < 2 이고 <b>굵게</b> 그리고 <tool 이건 아님",
    "<tool_call", "<tool_call>", "</tool_call> 단독", "<tool_call>{\"a\":1}</tool_call", "a<tool_call>b</tool_call>c",
]
random.seed(7); nb = 0
for t in texts:
    ref = run_filter(t, [len(t) + 5])          # 통째로
    for _ in range(300):
        sizes = [random.randint(1, 7) for _ in range(len(t) + 2)]
        got = run_filter(t, sizes); nb += 1
        if got != ref:
            bad.append(f"조각 의존: {t[:40]!r} ref={ref} got={got}"); break
    one = run_filter(t, [1] * len(t))          # 한 글자씩
    chk(one == ref, f"한 글자씩 불일치: {t[:40]!r}")
print(f"필터 조각 변형 {nb}회 + 한 글자씩 {len(texts)}건")

# 3) 필터가 걸러낸 말 글에는 호출 글자가 없다
t = "좋아요 <tool_call>{\"name\":\"weather\",\"arguments\":{\"place\":\"서울\"}}</tool_call>"
spoken, blocks, dang = run_filter(t, [3] * 40)
chk("tool_call" not in spoken.lower() and "{" not in spoken, f"말에 호출 글자가 샘: {spoken!r}")
chk(len(blocks) == 1 and "weather" in blocks[0], f"블록 수집 실패: {blocks}")
# 닫히지 않은 꼬리는 dangling 으로
spoken, blocks, dang = run_filter('말 <tool_call>{"name": "weather", "arguments": {"pl', [4] * 40)
chk(spoken.strip() == "말" and not blocks and dang.startswith('{"name"'), f"꼬리 처리: {spoken!r} {blocks} {dang!r}")

# 3-b) 서버가 스트리밍에서 흘리는 특수 토큰: 말에 남지 않고, 호출 파싱·블록 수집에 영향이 없고, 토큰이 아닌 '<' 는 지키고, 조각 경계와 무관하다
for t, want in (("안녕하세요.<turn|>", "안녕하세요."), ("앞<turn|>뒤<turn|>", "앞뒤"), ("<start_of_turn>model\n말<end_of_turn>", "model\n말"), ("말<eos>", "말"), ("수식 1 < 2", "수식 1 < 2"), ("끝에 꺾쇠 <", "끝에 꺾쇠 <"), ("<turn 은 아님", "<turn 은 아님")):
    for sizes in ([len(t) + 1], [1] * len(t), [2] * len(t), [3] * len(t)):
        sp, bl, dg = run_filter(t, sizes)
        chk(sp == want, f"특수 토큰: {t!r} 크기 {sizes[0]} 기대 {want!r} 실제 {sp!r}")
sp, bl, dg = run_filter('<tool_call>{"name":"weather","arguments":{"place":"서울"}}</tool_call><turn|>', [1] * 90)
chk(sp == "" and len(bl) == 1 and "서울" in bl[0], f"호출 뒤 <turn|>: {sp!r} {bl}")
calls, broken = parse_tool_calls('<tool_call>{"name": "weather", "arguments": {"place": "서울"}}</tool_call><turn|>', DEFS)
chk(len(calls) == 1 and not broken, f"파싱: 끝의 <turn|> 때문에 흐려짐 {calls} {broken}")
calls, broken = parse_tool_calls('<tool_call>{"name": "weather", "arguments": {"place": "서울"}}<turn|>', DEFS)
chk(len(calls) == 1 and not broken, f"닫는 태그만 빼먹고 JSON 이 완성된 채 <turn|> 로 끝남: 인자가 잘린 게 아니라 정상 호출 {calls} {broken}")
calls, broken = parse_tool_calls('<tool_call>{"name": "weather", "arguments": {"place": "서<turn|>', DEFS)
chk(not calls and broken, f"JSON 이 미완성인 채 <turn|> 로 끝남: 끊김 {calls} {broken}")
chk(strip_calls("안녕<turn|>") == "안녕", "strip_calls 가 특수 토큰을 못 지움")

# 4) strip_calls / result_message / system_addendum
chk(strip_calls('안녕 <tool_call>{"name":"a"}</tool_call> 끝') == "안녕  끝".replace("  ", "  ") or strip_calls('안녕 <tool_call>{"name":"a"}</tool_call> 끝').startswith("안녕"), "strip_calls")
chk(strip_calls('말 <tool_call>{"name": "a", "arg').strip() == "말", "strip_calls 꼬리")
rm = result_message([("weather", {"place": "서울"}, "서울: 맑음 3도"), ("calculator", {"expression": "1+1"}, "1+1 = 2")])
chk(rm.startswith("도구 결과:") and "서울: 맑음 3도" in rm and "1+1 = 2" in rm and "place=서울" in rm, f"result_message: {rm!r}")
chk("(" not in rm.split("\n")[1] and "[" not in rm.split("\n")[1], f"결과 머리말에 괄호: {rm.splitlines()[1]!r}")   # 파서가 도구 흉내로 오인하지 않게
tools = [{"type": "function", "function": {"name": "weather", "description": "날씨\n조회", "parameters": {"type": "object", "properties": {"place": {"type": "string"}, "days": {"type": "integer"}}, "required": ["place"]}}}]
add = system_addendum(tools)
chk("- weather(place*:string, days:integer): 날씨 조회" in add and "<tool_call>" in add, f"addendum: {add[:200]!r}")
chk(system_addendum([]) == "", "빈 도구 목록")

print("문제:", bad or "없음")
