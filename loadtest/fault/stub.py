"""외부 의존성 장애 주입용 가짜 서버 (#188). 표준 라이브러리만 쓴다.

앱의 Kakao 로그인(token-info, userinfo)과 AI 예산 서버(health, plan)가 이 서버를 바라보게 한다(docker-compose.yml).
장애는 관리 API 로 바꾼다. 모드는 서버 전체에 적용된다.
  POST /admin/mode?mode=ok|delay|error500|drop[&delay=초]   모드 설정 (delay: 응답 전에 이 시간만큼 잔다)
  POST /admin/reset                                        ok 로 되돌리고 통계도 지운다
  GET  /admin/stats                                        {mode, delay, calls, inflight, max_inflight}
모드: ok 즉시 응답 / delay 지연 후 정상 응답 / error500 즉시 500 / drop 응답 없이 연결을 끊는다.
inflight 는 앱이 이 서버에 동시에 걸어 둔 호출 수라서, 앱이 외부 호출을 얼마나 오래 붙잡는지 서버 쪽에서 본 값이다.

SMTP(포트 1025, 비밀번호 재설정 메일)도 같은 모드를 따른다: ok 정상 대화 / delay 인사말(220) 전에 잔다 /
error500 554 로 거절 / drop 연결을 바로 끊는다. STARTTLS·AUTH 는 광고하지 않는다(부하 테스트 프로필은 쓰지 않는다).
"""
import json
import os
import threading
import time
import zlib
import socketserver
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

LOCK = threading.Lock()
STATE = {"mode": "ok", "delay": 30.0, "calls": 0, "inflight": 0, "max_inflight": 0}
USERS = int(os.environ.get("STUB_USERS", "200"))  # 로그인 토큰을 이 수의 사용자로 접는다(가입 폭증 방지)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):  # 요청 로그는 남기지 않는다
        pass

    def _send(self, code, body, ctype="application/json"):
        data = body if isinstance(body, bytes) else (body if isinstance(body, str) else json.dumps(body)).encode()
        try:
            self.send_response(code)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
        except (BrokenPipeError, ConnectionResetError):
            pass  # 앱이 타임아웃으로 먼저 끊었다

    def _admin(self, url):
        q = parse_qs(url.query)
        with LOCK:
            if url.path == "/admin/mode":
                STATE["mode"] = q.get("mode", ["ok"])[0]
                if "delay" in q:
                    STATE["delay"] = float(q["delay"][0])
            elif url.path == "/admin/reset":
                STATE.update(mode="ok", calls=0, inflight=0, max_inflight=0)
            snap = {k: STATE[k] for k in ("mode", "delay", "calls", "inflight", "max_inflight")}
        self._send(200, snap)

    def _serve(self):
        url = urlparse(self.path)
        if url.path.startswith("/admin/"):
            return self._admin(url)
        with LOCK:
            STATE["calls"] += 1
            STATE["inflight"] += 1
            STATE["max_inflight"] = max(STATE["max_inflight"], STATE["inflight"])
            mode, delay = STATE["mode"], STATE["delay"]
        try:
            if mode == "drop":
                self.close_connection = True
                self.connection.close()
                return
            if mode == "error500":
                return self._send(500, {"error": "injected"})
            if mode == "delay":
                time.sleep(delay)
            self._respond(url)
        finally:
            with LOCK:
                STATE["inflight"] -= 1

    def _respond(self, url):
        if url.path == "/v1/user/access_token_info":
            return self._send(200, {"id": 1, "expires_in": 3600, "app_id": 0})
        if url.path == "/v2/user/me":
            auth = self.headers.get("Authorization", "")
            n = zlib.crc32(auth.encode()) % USERS
            return self._send(200, {"id": 9_000_000 + n, "kakao_account": {
                "email": f"fault-{n}@example.test", "is_email_verified": True, "is_email_valid": True,
                "profile": {"nickname": f"fault{n}"}}})
        if url.path == "/health":
            return self._send(200, "ok", "text/plain")
        if url.path == "/v1/plan":
            return self._send(200, {})
        return self._send(404, {"error": "not found"})

    do_GET = do_POST = _serve


class SmtpHandler(socketserver.StreamRequestHandler):
    """최소 SMTP 서버. 메일은 버린다."""

    def _w(self, line):
        self.wfile.write((line + "\r\n").encode())
        self.wfile.flush()

    def handle(self):
        with LOCK:
            STATE["calls"] += 1
            STATE["inflight"] += 1
            STATE["max_inflight"] = max(STATE["max_inflight"], STATE["inflight"])
            mode, delay = STATE["mode"], STATE["delay"]
        try:
            if mode == "drop":
                return
            if mode == "error500":
                return self._w("554 injected")
            if mode == "delay":
                time.sleep(delay)
            self._w("220 stub ESMTP")
            while True:
                raw = self.rfile.readline()
                if not raw:
                    return
                cmd = raw.decode(errors="replace").strip().upper()
                if cmd.startswith(("EHLO", "HELO")):
                    self._w("250 stub")
                elif cmd == "DATA":
                    self._w("354 end with .")
                    while True:
                        line = self.rfile.readline()
                        if not line or line in (b".\r\n", b".\n"):
                            break
                    self._w("250 queued")
                elif cmd.startswith("QUIT"):
                    return self._w("221 bye")
                else:
                    self._w("250 ok")
        except (BrokenPipeError, ConnectionResetError, OSError):
            pass  # 앱이 타임아웃으로 먼저 끊었다
        finally:
            with LOCK:
                STATE["inflight"] -= 1


class ThreadingSmtp(socketserver.ThreadingMixIn, socketserver.TCPServer):
    daemon_threads = True
    allow_reuse_address = True


if __name__ == "__main__":
    smtp = ThreadingSmtp(("0.0.0.0", int(os.environ.get("SMTP_PORT", "1025"))), SmtpHandler)
    threading.Thread(target=smtp.serve_forever, daemon=True).start()
    ThreadingHTTPServer(("0.0.0.0", int(os.environ.get("PORT", "8099"))), Handler).serve_forever()
