import json, sys, time, urllib.request
URL="https://peterpeter8585-ai-workflow.hf.space/v1/chat/completions"
def call(messages, tools=None, tool_choice=None, think=False, max_tokens=500, extra=None):
    body={"model":"google/gemma-4-E4B-it","messages":messages,"stream":False,"max_tokens":max_tokens,"temperature":0.9}
    if tools: body["tools"]=tools
    if tool_choice: body["tool_choice"]=tool_choice
    body["chat_template_kwargs"]={"enable_thinking":think}
    if extra: body.update(extra)
    req=urllib.request.Request(URL,data=json.dumps(body).encode(),headers={"Authorization":"Bearer 1234","Content-Type":"application/json"})
    t=time.time()
    try:
        d=json.load(urllib.request.urlopen(req,timeout=150)); m=d["choices"][0]["message"]
        calls=[(c["function"]["name"],c["function"]["arguments"]) for c in (m.get("tool_calls") or [])]
        return {"calls":calls,"content":(m.get("content") or ""),"reasoning":(m.get("reasoning_content") or ""),"s":round(time.time()-t,1)}
    except Exception as e:
        return {"error":str(e)[:150],"s":round(time.time()-t,1)}
def show(label,r):
    if "error" in r: print(f"{label:34s} 오류 {r['error']}"); return
    print(f"{label:34s} 호출={r['calls'] or '-'} | 글={r['content'][:60]!r} | 추론={r['reasoning'][:50]!r} | {r['s']}s")
DT={"type":"function","function":{"name":"datetime_info","description":"날짜·시간을 다룬다. action='now'(지금 시각).","parameters":{"type":"object","properties":{"action":{"type":"string","description":"now, weekday, add, diff, dday"},"tz":{"type":"string","description":"시간대"}}}}}
