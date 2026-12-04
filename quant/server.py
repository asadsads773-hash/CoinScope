"""Internal, bounded HTTP bridge. No arbitrary strategy/code execution."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import logging
from threading import BoundedSemaphore

from runner import InputError, engine_info, run_backtest, templates
from live import LiveRegistry
from research import run_research
from robustness import run_robustness
from candidate_workbench import compare as run_candidates
from factor_scan import scan as run_factor_scan
from btc_breakout_events import from_project_history
from public_sources import collect_public_source, PublicSourceError

BUSY = BoundedSemaphore(1)
MAX_BODY = 2 * 1024 * 1024
LIVE = LiveRegistry()


class QuantHttpServer(ThreadingHTTPServer):
    request_queue_size = 64

    def __init__(self, address, handler, max_connections=32):
        self.connections = BoundedSemaphore(max_connections)
        super().__init__(address, handler)

    def process_request(self, request, address):
        if not self.connections.acquire(blocking=False):
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, address)
        except BaseException:
            self.connections.release()
            raise

    def process_request_thread(self, request, address):
        try:
            super().process_request_thread(request, address)
        finally:
            self.connections.release()


class Handler(BaseHTTPRequestHandler):
    # Close a connection when the peer stops sending or receiving data. This
    # socket timeout does not interrupt strategy computation.
    timeout = 5

    def reply(self, status, value):
        data = json.dumps(value, ensure_ascii=False, allow_nan=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        if self.path == "/health":
            self.reply(200, {"status": "UP", "engine": engine_info()})
        elif self.path == "/templates":
            self.reply(200, templates())
        elif self.path.startswith("/public-market-source/"):
            try:
                self.reply(200, collect_public_source(self.path.removeprefix("/public-market-source/")))
            except KeyError:
                self.reply(404, {"detail": "公开数据来源不存在。"})
            except PublicSourceError:
                self.reply(502, {"detail": "免费公开数据来源暂不可用，请稍后重试。"})
        elif self.path.startswith("/live/sessions/"):
            try:
                self.reply(200, LIVE.get(self.path.removeprefix("/live/sessions/")))
            except InputError as error:
                self.reply(error.status, {"detail": str(error)})
        else:
            self.reply(404, {"detail": "接口不存在。"})

    def do_POST(self):
        if self.path not in ("/backtests", "/research", "/robustness", "/candidates", "/breakout-events", "/factors/scan",
                             "/live/start", "/live/step", "/live/ack", "/live/stop"):
            self.reply(404, {"detail": "接口不存在。"})
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            length = 0
        if length <= 0 or length > MAX_BODY:
            self.reply(400, {"detail": "策略请求大小无效。"})
            return
        raw = self.rfile.read(length)
        if len(raw) != length:
            self.reply(400, {"detail": "策略请求正文不完整。"})
            return
        try:
            payload = json.loads(raw, parse_constant=lambda value: (_ for _ in ()).throw(ValueError(value)))
        except (ValueError, UnicodeDecodeError):
            self.reply(400, {"detail": "请输入有效的 JSON 策略参数。"})
            return
        if self.path == "/breakout-events":
            try:
                self.reply(200, from_project_history(payload))
            except (ValueError, OverflowError):
                self.reply(422, {"detail": "BTC 突破事件需要时间对齐且连续的已收盘 4 小时与 15 分钟 K 线。"})
            return
        if self.path == "/factors/scan":
            try:
                report = run_factor_scan(payload)
            except (ValueError, OverflowError) as error:
                self.reply(422, {"detail": str(error)})
                return
            self.reply(200, report)
            return
        if self.path.startswith("/live/"):
            try:
                value = LIVE.start(payload) if self.path == "/live/start" else LIVE.perform(self.path.removeprefix("/live/"), payload)
                self.reply(200, value)
            except InputError as error:
                self.reply(error.status, {"detail": str(error)})
            except Exception:
                logging.exception("Live strategy callback failed")
                self.reply(500, {"detail": "官方策略实时运行异常，已停止发出新委托。"})
            return
        if not BUSY.acquire(blocking=False):
            self.reply(429, {"detail": "已有回测正在运行，请稍后重试。"})
            return
        try:
            operation = {"/research": run_research, "/robustness": run_robustness, "/backtests": run_backtest,
                         "/candidates": run_candidates}[self.path]
            self.reply(200, operation(payload))
        except InputError as error:
            self.reply(error.status, {"detail": str(error)})
        except Exception:
            logging.exception("Quant backtest failed")
            self.reply(500, {"detail": "策略回测未完成，请检查参数后重试。"})
        finally:
            BUSY.release()


if __name__ == "__main__":
    QuantHttpServer(("0.0.0.0", 8091), Handler).serve_forever()
