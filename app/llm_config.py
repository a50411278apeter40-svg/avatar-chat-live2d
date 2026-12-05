"""AI 서버 설정(한 곳). OpenAI API 형식 서버로만 요청한다. 키는 내장(노출돼도 무관한 공용 키)이라 사용자가 입력하지 않는다."""
import os

BASE_URL = os.environ.get("AVATAR_LLM_BASE_URL", "https://peterpeter8585-ai-workflow.hf.space/v1")
API_KEY = os.environ.get("AVATAR_LLM_API_KEY", "1234")
MODEL = os.environ.get("AVATAR_LLM_MODEL", "google/gemma-4-E4B-it")
TIMEOUT = 300          # 서버가 GPU 를 깨우는 동안 첫 응답이 늦을 수 있다
MAX_RETRIES = 0         # 서버 오류(GPU 한도 등)는 같은 요청을 다시 보내도 같아서 자동 재시도하지 않는다(사용자가 7초씩 기다리게 되므로). 재시도는 앱이 상황을 보고 직접 한다


def explain_error(e: BaseException) -> str:
    """AI 서버 오류를 사용자가 이해할 한국어 한 줄로 바꾼다(영어 예외 이름을 그대로 보여 주지 않는다)."""
    name = type(e).__name__
    raw = str(e)
    low = raw.lower()
    body = getattr(e, "body", None)
    detail = ""
    if isinstance(body, dict):
        detail = str(body.get("detail") or body.get("message") or (body.get("error") or {}).get("message") or "")
    text = (detail or raw)
    tl = text.lower()
    code = getattr(e, "status_code", None)
    if "gpu duration" in tl or "zerogpu" in tl or "quota" in tl and "gpu" in tl:
        return "AI 서버의 무료 GPU 사용 한도에 걸렸어요. 서버 관리자가 한도를 풀거나 잠시 뒤에 다시 시도해야 해요."
    if "timeout" in name.lower() or "timed out" in low or "timeout" in low:
        return "AI 서버 응답이 너무 오래 걸려요. 서버가 깨어나는 중일 수 있으니 잠시 뒤에 다시 말해 주세요."
    if "connection" in name.lower() or "connect" in low or "name or service" in low or "getaddrinfo" in low:
        return "AI 서버에 연결하지 못했어요. 인터넷 연결을 확인해 주세요."
    if code == 401 or code == 403 or "unauthorized" in tl or "invalid api key" in tl:
        return "AI 서버가 내장 키를 받아 주지 않아요(인증 오류)."
    if code == 404 or "model" in tl and ("not found" in tl or "does not exist" in tl):
        return "AI 서버에 요청한 모델이 없어요."
    if code == 429 or "rate limit" in tl:
        return "AI 서버 요청이 너무 많아요. 잠시 뒤에 다시 시도해 주세요."
    if code and code >= 500:
        return f"AI 서버가 오류를 냈어요({code}). 잠시 뒤에 다시 시도해 주세요." + (f" ({detail[:80]})" if detail else "")
    return f"AI 서버 오류: {name}: {text[:100]}"
