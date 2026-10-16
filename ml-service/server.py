"""Internal-only FastAPI facade. Health remains responsive during CPU jobs."""
import logging
from threading import BoundedSemaphore

from fastapi import Body, FastAPI, HTTPException
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from starlette.concurrency import run_in_threadpool

from config import normalize_config
from engine import ModelMismatch, ModelNotFound, backtest, predict, train

MAX_BODY_BYTES = 4 * 1024 * 1024
CPU_JOB = BoundedSemaphore(1)
logger = logging.getLogger("prediction")


class BodyLimitMiddleware:
    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http":
            return await self.app(scope, receive, send)
        messages, size = [], 0
        while True:
            message = await receive()
            if message["type"] == "http.disconnect":
                return
            if message["type"] != "http.request":
                continue
            size += len(message.get("body", b""))
            if size > MAX_BODY_BYTES:
                response = JSONResponse({"detail": "Request body exceeds 4 MiB"}, status_code=413)
                return await response(scope, receive, send)
            messages.append(message)
            if not message.get("more_body", False):
                break
        index = 0

        async def replay():
            nonlocal index
            if index < len(messages):
                message = messages[index]
                index += 1
                return message
            return await receive()

        await self.app(scope, replay, send)


app = FastAPI(title="CoinScope BTC prediction service", docs_url=None, redoc_url=None, openapi_url=None)
app.add_middleware(BodyLimitMiddleware)


@app.exception_handler(RequestValidationError)
async def invalid_body(_, __):
    return JSONResponse({"detail": "Request must contain a valid JSON object"}, status_code=422)


def payload(body, required):
    if not isinstance(body, dict) or set(body) != set(required):
        raise HTTPException(400, "Request fields do not match the operation")
    return body


async def operation(function, *arguments):
    if not CPU_JOB.acquire(blocking=False):
        raise HTTPException(503, "Another prediction job is running; retry after it completes")
    try:
        return await run_in_threadpool(function, *arguments)
    except ModelNotFound as error:
        raise HTTPException(404, str(error)) from None
    except ModelMismatch as error:
        raise HTTPException(409, str(error)) from None
    except ValueError as error:
        raise HTTPException(400, str(error)) from None
    except Exception:
        logger.exception("Prediction operation failed")
        raise HTTPException(500, "Prediction operation failed; inspect service diagnostics") from None
    finally:
        CPU_JOB.release()


@app.get("/health")
async def health():
    return {"status": "ok"}


@app.post("/validate")
async def validate(body: dict = Body(...)):
    payload(body, ["config"])
    try:
        return {"config": normalize_config(body["config"])}
    except ValueError as error:
        raise HTTPException(400, str(error)) from None


@app.post("/train")
async def train_endpoint(body: dict = Body(...)):
    payload(body, ["config", "candles"])
    return await operation(train, body["config"], body["candles"])


@app.post("/predict")
async def predict_endpoint(body: dict = Body(...)):
    payload(body, ["config", "modelId", "candles"])
    return await operation(predict, body["config"], body["modelId"], body["candles"])


@app.post("/backtest")
async def backtest_endpoint(body: dict = Body(...)):
    payload(body, ["config", "candles"])
    return await operation(backtest, body["config"], body["candles"])
