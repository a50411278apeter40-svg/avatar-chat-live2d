"""OpenAI 형식 가짜 서버: 받은 요청을 /tmp/oa/last_req.json 에 저장하고, 시나리오에 따라 표준 스트림을 돌려준다."""
import json, sys, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
LOG = "/tmp/oa/reqs.jsonl"

def sse(obj): return ("data: " + json.dumps(obj, ensure_ascii=False) + "\n\n").encode()
def chunk(delta, fin=None): return {"id": "c1", "object": "chat.completion.chunk", "created": 1, "model": "google/gemma-4-E4B-it", "choices": [{"index": 0, "delta": delta, "finish_reason": fin}]}

class H(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def do_GET(self):
        if self.path.endswith("/models"):
            b = json.dumps({"object": "list", "data": [{"id": "google/gemma-4-E4B-it", "object": "model"}]}).encode()
            self.send_response(200); self.send_header("Content-Type", "application/json"); self.end_headers(); self.wfile.write(b)
        else: self.send_response(404); self.end_headers()
    def do_POST(self):
        n = int(self.headers.get("Content-Length", 0)); body = json.loads(self.rfile.read(n) or b"{}")
        open(LOG, "a", encoding="utf-8").write(json.dumps({"auth": self.headers.get("Authorization"), "path": self.path, "body": body}, ensure_ascii=False) + "\n")
        msgs = body.get("messages", []); last = msgs[-1] if msgs else {}
        if "DELAY_MODE" in json.dumps(msgs, ensure_ascii=False): time.sleep(2.0)       # 시험용: GPU 가 늦게 응답하는 상황 흉내
        text = json.dumps(last, ensure_ascii=False)
        mode = "error" if "ERR_MODE" in text else ("tool" if (body.get("tools") and last.get("role") == "user" and "도구써" in text) else "text")
        if mode == "error":
            b = json.dumps({"detail": "The requested GPU duration (450s) is larger than the maximum allowed."}).encode()
            self.send_response(500); self.send_header("Content-Type", "application/json"); self.end_headers(); self.wfile.write(b); return
        if not body.get("stream"):
            msg = {"role": "assistant", "content": "[expr:happy]안녕하세요!"}
            b = json.dumps({"id": "c", "object": "chat.completion", "choices": [{"index": 0, "message": msg, "finish_reason": "stop"}]}).encode()
            self.send_response(200); self.send_header("Content-Type", "application/json"); self.end_headers(); self.wfile.write(b); return
        self.send_response(200); self.send_header("Content-Type", "text/event-stream"); self.end_headers()
        w = self.wfile
        w.write(sse(chunk({"role": "assistant"}))); w.flush()
        last_user = next((m for m in reversed(msgs) if m.get("role") == "user"), {})
        reason = "REASON_MODE" in json.dumps(last_user, ensure_ascii=False)               # 가장 최근 사용자 질문만 본다(이전 대화 기록은 무시)
        # 마지막 사용자 메시지 뒤에 도구 결과가 있는가
        idx = max((i for i, m in enumerate(msgs) if m.get("role") == "user"), default=-1)
        has_tool_result = any(m.get("role") == "tool" for m in msgs[idx + 1:])
        if "FORCE_MODE" in json.dumps(last_user, ensure_ascii=False) and body.get("tools"):
            # tool_choice 로 도구가 지정된 요청이면 실제로 호출하고, 지정이 없으면 도구 없이 시간을 지어낸다(실제 서버 모델의 문제 재현)
            tc = body.get("tool_choice")
            open("/tmp/oa/last_tool_choice.json", "w", encoding="utf-8").write(json.dumps(tc, ensure_ascii=False))
            if has_tool_result:
                for t in ["지금은 ", "오후 3시예요."]:
                    w.write(sse(chunk({"content": t}))); w.flush()
                w.write(sse(chunk({}, "stop"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
            if isinstance(tc, dict) and tc.get("function", {}).get("name"):
                nm = tc["function"]["name"]
                w.write(sse(chunk({"tool_calls": [{"index": 0, "id": "call_force", "type": "function", "function": {"name": nm, "arguments": '{"action": "now"}'}}]})))
                w.write(sse(chunk({}, "tool_calls"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
            for t in ["지금은 ", "오후 2시 30분이에요. (지어낸 시간)"]:
                w.write(sse(chunk({"content": t}))); w.flush()
            w.write(sse(chunk({}, "stop"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
        if "MISSING_MODE" in json.dumps(last_user, ensure_ascii=False) and body.get("tools"):
            # 모델이 목록에 없을 수도 있는 도구(read_file)를 부른다. 서버가 받은 도구 목록에 read_file 이 없으면 그래도 호출한다(필요한 도구가 빠졌던 상황)
            names = [t["function"]["name"] for t in body["tools"]]
            if has_tool_result:
                for t in ["파일을 읽었어요."]:
                    w.write(sse(chunk({"content": t}))); w.flush()
                w.write(sse(chunk({}, "stop"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
            w.write(sse(chunk({"tool_calls": [{"index": 0, "id": "call_miss", "type": "function", "function": {"name": "read_file", "arguments": '{"file_path": "a.txt"}'}}]})))
            w.write(sse(chunk({}, "tool_calls"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
        lu = json.dumps(last_user, ensure_ascii=False)
        if "TXT_" in json.dumps(msgs, ensure_ascii=False):
            # 새 프로토콜(글 속 <tool_call>): 서버로 tools 를 보내면 안 되고, 시스템 프롬프트에 도구 목록과 호출 규칙이 있어야 하며, 호출 결과는 role:tool 이 아니라 user 메시지('도구 결과:')로 온다.
            # 이 모드는 실서버 모델처럼 그 규칙이 지켜졌을 때만 호출을 낸다(어기면 실서버처럼 빈 응답).
            sys_txt = "".join(str(m.get("content")) for m in msgs if m.get("role") == "system")
            proto_ok = (not body.get("tools")) and "<tool_call>" in sys_txt and "- datetime_info(" in sys_txt and not any(m.get("role") == "tool" for m in msgs) \
                and not any(m.get("tool_calls") for m in msgs)
            def say(t):
                for i in range(0, len(t), 3): w.write(sse(chunk({"content": t[i:i + 3]}))); w.flush()
                w.write(sse(chunk({}, "stop"))); w.write(b"data: [DONE]\n\n"); w.flush()
            def tc(*calls, lead=""):
                t = lead + "".join('<tool_call>' + json.dumps({"name": n, "arguments": a}, ensure_ascii=False) + '</tool_call>' for n, a in calls)
                for i in range(0, len(t), 4): w.write(sse(chunk({"content": t[i:i + 4]}))); w.flush()
                w.write(sse(chunk({}, "stop"))); w.write(b"data: [DONE]\n\n"); w.flush()
            if not proto_ok:
                w.write(sse(chunk({}, "stop"))); w.write(b"data: [DONE]\n\n"); w.flush(); return       # 실서버처럼 빈 응답
            last = str(msgs[-1].get("content"))
            users = [m for m in msgs if m.get("role") == "user"]
            results = [str(m.get("content")) for m in users if str(m.get("content")).startswith("도구 결과:")]
            q = next((str(m.get("content")) for m in users if "TXT_" in str(m.get("content"))), "")
            step = len(results)
            if "TXT_TIME" in q:
                if step == 0: tc(("datetime_info", {"action": "now"}), lead="")
                else: say("지금은 " + results[-1].split("\n")[-1][:30] + " 이에요.")
            elif "TXT_CHAIN" in q:              # 날씨 → 파일 저장(결과를 보고 다음 호출) → 최종
                if step == 0: tc(("weather", {"place": "서울"}))
                elif step == 1: tc(("text_stats", {"text": results[-1].split("\n")[-1]}))
                else: say("두 단계를 마쳤어요: " + results[0].split("\n")[-1][:20])
            elif "TXT_PAR" in q:                # 동시 2개
                if step == 0: tc(("text_stats", {"text": "서울"}), ("text_stats", {"text": "부산"}))
                else:
                    ok = ("서울" in results[-1]) and ("부산" in results[-1]) and results[-1].index("서울") < results[-1].index("부산")
                    say("둘 다 확인했어요." if ok else "결과가 뒤섞였어요.")
            elif "TXT_STR" in q:                # arguments 가 문자열(실서버에서 본 형태)
                if step == 0: w.write(sse(chunk({"content": '<tool_call>{"name": "calculator", "arguments": "12.5*8+3"}</tool_call>'}))); w.write(sse(chunk({}, "stop"))); w.write(b"data: [DONE]\n\n"); w.flush()
                else: say("계산 결과 " + results[-1].split("\n")[-1][:20])
            elif "TXT_CUT" in q:                # 토큰 한도로 호출이 끊김(닫는 태그 없음)
                w.write(sse(chunk({"content": '<tool_call>{"name": "write_file", "arguments": {"file_path": "a.txt", "content": "긴 내'}))); w.write(sse(chunk({}, "length"))); w.write(b"data: [DONE]\n\n"); w.flush()
            elif "TXT_LEAD" in q:               # 호출 앞에 군말
                if step == 0: tc(("datetime_info", {"action": "now"}), lead="확인해 볼게요. ")
                else: say("확인했어요.")
            elif "TXT_IGNORE" in q:             # 모델이 지시를 무시하고 '써야겠다'는 생각만 함(실서버에서 본 증상). 앱은 대신 실행·재요청을 하면 안 된다
                say("[think:datetime_info 를 now 로 써야겠다.]")
            elif "TXT_NUDGE" in q:              # 마지막 사용자 메시지 끝의 '직접 호출' 지시가 있을 때만 호출한다(지시의 효과)
                if step == 0 and "도구를 직접 호출해서" in last: tc(("datetime_info", {"action": "now"}))
                elif step == 0: say("[think:datetime_info 를 써야겠다.]")
                else: say("지금은 " + results[-1].split("\n")[-1][:30] + " 이에요.")
            elif "TXT_REASON" in q:             # 호출 앞에 평문 추론(말로 새면 안 된다)
                if step == 0: tc(("datetime_info", {"action": "now"}), lead="현재 시간을 물었으니 datetime_info 도구를 써서 확인해야겠어요. ")
                else: say("지금은 " + results[-1].split("\n")[-1][:30] + " 이에요.")
            elif "TXT_RC" in q:                 # 서버가 reasoning_content 로 추론을 분리해 보냄
                if step == 0:
                    w.write(sse(chunk({"reasoning_content": "시각을 물었으니 datetime_info 를 써야 한다."}))); w.flush()
                    tc(("datetime_info", {"action": "now"}))
                else: say("지금은 " + results[-1].split("\n")[-1][:30] + " 이에요.")
            elif "TXT_FOLLOW" in q:             # 같은 대화의 후속 질문: 질문마다 도구를 새로 부른다(이전 턴의 호출·결과가 기록에 섞여 있어도)
                nth = len([u for u in users if "TXT_FOLLOW" in str(u.get("content"))])
                after = [m for m in users if "TXT_FOLLOW" in str(m.get("content"))][-1]
                idx2 = msgs.index(after)
                res_now = [str(m.get("content")) for m in msgs[idx2 + 1:] if m.get("role") == "user" and str(m.get("content")).startswith("도구 결과:")]
                if not res_now: tc(("datetime_info", {"action": "now"}) if nth % 2 == 1 else ("calculator", {"expression": "2+2"}))
                else: say(f"{nth}번째 답: " + res_now[-1].split("\n")[-1][:20])
            elif "TXT_THINKCALL" in q:          # 새 프롬프트가 가르치는 형태: [think:한국어 추론] 바로 뒤에 <tool_call>. 생각은 풍선, 호출은 실행, 말로는 안 샌다
                if step == 0: tc(("datetime_info", {"action": "now"}), lead="[think:현재 시각은 내가 모르니 datetime_info 로 확인해야 한다]")
                elif step == 1: tc(("calculator", {"expression": "1+1"}), lead="[think:시각을 알았으니 계산도 해 보자]")
                else: say("[think:충분하다][expr:happy]지금은 " + results[0].split("\n")[-1][:16] + " 이고 계산은 2예요.")
            elif "TXT_NONE" in q:               # 도구가 필요 없는 대화
                say("안녕하세요! 반가워요.")
            elif "TXT_UNKNOWN" in q:            # 없는 도구
                if step == 0: tc(("get_current_time", {}))
                elif step == 1 and "사용할 수 있는" in results[-1]: tc(("datetime_info", {"action": "now"}))      # 목록 안내를 보고 실제 도구로 고쳐 부른다
                elif step >= 2 and "2026" in results[-1]: say("확인했어요.")
                else: say("실패했어요.")
            else:
                say("TXT 시나리오 없음")
            return
        if "NUDGE_MODE" in lu and body.get("tools"):
            # 마지막 사용자 메시지 끝의 '도구를 직접 호출하세요' 지시를 보면 도구를 부르고, 없으면 생각만 한다(지시의 효과를 본다). 도구 결과가 오면 값을 말한다.
            if has_tool_result:
                res = [m for m in msgs if m.get("role") == "tool"][-1].get("content", "")
                w.write(sse(chunk({"content": "지금은 " + str(res).split("\n")[-1][:40] + " 이에요."}))); w.write(sse(chunk({}, "stop"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
            if "도구를 직접 호출해서" in lu:
                w.write(sse(chunk({"tool_calls": [{"index": 0, "id": "call_nd", "type": "function", "function": {"name": "datetime_info", "arguments": '{"action": "now"}'}}]})))
                w.write(sse(chunk({}, "tool_calls"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
            w.write(sse(chunk({"content": "[think:datetime_info 를 써야겠다.]"}))); w.write(sse(chunk({}, "stop"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
        if "SRV_PARALLEL" in lu and body.get("tools"):
            # 서버가 도구를 동시에 둘 부른다(서울·부산 날씨 흉내: 같은 도구 다른 인자). 결과가 오면 두 값을 구분해 답한다
            if has_tool_result:
                res = [str(m.get("content")) for m in msgs if m.get("role") == "tool"]
                ok = len(res) == 2 and "서울" in res[0] and "부산" in res[1]
                w.write(sse(chunk({"content": "둘 다 확인했어요." if ok else "결과가 뒤섞였어요."}))); w.write(sse(chunk({}, "stop"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
            w.write(sse(chunk({"tool_calls": [
                {"index": 0, "id": "p1", "type": "function", "function": {"name": "text_stats", "arguments": '{"text": "서울"}'}},
                {"index": 1, "id": "p2", "type": "function", "function": {"name": "text_stats", "arguments": '{"text": "부산"}'}}]})))
            w.write(sse(chunk({}, "tool_calls"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
        if "SRV_REASON" in lu and body.get("tools"):
            # 실제 서버 형태: 추론은 delta.reasoning_content 로, 답은 content 로 온다
            if has_tool_result:
                w.write(sse(chunk({"content": "지금은 오후예요."}))); w.write(sse(chunk({}, "stop"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
            w.write(sse(chunk({"reasoning_content": "현재 시간을 물었으니 datetime_info 도구를 써야 한다."})))
            w.write(sse(chunk({"tool_calls": [{"index": 0, "id": "call_r1", "type": "function", "function": {"name": "datetime_info", "arguments": '{"action": "now"}'}}]})))
            w.write(sse(chunk({}, "tool_calls"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
        if "SRV_INPUT" in lu and body.get("tools"):
            # 서버가 모델의 평문 인자를 {"input": "..."} 로 감싸 보낸다(normalize_arguments)
            if has_tool_result:
                w.write(sse(chunk({"content": "계산했어요."}))); w.write(sse(chunk({}, "stop"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
            w.write(sse(chunk({"tool_calls": [{"index": 0, "id": "call_i1", "type": "function", "function": {"name": "calculator", "arguments": '{"input": "2+3*4"}'}}]})))
            w.write(sse(chunk({}, "tool_calls"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
        if "SRV_NOTOOL" in lu and body.get("tools"):
            # 없는 도구 이름을 부른다. 안내 결과를 받으면 실제 도구로 고쳐 부른다
            if has_tool_result:
                res = [m for m in msgs if m.get("role") == "tool"][-1].get("content", "")
                names = [t["function"]["name"] for t in body["tools"]]
                if "datetime_info" in res or "사용할 수 있는" in res:
                    nres = len([m for m in msgs if m.get("role") == "tool"])
                    if nres == 1:
                        w.write(sse(chunk({"tool_calls": [{"index": 0, "id": "call_n2", "type": "function", "function": {"name": "datetime_info", "arguments": '{"action": "now"}'}}]})))
                        w.write(sse(chunk({}, "tool_calls"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
                w.write(sse(chunk({"content": "시간을 확인했어요."}))); w.write(sse(chunk({}, "stop"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
            w.write(sse(chunk({"tool_calls": [{"index": 0, "id": "call_n1", "type": "function", "function": {"name": "get_current_time", "arguments": '{}'}}]})))
            w.write(sse(chunk({}, "tool_calls"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
        if "SRV_LENGTH" in lu and body.get("tools"):
            # 토큰 한도에 걸려 잘린 응답: finish_reason=length, 인자 JSON 이 중간에 끊김
            w.write(sse(chunk({"tool_calls": [{"index": 0, "id": "call_l1", "type": "function", "function": {"name": "write_file", "arguments": '{"file_path": "a.txt", "content": "긴 내용이'}}]})))
            w.write(sse(chunk({}, "length"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
        if any("IGNORE_MODE" in json.dumps(m, ensure_ascii=False) for m in msgs if m.get("role") == "user") and body.get("tools"):
            # 사용자 스크린샷 재현: tool_choice 로 도구를 지정해도 모델이 무시하고 '~해야겠다'는 생각만 한다. 도구 결과가 오면 정상 답.
            if has_tool_result:
                res = [m for m in msgs if m.get("role") == "tool"][-1].get("content", "")
                val = str(res).split("\n")[-1][:40]      # 앱이 결과 앞에 붙이는 '다음은 ... 실행한 결과예요.' 줄은 빼고 값만 말한다(실제 모델처럼)
                w.write(sse(chunk({"content": "지금은 " + val + " 이에요."}))); w.write(sse(chunk({}, "stop"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
            w.write(sse(chunk({"content": "[think:현재 시간을 알려달라는 요청이니 datetime_info 도구를 'now' 액션으로 사용해야겠다.]"}))); w.write(sse(chunk({}, "stop"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
        if any("PLAN_MODE" in json.dumps(m, ensure_ascii=False) for m in msgs if m.get("role") == "user") and body.get("tools"):
            # 사용자가 본 상황: 모델이 '~해야겠어요'라고 생각만 하고 도구를 안 부른다. tool_choice 로 도구가 지정(또는 required)되면 그때는 실제로 부른다.
            tc = body.get("tool_choice")
            forced = tc if isinstance(tc, str) and tc == "required" else (tc.get("function", {}).get("name") if isinstance(tc, dict) else None)
            names = [t["function"]["name"] for t in body["tools"]]
            if has_tool_result:
                w.write(sse(chunk({"content": "네이버를 열었어요."}))); w.write(sse(chunk({}, "stop"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
            if forced:
                target = forced if forced in names else ("navigate_browser" if "navigate_browser" in names else names[0])
                w.write(sse(chunk({"tool_calls": [{"index": 0, "id": "call_p", "type": "function", "function": {"name": target, "arguments": '{"url": "https://www.naver.com"}'}}]})))
                w.write(sse(chunk({}, "tool_calls"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
            think_txt = "[think:도구를 써서 열어야겠어요.]" if "NONAME" in json.dumps(msgs, ensure_ascii=False) else "[think:네이버를 열어야겠어요. navigate_browser 도구로 열어야겠어요.]"
            w.write(sse(chunk({"content": think_txt}))); w.write(sse(chunk({}, "stop"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
        if any("FOLLOW_MODE" in json.dumps(m, ensure_ascii=False) for m in msgs if m.get("role") == "user") and body.get("tools"):
            # 사진의 상황 재현: 서버로 간 도구 목록에 navigate_browser 가 있으면 실제로 호출하고, 없으면 호출 형식으로 낼 수 없어 글로만 쓴다.
            names = [t["function"]["name"] for t in body["tools"]]
            if has_tool_result:
                for t in ["네이버를 열었어요."]:
                    w.write(sse(chunk({"content": t}))); w.flush()
                w.write(sse(chunk({}, "stop"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
            if "navigate_browser" in names:
                w.write(sse(chunk({"tool_calls": [{"index": 0, "id": "call_nav", "type": "function", "function": {"name": "navigate_browser", "arguments": '{"url": "https://www.naver.com"}'}}]})))
                w.write(sse(chunk({}, "tool_calls"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
            w.write(sse(chunk({"content": "navigate_browser(url='https://www.naver.com')"}))); w.write(sse(chunk({}, "stop"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
        fake_mode = any("FAKE_MODE" in json.dumps(m, ensure_ascii=False) for m in msgs if m.get("role") == "user")
        if fake_mode and body.get("tools"):
            # 도구를 글로만 흉내 낸다. '실제 도구 호출 기능으로 부르세요' 교정 메시지를 받으면 그때 실제로 호출하고, 결과를 받으면 최종 답.
            corrected = any("실제로는 부르지" in json.dumps(m, ensure_ascii=False) or "실제 도구는 부르지" in json.dumps(m, ensure_ascii=False) for m in msgs if m.get("role") == "user")
            got_result = any(m.get("role") == "tool" for m in msgs)
            always_fake = any("ALWAYS_FAKE" in json.dumps(m, ensure_ascii=False) for m in msgs if m.get("role") == "user")
            if got_result:
                for t in ["계산해 보니 ", "답은 둘이에요."]:
                    w.write(sse(chunk({"content": t}))); w.flush()
                w.write(sse(chunk({}, "stop"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
            if corrected and not always_fake:
                w.write(sse(chunk({"content": "알겠어요. 실제로 계산 도구를 부를게요."})))
                w.write(sse(chunk({"tool_calls": [{"index": 0, "id": "call_f1", "type": "function", "function": {"name": "calculator", "arguments": '{"expression": "1+1"}'}}]})))
                w.write(sse(chunk({}, "tool_calls"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
            fake_text = "[calculator(expression=\"1+1\")]" if "BRACKET" in json.dumps(last_user, ensure_ascii=False) else "(행동) calculator(1+1)"
            w.write(sse(chunk({"content": fake_text}))); w.write(sse(chunk({}, "stop"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
        if "CHAIN_MODE" in json.dumps(last_user, ensure_ascii=False) and body.get("tools"):
            # 연쇄: 마지막 사용자 질문 뒤에 쌓인 도구 결과 수 n 에 따라 추론+도구를 이어 간다(0:날짜, 1:계산 두 개 동시, 2:날씨 한 개, 3: 최종 답)
            n = sum(1 for m in msgs[idx + 1:] if m.get("role") == "tool") if 'idx' in dir() else 0
            steps = [("시간을 먼저 알아야겠어요. datetime_info 로 확인해 볼게요.", [("datetime_info", {"action": "now"})]),
                     ("이제 계산을 두 개 한꺼번에 해야겠어요.", [("calculator", {"expression": "1+1"}), ("calculator", {"expression": "2*3"})]),
                     ("마지막으로 날씨를 확인해야겠어요.", [("calculator", {"expression": "10-4"})])]
            if n == 0: k = 0
            elif n == 1: k = 1
            elif n == 3: k = 2
            else: k = 3
            if k < 3:
                txt, calls = steps[k]
                w.write(sse(chunk({"content": txt})))
                for ci, (nm, ar) in enumerate(calls):
                    w.write(sse(chunk({"tool_calls": [{"index": ci, "id": f"call_{k}_{ci}", "type": "function", "function": {"name": nm, "arguments": json.dumps(ar)}}]})))
                w.write(sse(chunk({}, "tool_calls"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
            for t in ["모든 확인이 ", "끝났어요. ", "답은 여섯이에요."]:
                w.write(sse(chunk({"content": t}))); w.flush()
            w.write(sse(chunk({}, "stop"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
        if reason and not has_tool_result and body.get("tools"):
            # 사용자 사례 재현: [think:] 태그 없이 평문으로 추론 + 도구 호출 문법까지 글로 쓰고, 같은 응답에 tool_calls 를 함께 보낸다
            reasoning = '현재 시간이 몇 시인지 묻는 질문이네요. 시간 정보를 확인해야겠어요. datetime_info 도구를 사용해서 현재 시간을 확인해야겠어요. datetime_info(action="now")'
            for i in range(0, len(reasoning), 9):
                w.write(sse(chunk({"content": reasoning[i:i+9]}))); w.flush()
            w.write(sse(chunk({"tool_calls": [{"index": 0, "id": "call_r1", "type": "function", "function": {"name": "datetime_info", "arguments": '{"action": "now"}'}}]})))
            w.write(sse(chunk({}, "tool_calls"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
        if reason and has_tool_result:
            for t in ["지금은 ", "오후 8시 30분이에요. ", "저녁 드셨어요?"]:
                w.write(sse(chunk({"content": t}))); w.flush()
            w.write(sse(chunk({}, "stop"))); w.write(b"data: [DONE]\n\n"); w.flush(); return
        if mode == "tool":
            w.write(sse(chunk({"tool_calls": [{"index": 0, "id": "call_1", "type": "function", "function": {"name": "avatar_gesture", "arguments": ""}}]})))
            for part in ['{"na', 'me": "wa', 've"}']:
                w.write(sse(chunk({"tool_calls": [{"index": 0, "function": {"arguments": part}}]}))); w.flush(); time.sleep(0.02)
            w.write(sse(chunk({}, "tool_calls")))
        else:
            slow = "SLOW_MODE" in json.dumps(last_user, ensure_ascii=False)
            for t in ["[expr:happy]", "안녕", "하세요! ", "저는 ", "아바타예요. ", "만나서 ", "반가워요. ", "오늘은 ", "뭐 하고 ", "싶으세요?"]:
                w.write(sse(chunk({"content": t}))); w.flush(); time.sleep(0.4 if slow else 0.02)
            w.write(sse(chunk({}, "stop")))
        w.write(b"data: [DONE]\n\n"); w.flush()

if __name__ == "__main__":
    open(LOG, "w").close()
    ThreadingHTTPServer(("127.0.0.1", int(sys.argv[1]) if len(sys.argv) > 1 else 8765), H).serve_forever()
